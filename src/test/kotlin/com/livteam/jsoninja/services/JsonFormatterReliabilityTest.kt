package com.livteam.jsoninja.services

import com.fasterxml.jackson.core.JsonProcessingException
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.model.JsonFormatState

class JsonFormatterReliabilityTest : BasePlatformTestCase() {
    private val mapper get() = service<JsonObjectMapperService>()
    private val formatter get() = project.service<JsonFormatterService>()

    fun testSortedFormattingPreservesDuplicateInputWithoutChangingSharedMappers() {
        val inputs = listOf(
            """ {"z":1,"z":2,"a":0} """,
            """[{"nested":{"a":1,"\u0061":2}}]""",
            """{key: [{a:1, /* first */ 'a': 2}], z: {{user}}}""",
            """{k: {{id}}, \u006B: null}"""
        )
        for (input in inputs) {
            assertTrue(input, mapper.hasDuplicateKeys(input))
            assertEquals(input, formatter.formatJson(input, JsonFormatState.PRETTIFY_SORTED))
            assertEquals(input, formatter.tryFormatValidJson(input, JsonFormatState.PRETTIFY, true))
        }
        val escaped = formatter.escapeJson(inputs.first())
        assertEquals(escaped, formatter.formatJson(escaped, JsonFormatState.PRETTIFY_SORTED))
        assertEquals("""{"z":1,"z":2,"a":0}""", formatter.formatJson(inputs.first(), JsonFormatState.UGLIFY, true))
        assertEquals(2, mapper.readTreeFast(inputs.first()).get("z").intValue())
        assertEquals(2, mapper.objectMapper.readTree("{z:1,z:2}").get("z").intValue())
        assertFalse(mapper.hasDuplicateKeys("[{a:1},{a:2}]"))
        assertFalse(mapper.hasDuplicateKeys("{a:'a',b:null}"))
        assertFalse(mapper.hasDuplicateKeys("{a:1,a:2} trailing"))
        assertNull(formatter.tryFormatValidJson("{a:1,a:2} trailing", JsonFormatState.PRETTIFY_SORTED))
    }

    fun testEscapeRoundTripsOneLayerAndUnescapeNeverChangesValidDocuments() {
        val inputs = listOf(
            "{\r\n\t\"path\": \"C:\\\\temp\",\r\n  \"quote\": \"\\\"\\n\"\r\n}",
            """["a\/b","\\u1234","\t"]""",
            """"C:\\temp"""",
            """{path:'C:\\temp', text:'\t'}""",
            """'\x41'""",
            "// header\n{a: 1}",
            """{id:{{user}}, name:'\n'}"""
        )
        for (input in inputs) {
            assertTrue(input, formatter.isValidJson(input))
            assertEquals(input, formatter.unescapeJson(input))
            val escaped = formatter.escapeJson(input)
            assertEquals(input, mapper.standardObjectMapper.readValue("\"$escaped\"", String::class.java))
            assertEquals(input, formatter.unescapeJson(escaped))
            val twice = formatter.escapeJson(escaped)
            assertEquals(escaped, formatter.unescapeJson(twice))
            assertEquals(input, formatter.fullyUnescapeJson(twice))
        }
        assertEquals("a/b", formatter.unescapeJson("""a\/b"""))
        assertEquals("{\n  \"a\": 1\n}", formatter.unescapeJson("{\n  \\\"a\\\": 1\n}"))
    }

    fun testAutomaticRecoveryDoesNotTurnLineCommentsIntoValues() {
        for (input in listOf("// ignored\\n1", "\uFEFF /* start */ // ignored\\rfalse", "// ignored\\u000Anull")) {
            assertEquals(input, formatter.fullyUnescapeJson(input))
            assertEquals(input, formatter.formatJson(input, JsonFormatState.UGLIFY))
        }
    }

    fun testJson5HexDigitsAndNegativeZero() {
        for (input in listOf("""{a:'\x４１'}""", """{a:'\u００４１'}""", """{\u００４１:1}""")) {
            assertFalse(input, formatter.isValidJson(input))
        }
        val limit = mapper.objectMapper.factory.streamReadConstraints().maxNumberLength
        assertFalse(formatter.isValidJson("[0x${"0".repeat(limit + 1)}]"))
        assertEquals(
            """{"A":"A","n":[-0,-0,16,0.5,2.0]}""",
            formatter.formatJson("""{\u0041:'\x41',n:[-0x00,-0,+0X10,.5,2.]}""", JsonFormatState.UGLIFY)
        )
    }

    fun testJson5TemplateTriviaAndEmptyPlaceholders() {
        for (lineEnd in listOf("\r", "\n", "\r\n", "\u2028", "\u2029")) {
            val input = "{value: // {{ignore}}$lineEnd\uFEFF{{ user }}\uFEFF}"
            assertEquals("""{"value":{{ user }}}""", formatter.formatJson(input, JsonFormatState.UGLIFY))
            assertEquals(input.replace("{{ user }}", "{{user}}"), TemplatePlaceholderSupport.normalizePlaceholderLayout(input))
        }
        for (empty in listOf("{{}}", "{{ }}", "{{\uFEFF\u00a0}}")) {
            assertFalse(formatter.isValidJson("[$empty]"))
            assertTrue(formatter.isValidJson("['$empty']"))
            assertEquals(empty, TemplatePlaceholderSupport.normalizePlaceholderLayout(empty))
        }
    }

    fun testSyntaxErrorsReferToOriginalSourceCoordinates() {
        assertLocation("{\n  \"list\": [\n    1,\n  }", '}', 4)
        assertLocation("{\r\n// comment\u2028  key: ['\\x41', 0x12, /* gap */ 1 }", '}', 3)
        assertLocation("{a:'continued\\\nline', b: [1 }", '}', 2)
        assertLocation("{\n  key: '\\x４１'\n}", '４', 2)
        assertLocation("{\r\n /* comment */ \\u00Ｇ1: 1}", 'Ｇ', 2)
    }

    private fun assertLocation(input: String, invalid: Char, line: Int) {
        val index = input.indexOf(invalid)
        val lineStart = input.lastIndexOfAny(charArrayOf('\r', '\n', '\u2028', '\u2029'), index) + 1
        try {
            mapper.readTreeFast(input)
            fail("Expected a syntax error: $input")
        } catch (error: JsonProcessingException) {
            val location = requireNotNull(error.location)
            assertEquals(input, line, location.lineNr)
            assertEquals(input, index - lineStart + 1, location.columnNr)
            assertEquals(input, index.toLong(), location.charOffset)
        }
    }
}
