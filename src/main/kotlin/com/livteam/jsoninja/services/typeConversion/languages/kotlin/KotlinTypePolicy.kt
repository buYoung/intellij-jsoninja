package com.livteam.jsoninja.services.typeConversion.languages.kotlin

import com.livteam.jsoninja.model.typeConversion.TypeDeclarationKind
import com.livteam.jsoninja.services.typeConversion.languages.TypeLanguagePolicy

internal object KotlinTypePolicy : TypeLanguagePolicy {
    override val objectDeclarationKind = TypeDeclarationKind.CLASS
    private val reservedTypeNames = setOf(
        "List", "Map", "Any", "String", "Long", "Double", "Boolean", "SerialName", "JsonProperty",
    )

    override fun escapeDeclarationName(candidate: String): String =
        if (candidate in reservedTypeNames) "${candidate}Model" else candidate

    override fun fieldNameKey(candidate: String): String = candidate.replaceFirstChar(Char::titlecase)

    override val reservedFieldNames = setOf(
            "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface",
            "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias",
            "typeof", "val", "var", "when", "while", "data", "Class",
        )
    override fun escapeLiteralCharacter(character: Char): String? = when (character) {
        '$' -> "\\$"
        '\u000C' -> "\\u000c"
        else -> null
    }
}
