package com.livteam.jsoninja.services.schema

import com.fasterxml.jackson.databind.JsonNode
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import kotlinx.coroutines.CancellationException
import java.math.BigDecimal

class JsonSchemaValueGeneratorRegressionTest : BasePlatformTestCase() {
    override fun runInDispatchThread(): Boolean = false

    private fun generate(
        text: String,
        mode: SchemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL,
        checkCancellation: () -> Unit = {}
    ): JsonNode {
        val validation = project.service<JsonSchemaValidationService>()
        val schema = validation.parseStrictSchema(text)
        val constraint = project.service<JsonSchemaNormalizer>().normalize(schema).rootConstraint
        val result = project.service<JsonSchemaValueGenerator>().generateValue(constraint, mode, checkCancellation)
        assertTrue("$result must satisfy $text without fallback", validation.validateAgainstSchemaNode(schema, result))
        return result
    }

    fun testFailedBranchesAndRejectedTypesDoNotHideAlternatives() {
        for (keyword in listOf("anyOf", "oneOf")) {
            assertEquals(42, generate("""{"$keyword":[false,{"const":42}]}""").intValue())
        }
        assertEquals(42, generate("""{"if":false,"then":false,"else":{"const":42}}""").intValue())
        val result = generate("""{
            "type":"object","required":["x"],
            "properties":{"x":{"type":["null","integer"],"not":{"type":"null"}}}
        }""")
        assertTrue(result.path("x").isIntegralNumber)
    }

    fun testPresetsMustSatisfyTheWholePropertySchema() {
        val result = generate("""{
            "type":"object","required":["id","name","visible"],
            "properties":{
                "id":{"type":"integer","enum":["n/a",7]},
                "name":{"type":"string","minLength":8,"default":"x"},
                "visible":{"type":"boolean","examples":[0,true]}
            }
        }""")
        assertEquals(7, result.path("id").intValue())
        assertTrue(result.path("name").textValue().length >= 8)
        assertTrue(result.path("visible").booleanValue())
    }

    fun testRequiredOnlyProjectsObjectDefaultsAndSkipsOptionalPatternProperties() {
        val schema = """{
            "type":"object","required":["nested"],
            "properties":{"opt":true,"nested":{"type":"object","required":["id"],"properties":{"id":{"type":"integer"}}}},
            "patternProperties":{"^extra":{"const":1}},
            "default":{"nested":{"id":93,"opt":2},"opt":1}
        }"""
        val required = generate(schema, SchemaPropertyGenerationMode.REQUIRED_ONLY)
        assertEquals(1, required.size())
        assertEquals(1, required.path("nested").size())
        assertEquals(93, required.at("/nested/id").intValue())
        assertTrue(generate(schema).has("opt"))
        val patternOnly = generate(
            """{"type":"object","patternProperties":{".*":{"const":1}}}""",
            SchemaPropertyGenerationMode.REQUIRED_ONLY
        )
        assertTrue(patternOnly.isEmpty)
    }

    fun testPatternAndLengthAreSolvedTogether() {
        val digits = generate("""{"type":"string","pattern":"^[0-9]+$","minLength":12,"maxLength":12}""")
        assertEquals(12, digits.textValue().length)
        val code = generate("""{"type":"string","pattern":"^ID-[A-F]{2,20}$","minLength":16}""")
        assertTrue(code.textValue().length >= 16)
    }

    fun testArrayPositionsMayStopAtAnOptionalFalseSchema() {
        assertEquals("[1]", generate("""{"type":"array","minItems":1,"prefixItems":[{"const":1},false]}""").toString())
        assertEquals("[7]", generate("""{"type":"array","minItems":1,"unevaluatedItems":{"const":7}}""").toString())
        assertEquals("[7]", generate("""{
            "${'$'}schema":"http://json-schema.org/draft-07/schema#",
            "type":"array","minItems":1,"items":[{"enum":[7]}],"additionalItems":false
        }""").toString())
    }

