package com.livteam.jsoninja.services.schema

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.LocalizationBundle
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.nio.file.Files

class JsonSchemaNormalizerRegressionTest : BasePlatformTestCase() {
    private val normalizer get() = project.service<JsonSchemaNormalizer>()
    private val validation get() = project.service<JsonSchemaValidationService>()
    private val mapper get() = validation.getStrictObjectMapper()

    override fun runInDispatchThread(): Boolean = false

    private fun normalize(text: String) = normalizer.normalize(validation.parseStrictSchema(text))

    private fun JsonSchemaNormalizer.NormalizedJsonSchema.accepts(instance: String) =
        validation.validateAgainstSchemaNode(resolvedSchemaNode, mapper.readTree(instance))

    fun testTrailingTokensAreRejectedAtRootAndInReferencedFiles() {
        val invalid = """{"type":"string"} false"""
        org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) { validation.parseStrictSchema(invalid) }
        val file = Files.createTempFile("schema-trailing", ".json")
        try {
            Files.writeString(file, invalid)
            org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) {
                normalizer.normalize(mapper.createObjectNode().put("\$ref", file.toUri().toString()))
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    fun testRemoteDocumentCannotLoadLocalFilesThroughDeclaredId() {
        val file = Files.createTempFile("schema-local", ".json")
        try {
            Files.writeString(file, """{"const":42}""")
            val schema = mapper.createObjectNode()
                .put("\$id", file.parent.toUri().toString())
                .put("\$ref", file.fileName.toString())
            assertTrue(normalizer.normalize(schema).accepts("42"))
            org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) {
                normalizer.normalize(schema, "https://example.org/schema.json")
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    fun testExternalDraft7FragmentKeepsFormatAssertionsAtRootAndInProperties() {
        val file = Files.createTempFile("draft7", ".json")
        try {
            Files.writeString(file, """{
                "${'$'}schema":"http://json-schema.org/draft-07/schema#",
                "definitions":{
                    "email":{"type":"string","format":"email","const":"not-an-email"},
                    "address":{"type":"string","format":"email"}
                }
            }""")
            val ref = "${file.toUri()}#/definitions"
            val root = normalize("""{"${'$'}ref":"$ref/email"}""")
            assertFalse(root.accepts("\"not-an-email\""))
            val nested = normalize("""{"properties":{"email":{"${'$'}ref":"$ref/address"},"modern":{"format":"email"}}}""")
            assertFalse(nested.accepts("""{"email":"not-an-email"}"""))
            assertTrue(nested.accepts("""{"email":"valid@example.org","modern":"not-an-email"}"""))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    fun testExternalDynamicReferenceAllowsStaticTargetButNotRebinding() {
        val child = Files.createTempFile("dynamic", ".json")
        try {
            Files.writeString(child, """{"${'$'}dynamicAnchor":"n","const":7}""")
            val ref = mapper.createObjectNode().put("\$dynamicRef", "${child.toUri()}#n")
            val schema = normalizer.normalize(ref)
            assertTrue(schema.accepts("7"))
            assertFalse(schema.accepts("8"))
            ref.put("\$dynamicAnchor", "n")
            org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) { normalizer.normalize(ref) }
        } finally {
            Files.deleteIfExists(child)
        }
    }

    fun testExternalDocumentLimitsCountCacheMissesAndBytesBeforeParsing() {
        val directory = Files.createTempDirectory("schema-limits")
        try {
            val root = mapper.createObjectNode()
            val refs = root.putArray("allOf")
            fun addFile(index: Int, content: String) {
                val path = Files.writeString(directory.resolve("$index.json"), content)
                refs.addObject().put("\$ref", path.toUri().toString())
            }
            fun assertLimit() {
                val error = org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) { normalizer.normalize(root) }
                assertEquals(LocalizationBundle.message("validation.error.schema.reference.limit"), error.message)
            }
            repeat(64) { addFile(it, "true") }
            refs.add(refs[0])
            assertTrue(normalizer.normalize(root).accepts("null"))
            addFile(64, "true")
            assertLimit()

            refs.removeAll()
            val tenMiB = "true" + " ".repeat(10 * 1024 * 1024 - 4)
            repeat(3) { addFile(it, tenMiB) }
            addFile(3, "true" + " ".repeat(2 * 1024 * 1024 - 3))
            assertLimit()
            refs.removeAll()
            addFile(0, tenMiB + " ")
            assertLimit()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun testSchemaStoreFallbackContinuesAfterHttpFailureButPropagatesCancellation() {
        val base = "https://json.schemastore.org/sample"
        val candidate = normalizer.firstSchemaStoreMatch(base) { uri ->
            if (uri == "$base.json") throw IOException("HTTP 404")
            uri
        }
        assertEquals("https://www.schemastore.org/sample", candidate)
        org.junit.Assert.assertThrows(CancellationException::class.java) {
            normalizer.firstSchemaStoreMatch<String>(base) { throw CancellationException("cancelled") }
        }
    }

    fun testBothReferencesAndExistingAllOfRemainConjunctive() {
        val schema = normalize("""{
            "${'$'}defs":{"a":{"maximum":10},"b":{"minimum":5}},
            "${'$'}ref":"#/${'$'}defs/a","${'$'}dynamicRef":"#/${'$'}defs/b",
            "type":"integer","allOf":[{"multipleOf":2}]
        }""")
        assertEquals(3, (schema.rootConstraint as CompositeSchemaConstraint).allOfConstraints.size)
        assertTrue(schema.accepts("6"))
        for (value in listOf("4", "7", "12")) assertFalse(schema.accepts(value))
    }

    fun testPointerTokensAreNotAliasesOrLooseArrayIndices() {
        for (text in listOf(
            """{"properties":{"${'$'}id":{"const":7}},"${'$'}ref":"#/properties/id"}""",
            """{"${'$'}defs":{"x":true},"${'$'}ref":"#/definitions/x"}""",
            """{"allOf":[true],"${'$'}ref":"#/allOf/00"}""",
            """{"allOf":[true],"default":true,"${'$'}ref":"#/default"}""",
            """{"properties":{"bad~2":true},"${'$'}ref":"#/properties/bad~2"}""",
            """{"properties":{"�":true},"${'$'}ref":"#/properties/%FF"}"""
        )) org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) { normalize(text) }
    }

    fun testFragmentsDecodeUtf8OnceBeforePointerEscapesWithoutFormConversion() {
        val schema = normalize("""{
            "${'$'}defs":{"한+글 /~%20":{"const":1},"%ED%95%9C+%EA%B8%80%20/~%2520":{"const":2}},
            "${'$'}ref":"#/${'$'}defs/%ED%95%9C+%EA%B8%80%20~1~0%2520"
        }""")
        assertTrue(schema.accepts("1"))
        assertFalse(schema.accepts("2"))
        assertEquals(1, schema.rootConstraint.schemaNode.path("const").intValue())
    }

    fun testModernSiblingSeesEvaluatedPropertiesFromReference() {
        val schema = normalize("""{
            "${'$'}defs":{"base":{"type":"object","properties":{"x":true},"required":["x"]}},
            "${'$'}ref":"#/${'$'}defs/base","unevaluatedProperties":false
        }""")
        assertTrue(schema.accepts("""{"x":1}"""))
        assertFalse(schema.accepts("""{"x":1,"y":2}"""))
        assertTrue(validation.validateAgainstSchemaNode(schema.rootConstraint.schemaNode, mapper.readTree("""{"x":1}""")))
    }

    fun testDraft7IgnoresReferenceSiblingsIncludingUnknownDynamicRef() {
        val schema = normalize("""{
            "${'$'}schema":"http://json-schema.org/draft-07/schema#",
            "definitions":{"a":{"type":"integer"}},"${'$'}ref":"#/definitions/a",
            "type":"string","${'$'}dynamicRef":"#/missing"
        }""")
        assertTrue(schema.rootConstraint is IntegerSchemaConstraint)
        assertTrue(schema.accepts("3"))
        assertFalse(schema.accepts("\"3\""))
    }

    fun testUnrelatedBoundsAndUnusedAlternativesDoNotBlockNormalization() {
        val schema = normalize("""{
            "type":"string","minimum":5,"maximum":1,
            "anyOf":[{"type":"array","minItems":3,"maxItems":1},{"type":"string"}]
        }""")
        assertTrue(schema.accepts("\"ok\""))
    }

    fun testRecursivePropertiesCanTerminateButValidationStillChecksDescendants() {
        val schema = normalize("""{"type":"object","properties":{"next":{"${'$'}ref":"#"}}}""")
        assertTrue(schema.accepts("{}"))
        assertTrue(schema.accepts("""{"next":{}}"""))
        assertFalse(schema.accepts("""{"next":42}"""))
        assertEquals(mapper.createObjectNode(), project.service<JsonSchemaValueGenerator>().generateValue(schema.rootConstraint))
        org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) { normalize("""{"${'$'}ref":"#"}""") }
    }

    fun testExactDecimalSizesAndLegacyTuplePositions() {
        val array = normalize("""{
            "${'$'}schema":"http://json-schema.org/draft-07/schema#","type":"array",
            "items":[{"type":"string","minLength":2.0}],"additionalItems":false,"minItems":1.0
        }""").rootConstraint as ArraySchemaConstraint
        assertEquals(1, array.minimumItems)
        assertEquals(2, (array.prefixItemConstraints.single() as StringSchemaConstraint).minimumLength)
        assertFalse((array.itemConstraint as BooleanLiteralSchemaConstraint).allowsAllValues)
        val bounds = normalizer.createConstraint(mapper.readTree(
            """{"type":"array","minItems":1.5,"maxItems":4294967297}"""
        ), "#") as ArraySchemaConstraint
        assertNull(bounds.minimumItems)
        assertNull(bounds.maximumItems)
    }

    fun testRepeatedTargetsShareExpansionButKeepOccurrencePointers() {
        val schema = normalize("""{
            "${'$'}defs":{"leaf":{"type":"integer"}},
            "properties":{"left":{"${'$'}ref":"#/${'$'}defs/leaf"},"right":{"${'$'}ref":"#/${'$'}defs/leaf"}}
        }""")
        val properties = (schema.rootConstraint as ObjectSchemaConstraint).propertyConstraints
        val left = properties.getValue("left")
        val right = properties.getValue("right")
        assertSame(left.schemaNode, right.schemaNode)
        assertEquals("#/properties/left", left.jsonPointer)
        assertEquals("#/properties/right", right.jsonPointer)
    }

    fun testExpandedGraphIsBoundedAndTraversalCanBeCancelled() {
        val root = mapper.createObjectNode().put("\$ref", "#/\$defs/20")
        val defs = root.putObject("\$defs")
        defs.putObject("0").put("type", "number")
        for (index in 1..20) {
            val branches = defs.putObject(index.toString()).putArray("allOf")
            repeat(2) { branches.addObject().put("\$ref", "#/\$defs/${index - 1}") }
        }
        org.junit.Assert.assertThrows(JsonSchemaGenerationException::class.java) { normalizer.normalize(root) }
        var checks = 0
        org.junit.Assert.assertThrows(CancellationException::class.java) {
            normalizer.normalizeWithMetadata(root, null) {
                if (++checks == 10) throw CancellationException("cancelled")
            }
        }
    }
}
