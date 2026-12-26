package com.livteam.jsoninja.services

import com.fasterxml.jackson.core.JsonLocation
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.io.ContentReference
import java.math.BigInteger

/** Normalizes JSON5 tokens before Jackson parsing, without rewriting string contents as syntax. */
internal class Json5InputNormalizer(
    private val source: String,
    private val maxNumberLength: Int = StreamReadConstraints.defaults().maxNumberLength
) {
    private var offset = 0
    private val output = StringBuilder()
    var needsLocationMapping = false
        private set

    fun normalize(): String {
        output.ensureCapacity(source.length)
        while (offset < source.length) {
            appendNext()
            if (offset != output.length) needsLocationMapping = true
        }
        return output.toString()
    }

    // Replay only on a syntax error, rather than allocating a source map for every document.
    fun originalLocation(normalizedOffset: Int): JsonLocation {
        var remaining = normalizedOffset
        while (offset < source.length && remaining > 0) {
            val start = offset
            output.clear()
            appendNext()
            if (output.length > remaining) return locationAt(start + minOf(remaining, offset - start))
            remaining -= output.length
        }
        return locationAt(offset)
    }

    private fun appendNext() {
        when (val character = source[offset]) {
            '"', '\'' -> appendString()
            '/', '\uFEFF' -> appendTrivia()
            '{', '}', '[', ']', ':', ',' -> {
                output.append(character)
                offset++
            }
            else -> if (isWhitespace(character)) appendTrivia() else appendToken()
        }
    }

    private fun appendTrivia() {
        val startOffset = offset
        skipTrivia()
        if (offset == startOffset) fail("Unexpected token")
        for (index in startOffset until offset) {
            output.append(when (val character = source[index]) {
                '\n', '\r' -> character
                '\u2028', '\u2029' -> {
                    needsLocationMapping = true
                    '\n'
                }
                else -> ' '
            })
        }
    }

    private fun skipTrivia() {
        while (offset < source.length) {
            when {
                isWhitespace(source[offset]) -> offset++
                source.startsWith("//", offset) -> {
                    offset += 2
                    while (offset < source.length && !isLineTerminator(source[offset])) offset++
                }
                source.startsWith("/*", offset) -> {
                    val endOffset = source.indexOf("*/", offset + 2)
                    if (endOffset < 0) fail("Unterminated comment")
                    offset = endOffset + 2
                }
                else -> return
            }
        }
    }

    private fun appendString() {
        val quote = source[offset++]
        output.append('"')
        var runStart = offset
        while (offset < source.length) {
            val character = source[offset]
            if (character >= ' ' &&
                character != quote &&
                character != '\\' &&
                character != '"' &&
                character != '\u2028' &&
                character != '\u2029'
            ) {
                offset++
                continue
            }

            if (offset > runStart) {
                output.append(source, runStart, offset)
            }
            offset++
            when (character) {
                quote -> {
                    output.append('"')
                    return
                }
                '\n', '\r' -> fail("Unescaped line break", offset - 1)
                '\\' -> {
                    if (offset == source.length) fail("Unterminated escape")
                    when (val escaped = source[offset++]) {
                        '\n', '\u2028', '\u2029' -> needsLocationMapping = true
                        '\r' -> {
                            needsLocationMapping = true
                            if (source.getOrNull(offset) == '\n') offset++
                        }
                        'b' -> appendStringCharacter('\b')
                        'f' -> appendStringCharacter('\u000C')
                        'n' -> appendStringCharacter('\n')
                        'r' -> appendStringCharacter('\r')
                        't' -> appendStringCharacter('\t')
                        'v' -> appendStringCharacter('\u000B')
                        '0' -> {
                            if (source.getOrNull(offset) in '0'..'9') fail("Invalid zero escape")
                            appendStringCharacter('\u0000')
                        }
                        'x' -> appendStringCharacter(readHexCharacter(2))
                        'u' -> appendStringCharacter(readHexCharacter(4))
                        in '1'..'9' -> fail("Invalid numeric escape", offset - 1)
                        else -> appendStringCharacter(escaped)
                    }
                }
                else -> appendStringCharacter(character)
            }
            runStart = offset
        }
        fail("Unterminated string")
    }

    private fun appendStringCharacter(character: Char) {
        when (character) {
            '"' -> output.append("\\\"")
            '\\' -> output.append("\\\\")
            else -> if (character < ' ' || character == '\u2028' || character == '\u2029') {
                output.append("\\u").append(character.code.toString(16).padStart(4, '0'))
            } else {
                output.append(character)
            }
        }
    }

    private fun readHexCharacter(digitCount: Int): Char {
        if (offset + digitCount > source.length) fail("Incomplete character escape")
        val digits = source.substring(offset, offset + digitCount)
        val invalid = digits.indexOfFirst { !isHexDigit(it) }
        if (invalid >= 0) fail("Invalid character escape", offset + invalid)
        offset += digitCount
        return digits.toInt(16).toChar()
    }

    private fun appendToken() {
        val startOffset = offset
        while (offset < source.length && !isWhitespace(source[offset]) && !isTokenDelimiter(source[offset])) offset++
        if (offset == startOffset) fail("Unexpected token")
        val token = source.substring(startOffset, offset)
        val tokenEnd = offset
        skipTrivia()
        val isIdentifier = source.getOrNull(offset) == ':'
        offset = tokenEnd
        if (isIdentifier) {
            appendIdentifier(token)
            return
        }
        val firstChar = token[0]
        when {
            token == "true" || token == "false" || token == "null" -> output.append(token)
            isNonFiniteNumberToken(token) ->
                fail("Non-finite numbers cannot be converted to JSON", startOffset)
            (firstChar == '0' || firstChar == '+' || firstChar == '-') &&
                token.length >= 3 &&
                (token.indexOf('x') >= 0 || token.indexOf('X') >= 0) &&
                HEX_NUMBER.matches(token) -> {
                val digitStart = if (firstChar == '0') 2 else 3
                if (token.length - digitStart > maxNumberLength) fail("Hex number too long", startOffset)
                // Keep -0 in the token stream. A numeric tree alone cannot represent its sign.
                if (firstChar == '-') output.append('-')
                output.append(BigInteger(token.substring(digitStart), 16))
            }
            (firstChar in '0'..'9' || firstChar == '+' || firstChar == '-' || firstChar == '.') &&
                DECIMAL_NUMBER.matches(token) -> {
                var number = token.removePrefix("+")
                if (number.startsWith('.')) number = "0$number"
                if (number.startsWith("-.")) number = "-0${number.substring(1)}"
                val exponentOffset = number.indexOfFirst { it == 'e' || it == 'E' }.let {
                    if (it < 0) number.length else it
                }
                if (number[exponentOffset - 1] == '.') {
                    number = number.substring(0, exponentOffset) + "0" + number.substring(exponentOffset)
                }
                output.append(number)
            }
            else -> output.append(token)
        }
    }

    private fun appendIdentifier(token: String) {
        val identifier = StringBuilder()
        var tokenOffset = 0
        while (tokenOffset < token.length) {
            if (token[tokenOffset] == '\\') {
                if (token.getOrNull(tokenOffset + 1) != 'u' || tokenOffset + 6 > token.length) {
                    fail("Invalid identifier escape", offset - token.length + tokenOffset)
                }
                val digits = token.substring(tokenOffset + 2, tokenOffset + 6)
                val invalid = digits.indexOfFirst { !isHexDigit(it) }
                if (invalid >= 0) fail("Invalid identifier escape", offset - token.length + tokenOffset + 2 + invalid)
                identifier.append(digits.toInt(16).toChar())
                tokenOffset += 6
            } else {
                identifier.append(token[tokenOffset++])
            }
        }
        val codePoints = identifier.toString().codePoints().toArray()
        if (codePoints.isEmpty() || !isIdentifierStart(codePoints.first()) ||
            codePoints.drop(1).any { !isIdentifierPart(it) }
        ) fail("Invalid identifier", offset - token.length)
        output.append('"').append(identifier).append('"')
    }

    private fun fail(message: String, index: Int = offset): Nothing =
        throw JsonParseException(null, message, locationAt(index))

    private fun locationAt(index: Int): JsonLocation {
        var line = 1
        var lineStart = 0
        for (i in 0 until index) {
            if (isLineTerminator(source[i])) {
                if (source[i] != '\n' || i == 0 || source[i - 1] != '\r') line++
                lineStart = i + 1
            }
        }
        return JsonLocation(ContentReference.unknown(), index.toLong(), line, index - lineStart + 1)
    }

    companion object {
        fun isTriviaOnly(text: String): Boolean {
            val first = text.firstOrNull { !isWhitespace(it) } ?: return true
            if (first != '/') return false
            val scanner = Json5InputNormalizer(text)
            return try {
                scanner.skipTrivia()
                scanner.offset == text.length
            } catch (_: JsonParseException) {
                false
            }
        }

        fun isLineTerminator(character: Char): Boolean = character in "\n\r\u2028\u2029"

        private fun isHexDigit(character: Char): Boolean =
            character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

        private val HEX_NUMBER = Regex("[+-]?0[xX][0-9a-fA-F]+")
        private val DECIMAL_NUMBER = Regex("[+-]?(?:(?:0|[1-9][0-9]*)(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

        private fun isTokenDelimiter(character: Char): Boolean = when (character) {
            '{', '}', '[', ']', ':', ',', '/', '"', '\'' -> true
            else -> false
        }

        private fun isNonFiniteNumberToken(token: String): Boolean {
            val unsigned = when (token[0]) {
                '+', '-' -> token.substring(1)
                else -> token
            }
            return unsigned == "Infinity" || unsigned == "NaN"
        }

        fun isWhitespace(character: Char): Boolean = when (character) {
            ' ', '\t', '\n', '\r', '\u000B', '\u000C', '\u00A0', '\uFEFF', '\u2028', '\u2029' -> true
            else -> Character.getType(character) == Character.SPACE_SEPARATOR.toInt()
        }

        private fun isIdentifierStart(codePoint: Int): Boolean =
            codePoint == '_'.code || codePoint == '$'.code || Character.isLetter(codePoint) ||
                Character.getType(codePoint) == Character.LETTER_NUMBER.toInt()

        private fun isIdentifierPart(codePoint: Int): Boolean {
            if (isIdentifierStart(codePoint) || codePoint == 0x200C || codePoint == 0x200D) return true
            return when (Character.getType(codePoint)) {
                Character.NON_SPACING_MARK.toInt(),
                Character.COMBINING_SPACING_MARK.toInt(),
                Character.DECIMAL_DIGIT_NUMBER.toInt(),
                Character.CONNECTOR_PUNCTUATION.toInt() -> true
                else -> false
            }
        }
    }
}