    fun testContainsUsesAvailablePositionsAndPreservesItemRulesAndUniqueness() {
        assertEquals("[7]", generate("""{"type":"array","minItems":1,"maxItems":1,"contains":{"const":7}}""").toString())
        assertEquals(4, generate("""{"type":"array","contains":{"const":1},"minContains":4}""").size())
        assertEquals(2, generate("""{"type":"array","minItems":2,"contains":{"const":1},"unevaluatedItems":false}""").size())
        val result = generate("""{
            "type":"array","prefixItems":[{"const":0}],"items":{"enum":[1,2]},
            "minItems":3,"maxItems":3,"contains":{"const":2},"maxContains":1,"uniqueItems":true
        }""")
        assertEquals(setOf(0, 1, 2), result.map { it.intValue() }.toSet())
        assertEquals("[1,2]", generate("""{"type":"array","minItems":2,"items":{"enum":[1,2]},"uniqueItems":true}""").toString())
    }

    fun testUndeclaredNamesUseMatchingPatternsOrAdditionalProperties() {
        val result = generate("""{
            "type":"object","required":["id","tag_name"],"minProperties":3,
            "patternProperties":{"^tag_":{"const":"blue"}},"additionalProperties":{"type":"integer"}
        }""", SchemaPropertyGenerationMode.REQUIRED_ONLY)
        assertTrue(result.path("id").isIntegralNumber)
        assertEquals("blue", result.path("tag_name").textValue())
        assertEquals(3, result.size())
        assertEquals(1, generate("""{"type":"object","minProperties":1}""").size())
    }

    fun testDependentKeysAreClosedBeforeConsideringOptionalFields() {
        for (dependencies in listOf("""{"b":["c"],"a":["b"]}""", """{"a":["b"],"b":["c"]}""")) {
            val result = generate("""{
                "type":"object","required":["a"],"properties":{"optional":true,"b":true,"a":{"type":"integer"}},
                "dependentRequired":$dependencies,"dependentSchemas":{"a":{"properties":{"a":{"const":7}}}},
                "maxProperties":3
            }""")
            assertEquals(setOf("a", "b", "c"), result.fieldNames().asSequence().toSet())
            assertEquals(7, result.path("a").intValue())
        }
    }

    fun testDependentSchemasGenerateAndValidateTheWholeObject() {
        for (dependency in listOf(
            """{"const":{"a":1,"b":2}}""",
            """{"enum":[{"a":0},{"a":1,"b":2}]}""",
            """{"anyOf":[{"const":{"a":0}},{"required":["b"],"properties":{"b":{"const":2}}}]}"""
        )) {
            val schema = """{
                "type":"object","required":["a"],"properties":{"a":{"const":1}},
                "dependentSchemas":{"a":$dependency}
            }"""
            assertEquals(2, generate(schema).path("b").intValue())
            assertEquals(2, generate(schema, SchemaPropertyGenerationMode.REQUIRED_ONLY).path("b").intValue())
        }
    }

    fun testOptionalDependenciesAreAcceptedOrOmittedAsAGroup() {
        val result = generate("""{
            "type":"object","required":["a"],"properties":{"x":true,"ok":true},
            "dependentRequired":{"x":["y"]},"maxProperties":2
        }""")
        assertEquals(setOf("a", "ok"), result.fieldNames().asSequence().toSet())
    }

    fun testCancellationInsideCandidateGenerationEscapesInsteadOfSelectingAnotherBranch() {
        val cancellation = CancellationException("stop")
        var checks = 0
        try {
            generate("""{"anyOf":[{"type":"array","minItems":200,"items":{"const":1}},{"const":false}]}""") {
                if (++checks == 40) throw cancellation
            }
            fail("Generation did not propagate cancellation")
        } catch (exception: CancellationException) {
            assertSame(cancellation, exception)
        }
    }

    fun testOversizedGenerationIsRejectedBeforeAllocation() {
        for (schema in listOf(
            """{"type":"array","minItems":2147483647}""",
            """{"type":"string","minLength":2147483647}""",
            """{"type":"object","minProperties":2147483647}"""
        )) {
            try {
                generate(schema)
                fail("Generation must reject $schema")
            } catch (exception: JsonSchemaGenerationException) {
                assertEquals("#", exception.jsonPointer)
            }
        }
        try {
            JsonSchemaNumericGenerator.generate(BigDecimal("1e1000000"), null, null, null, null, true, "#/id")
            fail("Integer conversion must not expand an unbounded exponent")
        } catch (exception: JsonSchemaGenerationException) {
            assertEquals("#/id", exception.jsonPointer)
        }
    }
}
