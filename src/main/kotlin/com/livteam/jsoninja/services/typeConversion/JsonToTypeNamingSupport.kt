package com.livteam.jsoninja.services.typeConversion

import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.services.typeConversion.languages.TypeLanguageRegistry
import java.util.Locale

object JsonToTypeNamingSupport {
    private val invalidIdentifierCharacters = Regex("[^A-Za-z0-9]+")
    private val camelCaseBoundary = Regex("([a-z0-9])([A-Z])")
    private val leadingDigits = Regex("^[0-9]+")

    internal class NameAllocator(
        private val key: (String) -> String = { it },
        usedNames: Set<String> = emptySet(),
    ) {
        private val usedKeys = usedNames.mapTo(HashSet(), key)
        private val nextSuffix = HashMap<String, Int>()

        fun allocate(baseName: String): String {
            val baseKey = key(baseName)
            if (usedKeys.add(baseKey)) return baseName
            var suffix = nextSuffix[baseKey] ?: 2
            var candidate: String
            do {
                candidate = "$baseName${suffix++}"
            } while (!usedKeys.add(key(candidate)))
            nextSuffix[baseKey] = suffix
            return candidate
        }
    }

    fun toFieldName(
        rawName: String,
        namingConvention: NamingConvention,
        language: SupportedLanguage,
        usedNames: Set<String> = emptySet(),
    ): String {
        val words = splitWords(rawName).ifEmpty { listOf("value") }
        val convention = language.getSupportedNamingConvention(namingConvention)
        val normalizedName = applyNamingConvention(words, convention).sanitizeIdentifier("value")
        val policy = TypeLanguageRegistry.forLanguage(language).policy
        val escapedName = policy.escapeFieldName(normalizedName, suffix = "Value")
        if (usedNames.isEmpty()) return escapedName
        return NameAllocator(policy::fieldNameKey, usedNames).allocate(escapedName)
    }

    fun toTypeName(rawName: String): String {
        val words = splitWords(rawName).ifEmpty { listOf("Root") }
        return applyNamingConvention(words, NamingConvention.PASCAL_CASE).sanitizeIdentifier("Root")
    }

    fun buildNestedTypeName(
        parentTypeName: String,
        fieldSourceName: String,
    ): String {
        return toTypeName("$parentTypeName ${singularize(fieldSourceName)}")
    }

    fun singularize(rawName: String): String {
        val trimmedName = rawName.trim()
        return when {
            trimmedName.endsWith("ies", ignoreCase = true) && trimmedName.length > 3 ->
                trimmedName.dropLast(3) + "y"
            trimmedName.endsWith("ses", ignoreCase = true) && trimmedName.length > 3 ->
                trimmedName.dropLast(2)
            trimmedName.endsWith("s", ignoreCase = true) && trimmedName.length > 1 ->
                trimmedName.dropLast(1)
            else -> trimmedName
        }
    }

    fun isValidTypeIdentifier(candidate: String): Boolean {
        return candidate.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))
    }

    private fun splitWords(rawName: String): List<String> {
        val withSpaces = rawName
            .replace(camelCaseBoundary, "$1 $2")
            .replace(invalidIdentifierCharacters, " ")
        return withSpaces
            .trim()
            .split(' ')
            .filter(String::isNotBlank)
            .map { it.lowercase(Locale.ENGLISH) }
    }

    private fun applyNamingConvention(
        words: List<String>,
        namingConvention: NamingConvention,
    ): String {
        return when (namingConvention) {
            NamingConvention.CAMEL_CASE -> {
                words.first().lowercase(Locale.ENGLISH) +
                    words.drop(1).joinToString("") { it.replaceFirstChar(Char::titlecase) }
            }
            NamingConvention.PASCAL_CASE -> words.joinToString("") { it.replaceFirstChar(Char::titlecase) }
            NamingConvention.SNAKE_CASE -> words.joinToString("_")
        }
    }

    private fun String.sanitizeIdentifier(fallback: String): String {
        val withoutLeadingDigits = replace(leadingDigits, "")
        return withoutLeadingDigits.ifBlank { fallback }
    }
}
