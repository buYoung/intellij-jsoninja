package com.livteam.jsoninja.services.schema

import kotlin.random.Random

/** A single repeated character class, optionally surrounded by literal text. Other patterns use the normal fallback. */
internal object JsonSchemaPatternGenerator {
    private val repeatedClass = Regex(
        """([\w -]*)(\\[dw]|\[[^\]]+]|\.)([+*?]|\{(\d+)(,(\d*))?})?([\w -]*)"""
    )
    private val literal = Regex("""[\w -]+""")

    fun generate(
        pattern: String,
        minimumLength: Int,
        maximumLength: Int,
        checkLength: (Int) -> Unit,
        checkCancellation: () -> Unit
    ): String? {
        val expression = pattern.removePrefix("^").removeSuffix("$")
        if (literal.matches(expression)) return expression
        val match = repeatedClass.matchEntire(expression) ?: return null
        val (prefix, token, quantifier, count, range, end, suffix) = match.destructured
        val fixedLength = prefix.length + suffix.length
        if (fixedLength > maximumLength) return null
        val lower = when (quantifier) {
            "", "+" -> 1
            "*", "?" -> 0
            else -> count.toIntOrNull() ?: return null
        }
        val upper = when {
            quantifier == "" || quantifier == "?" -> 1
            end.isNotEmpty() -> end.toIntOrNull() ?: return null
            range.isEmpty() && count.isNotEmpty() -> lower
            else -> Int.MAX_VALUE
        }
        val minimum = maxOf(lower, minimumLength - fixedLength)
        val maximum = minOf(upper, maximumLength - fixedLength)
        if (minimum > maximum) return null
        val repeats = Random.nextInt(4, 12).coerceIn(minimum, maximum)
        checkLength(fixedLength + repeats)
        val characterClass = Regex(token)
        val alphabet = ('!'..'~').filter { characterClass.matches(it.toString()) }
        if (alphabet.isEmpty()) return null
        return buildString(fixedLength + repeats) {
            append(prefix)
            repeat(repeats) {
                if (it % 4096 == 0) checkCancellation()
                append(alphabet.random())
            }
            append(suffix)
        }
    }
}
