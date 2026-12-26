package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.JsonMappingException
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import java.io.ByteArrayOutputStream
import java.io.Writer

typealias TypeToJsonSchemaPropertyGenerationMode = SchemaPropertyGenerationMode

data class TypeToJsonGenerationOptions(
    val propertyGenerationMode: SchemaPropertyGenerationMode = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL,
    val includesNullableFieldWithNullValue: Boolean = true,
    val usesRealisticSampleData: Boolean = true,
    val outputCount: Int = 1,
    val formatState: JsonFormatState = JsonFormatState.PRETTIFY,
)

// A single request shares its limits across aliases, inherited fields and all output copies.
internal class TypeToJsonGenerationScope(
    val language: SupportedLanguage? = null,
    val indentSize: Int = 2,
    val sortKeys: Boolean = false,
    val checkCancellation: () -> Unit = {},
) {
    private var remainingVisits = 200_000
    private var remainingText = MAX_OUTPUT_BYTES

    fun usesSorting(formatState: JsonFormatState): Boolean =
        formatState.usesPrettyPrinting() && (formatState.usesSorting() || sortKeys)

    fun visit(depth: Int) {
        checkCancellation()
        remainingVisits--
        checkLimit(depth <= MAX_DEPTH && remainingVisits >= 0)
    }

    fun accountText(text: String) {
        // Bound the tree before rendering; the writer also counts escapes, indentation and UTF-8 bytes.
        remainingText -= text.length
        checkLimit(remainingText >= 0)
    }

    fun render(write: (Writer) -> Unit): String {
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                checkCancellation()
                checkLimit(length <= MAX_OUTPUT_BYTES - size())
                super.write(bytes, offset, length)
            }
        }
        try {
            output.writer(Charsets.UTF_8).use(write)
        } catch (error: JsonMappingException) {
            // Jackson wraps failures from the writer, including cancellation and the byte limit.
            throw (error.cause as? RuntimeException ?: error)
        }
        return output.toString(Charsets.UTF_8)
    }

    private fun checkLimit(withinLimit: Boolean) {
        check(withinLimit) { LocalizationBundle.message("validation.type.to.json.generation.limit") }
    }

    private companion object {
        const val MAX_DEPTH = 128
        const val MAX_OUTPUT_BYTES = 10 * 1024 * 1024
    }
}
