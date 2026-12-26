package com.livteam.jsoninja.services.typeConversion

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.dylibso.chicory.wasm.ChicoryException
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.TypeAnalysisResult
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.treesitter.TreeSitterQueryResult
import com.livteam.jsoninja.services.treesitter.TreeSitterWasmRuntime
import com.livteam.jsoninja.services.treesitter.WasmMemoryBridge
import com.livteam.jsoninja.utils.utf8SizeBytes

@Service(Service.Level.PROJECT)
class TypeDeclarationAnalyzerService(
    private val project: Project,
) {
    private companion object {
        const val MAX_SOURCE_BYTES = 10 * 1024 * 1024
        const val OUTPUT_TOO_LARGE = 9L
    }

    private val objectMapper by lazy { service<JsonObjectMapperService>().objectMapper }

    fun analyzeSource(sourceCode: String, language: SupportedLanguage): TypeAnalysisResult =
        analyzeSource(sourceCode, language) {}

    fun analyzeSource(
        sourceCode: String,
        language: SupportedLanguage,
        checkCancellation: () -> Unit,
    ): TypeAnalysisResult {
        checkCancellation()
        require(sourceCode.length <= MAX_SOURCE_BYTES / 3 ||
            (sourceCode.length <= MAX_SOURCE_BYTES && utf8SizeBytes(sourceCode) <= MAX_SOURCE_BYTES)
        ) {
            LocalizationBundle.message("convert.type.analysis.input.limit")
        }
        require(sourceCode.isNotBlank()) { "Type declaration source code must not be blank." }
        val input = sourceCode.toByteArray(Charsets.UTF_8)
        val bytes = try {
            TreeSitterWasmRuntime.withRuntime(checkCancellation) { runtime ->
                analyzeSource(runtime, input, language)
            }
        } catch (trap: ChicoryException) {
            checkCancellation()
            throw IllegalStateException(LocalizationBundle.message("convert.type.analysis.failed"), trap)
        }
        checkCancellation()
        if (bytes.isEmpty()) return TypeAnalysisResult(emptyList())
        // The result is a JVM-owned copy. Decoding must not occupy a WASM slot.
        val analysis = TreeSitterQueryResult.parseUtf8Bytes(bytes, objectMapper, checkCancellation)
            .toTypeAnalysisResult()
        checkCancellation()
        return analysis
    }

    private fun analyzeSource(
        runtimeHandle: TreeSitterWasmRuntime.RuntimeHandle,
        sourceBytes: ByteArray,
        language: SupportedLanguage,
    ): ByteArray {
        val memoryBridge = WasmMemoryBridge(runtimeHandle)
        val sourceBuffer = memoryBridge.writeUtf8Bytes(sourceBytes)

        try {
            val packedResult = runtimeHandle.call(
                runtimeHandle.analyzeSource,
                language.wasmLanguageId.toLong(), sourceBuffer.pointer.toLong(), sourceBuffer.length.toLong(),
            )
            if (packedResult == OUTPUT_TOO_LARGE) {
                throw IllegalStateException(LocalizationBundle.message("convert.type.analysis.output.limit"))
            }

            if (memoryBridge.isErrorCode(packedResult)) {
                val errorMessage = memoryBridge.readLastErrorMessage().ifBlank {
                    "tree-sitter WASM analysis failed."
                }
                throw IllegalStateException(errorMessage)
            }

            if (packedResult == 0L) return ByteArray(0)

            val resultBuffer = memoryBridge.unpackPointerLength(packedResult)
            return try {
                memoryBridge.readUtf8Bytes(resultBuffer)
            } finally {
                memoryBridge.releaseBuffer(resultBuffer)
            }
        } finally {
            memoryBridge.releaseBuffer(sourceBuffer)
        }
    }
}
