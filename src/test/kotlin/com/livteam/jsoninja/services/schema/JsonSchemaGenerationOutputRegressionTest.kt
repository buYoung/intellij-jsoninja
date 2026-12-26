package com.livteam.jsoninja.services.schema

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationConfig
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationMode
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException

class JsonSchemaGenerationOutputRegressionTest : BasePlatformTestCase() {
    override fun runInDispatchThread(): Boolean = false

    private val generation get() = project.service<JsonSchemaDataGenerationService>()
    private val validation get() = project.service<JsonSchemaValidationService>()
    private val json5 get() = service<JsonObjectMapperService>().objectMapper

    private fun config(schema: String) = JsonGenerationConfig(
        generationMode = JsonGenerationMode.SCHEMA,
        schemaText = schema,
        schemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL_COMMENTED
    )

    private fun uncomment(text: String) = validation.getStrictObjectMapper().readTree(
        text.lineSequence().joinToString("\n") { it.trimStart().removePrefix("// ") }
    )

    fun testCommentedAndExpandedInstancesPreserveEscapedKeysAndValuesInsideArrays() {
        val schema = """{
            "type":"array","minItems":1,"maxItems":1,"items":{
                "type":"object","required":["line\nbreak"],"additionalProperties":false,
                "properties":{
                    "line\nbreak":{"const":"ok"},
                    "tab\t\"\\\u2028":{"const":{"nested":"before\u2029after"}}
                }
            }
        }"""
        val text = generation.generateFromSchema(config(schema).copy(schemaOutputCount = 2))
        val active = json5.readTree(text)
        val expanded = uncomment(text)
        val compiled = validation.compileSchema(validation.parseStrictSchema(schema))
        assertEquals(2, active.size())
        assertEquals(2, expanded.size())
        for (index in 0..1) {
            assertTrue(validation.validateInstance(compiled, active[index]).isValid)
            assertTrue(validation.validateInstance(compiled, expanded[index]).isValid)
            assertEquals(1, active[index][0].size())
            assertEquals("ok", active[index][0].path("line\nbreak").textValue())
            assertEquals("before\u2029after", expanded[index][0].path("tab\t\"\\\u2028").path("nested").textValue())
        }
    }

    fun testPreviewIncludesParentAndMatchingBranchButNotForbiddenProperties() {
        val schema = """{
            "type":"object","required":["kind"],
            "properties":{"kind":{"const":"active"},"parent":{"const":1},"forbidden":false},
            "allOf":[{"properties":{"child":{"const":2}}}],
            "oneOf":[
                {"properties":{"kind":{"const":"inactive"},"wrong":{"const":0}}},
                {"properties":{"kind":{"const":"active"},"right":{"const":3}}}
            ]
        }"""
        val text = generation.generateFromSchema(config(schema))
        assertEquals(json5.readTree("""{"kind":"active"}"""), json5.readTree(text))
        assertEquals(json5.readTree("""{"kind":"active","parent":1,"child":2,"right":3}"""), uncomment(text))
    }

    fun testRequiredOnlyKeepsRequiredDefaultAndCommentsPreserveOptionalDefault() {
        val request = config("""{
            "type":"object","required":["id"],"default":{"id":7,"optional":9},
            "properties":{"id":{"type":"integer"},"optional":true}
        }""")
        val required = generation.generateFromSchema(request.copy(schemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_ONLY))
        val commented = generation.generateFromSchema(request)
        assertEquals(json5.readTree("""{"id":7}"""), json5.readTree(required))
        assertEquals(json5.readTree(required), json5.readTree(commented))
        assertEquals(json5.readTree("""{"id":7,"optional":9}"""), uncomment(commented))
    }

    fun testPreviewAndFallbackRejectOptionalFieldsExcludedByNot() {
        val request = config("""{
            "type":"object","required":["id"],"not":{"required":["denied"]},
            "properties":{"id":{"const":1},"denied":{"const":2},"allowed":{"const":3}}
        }""")
        val text = generation.generateFromSchema(request)
        assertEquals(json5.readTree("""{"id":1}"""), json5.readTree(text))
        assertEquals(json5.readTree("""{"id":1,"allowed":3}"""), uncomment(text))
        val full = generation.generateFromSchema(request.copy(
            schemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL, isJson5 = true
        ))
        assertTrue(validation.validateAgainstSchemaNode(validation.parseStrictSchema(request.schemaText), json5.readTree(full)))
    }

    fun testMinimalObjectFallbackValidatesNestedEnumCandidates() {
        val request = config("""{
            "type":"object","required":["name","id"],
            "properties":{"name":{"type":"string","pattern":"^(?:value)$"},"id":{"type":"integer","enum":["n/a",7]}}
        }""").copy(schemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_ONLY)
        val node = json5.readTree(generation.generateFromSchema(request))
        assertEquals(json5.readTree("""{"name":"value","id":7}"""), node)
    }

    fun testFallbackExhaustionPreservesTheFailingPropertyPointer() {
        val request = config("""{"type":"object","required":["a/b"],"properties":{"a/b":false}}""")
        try {
            generation.generateFromSchema(request)
            fail("A required false schema cannot produce a valid instance")
        } catch (exception: JsonSchemaGenerationException) {
            assertEquals("#/properties/a~1b", exception.jsonPointer)
        }
    }

    fun testCancellationDuringOptionalPreviewIsNotConvertedToFallback() {
        val properties = (1..80).joinToString(",") { "\"key$it\":{\"const\":$it}" }
        val request = config("""{"type":"object","properties":{$properties}}""")
        generation.prepareSchema(request.schemaText)
        val cancellation = CancellationException("stop")
        var checks = 0
        try {
            generation.generateFromSchema(request) { if (++checks == 50) throw cancellation }
            fail("The cancelled preview must not be rendered")
        } catch (exception: CancellationException) {
            assertSame(cancellation, exception)
        }
    }

    fun testOutputNodeBudgetIsSharedAcrossInstances() {
        val values = List(1_000) { "0" }.joinToString(",")
        val request = config("""{"const":[$values]}""").copy(
            schemaOutputCount = 100,
            schemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_ONLY
        )
        try {
            generation.generateFromSchema(request)
            fail("100 instances including their root arrays exceed the combined node budget")
        } catch (exception: JsonSchemaGenerationException) {
            assertEquals("#", exception.jsonPointer)
        }
    }

    fun testRepeatedRemoteReferencesShareOneFetchOnlyWithinEachGeneration() {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/child.json") { exchange ->
            try {
                val bytes = """{"const":${requests.incrementAndGet()}}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            val request = config("""{
                "type":"object","required":["a","b"],
                "properties":{"a":{"${'$'}ref":"child.json"},"b":{"${'$'}ref":"child.json"}}
            }""").copy(schemaRetrievalUri = "http://127.0.0.1:${server.address.port}/root.json", schemaOutputCount = 2)
            for (version in 1..2) {
                val result = json5.readTree(generation.generateFromSchema(request))
                assertEquals(version, requests.get())
                for (instance in result) {
                    assertEquals(version, instance.path("a").intValue())
                    assertEquals(version, instance.path("b").intValue())
                }
            }
        } finally {
            server.stop(0)
        }
    }
}
