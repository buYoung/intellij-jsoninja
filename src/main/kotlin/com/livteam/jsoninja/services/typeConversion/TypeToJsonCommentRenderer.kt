package com.livteam.jsoninja.services.typeConversion

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.livteam.jsoninja.model.JsonFormatState

internal class TypeToJsonCommentRenderer(private val objectMapper: ObjectMapper) {
    fun render(
        document: JsonNode,
        optionalFields: Map<ObjectNode, Set<String>>,
        formatState: JsonFormatState,
        scope: TypeToJsonGenerationScope = TypeToJsonGenerationScope(),
    ): String = scope.render { writer ->
        val minified = formatState == JsonFormatState.UGLIFY
        val sortKeys = scope.usesSorting(formatState)
        val indent = if (minified) "" else " ".repeat(scope.indentSize)

        fun writeValue(value: Any, inBlockComment: Boolean) {
            val encoded = objectMapper.writeValueAsString(value)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
            writer.write(if (inBlockComment) encoded.replace("*/", "*\\/") else encoded)
        }

        fun fitsOnOneLine(node: JsonNode): Boolean = when {
            node.isArray -> node.all(::fitsOnOneLine)
            node.isObject -> node.isEmpty
            else -> true
        }

        // Carry the line-comment prefix into nested values rather than buffering each subtree.
        fun writeNode(node: JsonNode, prefix: String, inBlockComment: Boolean) {
            scope.checkCancellation()
            val childPrefix = prefix + indent
            if (node is ObjectNode) {
                writer.write("{")
                val entries = if (sortKeys) node.properties().sortedBy { it.key } else node.properties()
                entries.forEachIndexed { index, field ->
                    val optional = !inBlockComment && field.key in optionalFields[node].orEmpty()
                    val linePrefix = if (optional && !minified) childPrefix + "// " else childPrefix
                    if (!minified) writer.write("\n$linePrefix")
                    if (optional && minified) writer.write("/*")
                    val inBlock = inBlockComment || (optional && minified)
                    writeValue(field.key, inBlock)
                    writer.write(if (minified) ":" else ": ")
                    writeNode(field.value, linePrefix, inBlock)
                    if (index < node.size() - 1) writer.write(",")
                    if (optional && minified) writer.write("*/")
                }
                if (!minified && !node.isEmpty) writer.write("\n$prefix")
                writer.write("}")
            } else if (node.isArray) {
                writer.write("[")
                val inline = minified || formatState.usesCompactArrays() && fitsOnOneLine(node)
                node.forEachIndexed { index, value ->
                    if (index > 0) writer.write(if (inline && !minified) ", " else ",")
                    if (!inline) writer.write("\n$childPrefix")
                    writeNode(value, childPrefix, inBlockComment)
                }
                if (!inline && !node.isEmpty) writer.write("\n$prefix")
                writer.write("]")
            } else {
                writeValue(node, inBlockComment)
            }
        }
        writeNode(document, "", false)
    }
}
