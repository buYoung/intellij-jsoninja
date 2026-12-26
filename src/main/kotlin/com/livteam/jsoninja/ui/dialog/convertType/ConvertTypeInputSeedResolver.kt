package com.livteam.jsoninja.ui.dialog.convertType

import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.services.JsonObjectMapperService
import java.util.Locale

data class ConvertTypeSeedResolution(
    val selectedTabIndex: Int,
    val jsonInputText: String,
    val typeInputText: String,
    val detectedSourceLanguage: SupportedLanguage? = null,
)

class ConvertTypeInputSeedResolver(
    private val objectMapperService: JsonObjectMapperService,
) {
    fun resolve(
        seedText: String,
        sourceFileExtension: String? = null,
        forcedTabIndex: Int? = null,
    ): ConvertTypeSeedResolution {
        val detectedLanguage = detectLanguageByExtension(sourceFileExtension)
        return when {
            forcedTabIndex == 0 -> ConvertTypeSeedResolution(0, seedText, "")
            forcedTabIndex == 1 -> ConvertTypeSeedResolution(1, "", seedText, detectedLanguage)
            seedText.isBlank() -> ConvertTypeSeedResolution(0, "", "", detectedLanguage)
            objectMapperService.isValidJsonTokenStream(seedText) -> ConvertTypeSeedResolution(0, seedText, "")
            else -> ConvertTypeSeedResolution(1, "", seedText, detectedLanguage)
        }
    }

    companion object {
        fun detectLanguageByExtension(fileExtension: String?): SupportedLanguage? {
            return when (fileExtension?.lowercase(Locale.ROOT)) {
                "kt", "kts" -> SupportedLanguage.KOTLIN
                "java" -> SupportedLanguage.JAVA
                "ts", "tsx", "mts", "cts" -> SupportedLanguage.TYPESCRIPT
                "go" -> SupportedLanguage.GO
                "c", "h" -> SupportedLanguage.C
                "cpp", "cc", "cxx", "hpp", "hh", "hxx" -> SupportedLanguage.CPP
                "cs" -> SupportedLanguage.CSHARP
                "py", "pyi" -> SupportedLanguage.PYTHON
                "rs" -> SupportedLanguage.RUST
                "scala", "sc" -> SupportedLanguage.SCALA
                "js", "jsx", "mjs", "cjs" -> SupportedLanguage.JSDOC
                else -> null
            }
        }
    }
}
