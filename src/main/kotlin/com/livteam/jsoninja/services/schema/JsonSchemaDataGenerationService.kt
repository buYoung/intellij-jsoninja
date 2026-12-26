package com.livteam.jsoninja.services.schema

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.RandomJsonDataCreator
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationConfig
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationMode
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import com.networknt.schema.Schema
import java.io.IOException
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException

@Service(Service.Level.PROJECT)
class JsonSchemaDataGenerationService(private val project: Project) : Disposable {
    private val LOG = logger<JsonSchemaDataGenerationService>()
    private val validationService by lazy { project.service<JsonSchemaValidationService>() }
    private val normalizer by lazy { project.service<JsonSchemaNormalizer>() }
    private val valueGenerator by lazy { project.service<JsonSchemaValueGenerator>() }
    private val mapperService by lazy { service<JsonObjectMapperService>() }
    private val objectMapper get() = mapperService.standardObjectMapper
    private val randomJsonDataCreator by lazy { RandomJsonDataCreator() }

    private val preparedSchemaCacheLock = Any()
    private val preparedSchemaCache = object : LinkedHashMap<PreparedSchemaCacheKey, CachedPreparedSchema>(
        MAX_PREPARED_SCHEMA_CACHE_SIZE,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PreparedSchemaCacheKey, CachedPreparedSchema>?): Boolean {
            return size > MAX_PREPARED_SCHEMA_CACHE_SIZE
        }
    }

    data class PreparedSchema(
        val resolvedSchemaNode: JsonNode,
        val compiledSchema: Schema,
        val rootConstraint: JsonSchemaConstraint
    )

    private data class PreparedSchemaCacheKey(
        val schemaText: String,
        val retrievalUri: String?
    )

    private class CachedPreparedSchema(
        val preparedSchema: PreparedSchema,
        val referencedFileTimestamps: Map<Path, Long>
    ) {
        fun isFresh(checkCancellation: () -> Unit): Boolean {
            for ((path, expectedTimestamp) in referencedFileTimestamps) {
                checkCancellation()
                val currentTimestamp = try {
                    Files.getLastModifiedTime(path).toMillis()
                } catch (_: IOException) {
                    return false
                }
                if (currentTimestamp != expectedTimestamp) return false
            }
            return true
        }
    }

    /**
     * EDT에서 호출 가능한 가벼운 스키마 텍스트 검증 (JSON 파싱 + 기본 구조 확인만 수행).
     * 전체 $ref 해석 및 networknt 컴파일은 수행하지 않음.
     */
    fun validateSchemaText(schemaText: String) {
        validationService.parseStrictSchema(schemaText)
    }

    fun prepareSchema(schemaText: String): PreparedSchema = prepareSchema(schemaText, null)

    fun prepareSchema(schemaText: String, retrievalUri: String?): PreparedSchema =
        prepareSchema(schemaText, retrievalUri) { ProgressManager.checkCanceled() }

    private fun prepareSchema(schemaText: String, retrievalUri: String?, checkCancellation: () -> Unit): PreparedSchema {
        val cacheKey = PreparedSchemaCacheKey(schemaText, retrievalUri)
        synchronized(preparedSchemaCacheLock) {
            val cached = preparedSchemaCache[cacheKey]
            if (cached != null) {
                if (cached.isFresh(checkCancellation)) {
                    return cached.preparedSchema
                }
                preparedSchemaCache.remove(cacheKey)
            }
        }

        val parsedSchemaNode = validationService.parseStrictSchema(schemaText)
        val normalizedWithMetadata = normalizer.normalizeWithMetadata(parsedSchemaNode, retrievalUri, checkCancellation)
        checkCancellation()
        val normalizedJsonSchema = normalizedWithMetadata.normalized
        val schemaValidationResult = validationService.validateSchema(normalizedJsonSchema.resolvedSchemaNode)
        if (!schemaValidationResult.isValid || schemaValidationResult.compiledSchema == null) {
            throw JsonSchemaGenerationException(
                message = schemaValidationResult.errorMessage ?: LocalizationBundle.message("validation.error.schema.invalid"),
                jsonPointer = schemaValidationResult.jsonPointer
            )
        }

        val preparedSchema = PreparedSchema(
            resolvedSchemaNode = normalizedJsonSchema.resolvedSchemaNode,
            compiledSchema = schemaValidationResult.compiledSchema,
            rootConstraint = normalizedJsonSchema.rootConstraint
        )
        checkCancellation()
        // Remote documents are shared within normalization, never across generation requests.
        if (normalizedWithMetadata.hasRemoteReferences) return preparedSchema
        synchronized(preparedSchemaCacheLock) {
            preparedSchemaCache[cacheKey] = CachedPreparedSchema(
                preparedSchema = preparedSchema,
                referencedFileTimestamps = normalizedWithMetadata.referencedFileTimestamps
            )
        }
        return preparedSchema
    }

    override fun dispose() {
        synchronized(preparedSchemaCacheLock) {
            preparedSchemaCache.clear()
        }
    }

    fun generateFromSchema(config: JsonGenerationConfig): String = generateFromSchema(config) { ProgressManager.checkCanceled() }

    fun generateFromSchema(config: JsonGenerationConfig, checkCancellation: () -> Unit): String {
        checkCancellation()
        if (config.generationMode != JsonGenerationMode.SCHEMA) {
            throw JsonSchemaGenerationException("Schema generation mode is required for generateFromSchema.")
        }

        if (config.schemaOutputCount !in 1..100) {
            throw JsonSchemaGenerationException(LocalizationBundle.message("dialog.generate.json.validation.integer.range", 1, 100))
        }

        val prepared = prepareSchema(config.schemaText, config.schemaRetrievalUri, checkCancellation)
        val output = SchemaOutput(checkCancellation)
        val commented = config.schemaPropertyGenerationMode == SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL_COMMENTED
        if (commented) {
            if (config.schemaOutputCount > 1) output.write("[\n")
            repeat(config.schemaOutputCount) { index ->
                checkCancellation()
                val active = generateSingleNode(prepared, SchemaPropertyGenerationMode.REQUIRED_ONLY, checkCancellation)
                output.countNodes(active)
                val complete = buildCommentPreview(prepared, active, output)
                if (index > 0) output.write(",\n")
                val indent = if (config.schemaOutputCount > 1) INDENT_UNIT else ""
                output.write(indent)
                renderCommentedNode(active, complete, indent, false, output)
            }
            if (config.schemaOutputCount > 1) output.write("\n]")
        } else {
            writeGeneratedNodes(prepared, config, output)
        }

        checkCancellation()
        val text = if (config.isJson5 && !commented) {
            randomJsonDataCreator.applyJson5Features(output.toString(), checkCancellation).also { output.checkSize(it.length) }
        } else output.toString()
        validateOutput(text, prepared, config.schemaOutputCount, commented || config.isJson5, checkCancellation)
        if (commented) {
            val uncommented = COMMENT_PREFIX.replace(text) {
                checkCancellation()
                ""
            }
            validateOutput(uncommented, prepared, config.schemaOutputCount, false, checkCancellation)
        }
        checkCancellation()
        return text
    }

    private fun writeGeneratedNodes(prepared: PreparedSchema, config: JsonGenerationConfig, output: SchemaOutput) {
        try {
            objectMapper.factory.createGenerator(output).use { generator ->
                generator.useDefaultPrettyPrinter()
                if (config.schemaOutputCount > 1) generator.writeStartArray()
                repeat(config.schemaOutputCount) {
                    output.checkCancellation()
                    val node = generateSingleNode(prepared, config.schemaPropertyGenerationMode, output.checkCancellation)
                    output.countNodes(node)
                    generator.writeTree(node)
                }
                if (config.schemaOutputCount > 1) generator.writeEndArray()
            }
        } catch (exception: JsonProcessingException) {
            // Jackson may wrap a cancellation or size limit thrown by the writer.
            when (val cause = exception.cause) {
                is CancellationException, is ProcessCanceledException, is JsonSchemaGenerationException -> throw cause
                else -> throw exception
            }
        }
    }

    private fun validateOutput(
        text: String,
        prepared: PreparedSchema,
        count: Int,
        isJson5: Boolean,
        checkCancellation: () -> Unit
    ) {
        checkCancellation()
        val root = try {
            (if (isJson5) mapperService.objectMapper else validationService.getStrictObjectMapper()).readTree(text)
        } catch (exception: JsonProcessingException) {
            throw JsonSchemaGenerationException(LocalizationBundle.message("dialog.generate.json.error.generic"), "#", exception)
        }
        if (root.isMissingNode || count > 1 && (!root.isArray || root.size() != count)) {
            throw JsonSchemaGenerationException(LocalizationBundle.message("dialog.generate.json.error.generic"), "#")
        }
        repeat(count) { index ->
            checkCancellation()
            validateNode(prepared, if (count == 1) root else root[index])
        }
    }

    private fun validateNode(prepared: PreparedSchema, node: JsonNode) {
        val result = validationService.validateInstance(prepared.compiledSchema, node)
        if (!result.isValid) {
            throw JsonSchemaGenerationException(
                result.errorMessage ?: LocalizationBundle.message("dialog.generate.json.error.generic"), result.jsonPointer
            )
        }
    }

    private fun generateSingleNode(
        prepared: PreparedSchema,
        mode: SchemaPropertyGenerationMode,
        checkCancellation: () -> Unit
    ): JsonNode {
        val failure = try {
            val node = valueGenerator.generateValue(prepared.rootConstraint, mode, checkCancellation)
            checkCancellation()
            validateNode(prepared, node)
            return node
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ProcessCanceledException) {
            throw exception
        } catch (exception: Exception) {
            exception
        }

        LOG.debug("Primary generation failed. Trying fallback candidates.", failure)
        for (candidate in fallbackCandidates(prepared.rootConstraint, mode, checkCancellation)) {
            checkCancellation()
            if (validationService.validateInstance(prepared.compiledSchema, candidate).isValid) return candidate
        }
        // An unsatisfiable schema is a recoverable input error. Preserve its original diagnostic and pointer.
        if (failure is JsonSchemaGenerationException) throw failure
        throw JsonSchemaGenerationException(LocalizationBundle.message("dialog.generate.json.error.generic"), "#", failure)
    }

    private data class OptionalProperty(val parent: ObjectNode, val name: String, val value: JsonNode)

    private fun buildCommentPreview(prepared: PreparedSchema, active: JsonNode, output: SchemaOutput): JsonNode {
        if (!active.isContainerNode) return active
        val complete = active.deepCopy<JsonNode>()
        val optional = mutableListOf<OptionalProperty>()
        val suggested = tryGenerate(prepared.rootConstraint, SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL, output.checkCancellation)
        collectOptionalProperties(complete, suggested, listOf(prepared.rootConstraint), optional, output)
        if (optional.isEmpty()) return active

        // Validate additions together first: dependent properties can require each other.
        for (property in optional) {
            output.checkCancellation()
            property.parent.set<JsonNode>(property.name, property.value)
        }
        if (validationService.validateInstance(prepared.compiledSchema, complete).isValid) return complete

        // Keep a compatible subset for e.g. maxProperties, not, or closed allOf branches.
        for (property in optional) {
            output.checkCancellation()
            property.parent.remove(property.name)
        }
        for (property in optional.take(MAX_PREVIEW_RETRIES)) {
            output.checkCancellation()
            property.parent.set<JsonNode>(property.name, property.value)
            if (!validationService.validateInstance(prepared.compiledSchema, complete).isValid) {
                property.parent.remove(property.name)
            }
        }
        return complete
    }

    private fun collectOptionalProperties(
        node: JsonNode,
        suggested: JsonNode?,
        constraints: List<JsonSchemaConstraint>,
        optional: MutableList<OptionalProperty>,
        output: SchemaOutput
    ) {
        if (!node.isContainerNode || constraints.isEmpty()) return
        val applicable = mutableListOf<JsonSchemaConstraint>()
        fun collect(constraint: JsonSchemaConstraint) {
            output.checkCancellation()
            when (constraint) {
                is CompositeSchemaConstraint -> {
                    constraint.baseConstraint?.let { collect(it) }
                    constraint.allOfConstraints.forEach { collect(it) }
                    for (branch in constraint.anyOfConstraints + constraint.oneOfConstraints) {
                        output.checkCancellation()
                        if (validationService.validateAgainstSchemaNode(branch.schemaNode, node)) collect(branch)
                    }
                    constraint.ifConstraint?.let { condition ->
                        val matches = validationService.validateAgainstSchemaNode(condition.schemaNode, node)
                        (if (matches) constraint.thenConstraint else constraint.elseConstraint)?.let { collect(it) }
                    }
                }
                is ObjectSchemaConstraint -> {
                    applicable.add(constraint)
                    for ((trigger, dependent) in constraint.dependentSchemaConstraints) {
                        if (node.has(trigger)) collect(dependent)
                    }
                }
                is ArraySchemaConstraint -> applicable.add(constraint)
                else -> Unit
            }
        }
        constraints.forEach { collect(it) }
        if (node is ArrayNode) {
            val arrays = applicable.filterIsInstance<ArraySchemaConstraint>()
            node.forEachIndexed { index, child ->
                output.checkCancellation()
                val items = arrays.mapNotNull { it.prefixItemConstraints.getOrNull(index) ?: it.itemConstraint }
                collectOptionalProperties(child, suggested?.get(index), items, optional, output)
            }
        } else if (node is ObjectNode) {
            val properties = linkedMapOf<String, MutableList<JsonSchemaConstraint>>()
            for (schema in applicable.filterIsInstance<ObjectSchemaConstraint>()) {
                for ((name, property) in schema.propertyConstraints) {
                    output.checkCancellation()
                    properties.getOrPut(name) { mutableListOf() }.add(property)
                }
            }
            for ((name, candidates) in properties) {
                output.checkCancellation()
                if (node.has(name)) {
                    collectOptionalProperties(node.path(name), suggested?.get(name), candidates, optional, output)
                    continue
                }
                if (candidates.any { it is BooleanLiteralSchemaConstraint && !it.allowsAllValues }) continue
                val candidate = suggested?.get(name) ?: candidates.asReversed().firstNotNullOfOrNull { constraint ->
                    tryGenerate(constraint, SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL, output.checkCancellation)
                } ?: continue
                output.countNodes(candidate)
                optional.add(OptionalProperty(node, name, candidate))
            }
        }
    }

    private fun renderCommentedNode(
        active: JsonNode,
        complete: JsonNode,
        indent: String,
        commented: Boolean,
        output: SchemaOutput
    ) {
        output.checkCancellation()
        val childIndent = indent + INDENT_UNIT
        val prefix = if (commented) "// " else ""
        when {
            active.isObject -> {
                output.write("{")
                var index = 0
                // The last active property needs a comma if any following comment is enabled.
                for ((name, value) in complete.properties()) {
                    output.checkCancellation()
                    val isOptional = !active.has(name)
                    val comment = if (commented || isOptional) "// " else ""
                    output.write("\n$childIndent$comment${json5Literal(name)}: ")
                    renderCommentedNode(active.get(name) ?: value, value, childIndent, commented || isOptional, output)
                    if (++index < complete.size()) output.write(",")
                }
                output.write("\n$indent$prefix}")
            }
            active.isArray -> {
                output.write("[")
                active.forEachIndexed { index, element ->
                    if (index > 0) output.write(",")
                    output.write("\n$childIndent$prefix")
                    renderCommentedNode(element, complete.path(index), childIndent, commented, output)
                }
                if (!active.isEmpty) output.write("\n$indent$prefix")
                output.write("]")
            }
            else -> output.write(json5Literal(active))
        }
    }

    // U+2028/U+2029 terminate a JSON5 line comment even inside a commented-out string.
    private fun json5Literal(value: Any): String = objectMapper.writeValueAsString(value)
        .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    private fun tryGenerate(
        constraint: JsonSchemaConstraint,
        mode: SchemaPropertyGenerationMode,
        checkCancellation: () -> Unit
    ): JsonNode? = try {
        valueGenerator.generateValue(constraint, mode, checkCancellation)
    } catch (_: JsonSchemaGenerationException) {
        null
    }

    private fun fallbackCandidates(
        constraint: JsonSchemaConstraint,
        mode: SchemaPropertyGenerationMode,
        checkCancellation: () -> Unit
    ): Sequence<JsonNode> = sequence {
        checkCancellation()
        val schema = constraint.schemaNode
        if (schema.isBoolean && !schema.booleanValue()) return@sequence
        schema.get("const")?.let { yield(it) }
        if (schema.path("enum").isArray) for (value in schema.path("enum")) yield(value)
        if (mode != SchemaPropertyGenerationMode.REQUIRED_ONLY) {
            schema.get("default")?.let { yield(it) }
            if (schema.path("examples").isArray) for (value in schema.path("examples")) yield(value)
            // Optional additions can make an otherwise valid instance fail (e.g. not, dependencies).
            tryGenerate(constraint, SchemaPropertyGenerationMode.REQUIRED_ONLY, checkCancellation)?.let { yield(it) }
        }
        if (constraint is CompositeSchemaConstraint) {
            val branches = constraint.anyOfConstraints + constraint.oneOfConstraints + constraint.allOfConstraints +
                listOfNotNull(constraint.thenConstraint, constraint.elseConstraint, constraint.baseConstraint)
            for (branch in branches) {
                checkCancellation()
                tryGenerate(branch, mode, checkCancellation)?.let { yield(it) }
            }
        }

        // Keep the minimal witnesses independent of each other: an impossible numeric branch must not
        // discard an otherwise useful empty object, string, or array. The full schema gates every yield.
        val type = schema.path("type")
        fun allows(name: String) = type.isMissingNode || type.asText() == name || type.any { it.asText() == name }
        if (allows("object")) {
            yield(objectMapper.createObjectNode())
            if (constraint is ObjectSchemaConstraint && constraint.requiredProperties.isNotEmpty()) {
                minimalObject(constraint, checkCancellation)?.let { yield(it) }
            }
        }
        if (allows("array")) yield(objectMapper.createArrayNode())
        if (allows("string")) {
            yield(TextNode(""))
            yield(TextNode("value"))
        }
        if (allows("integer") || allows("number")) {
            yield(objectMapper.nodeFactory.numberNode(0))
            yield(objectMapper.nodeFactory.numberNode(1))
            val numeric = try {
                JsonSchemaNumericGenerator.fromSchema(schema, allows("integer"), constraint.jsonPointer)
            } catch (_: JsonSchemaGenerationException) {
                null
            }
            if (numeric != null) yield(numeric)
        }
        if (allows("boolean")) {
            yield(objectMapper.nodeFactory.booleanNode(false))
            yield(objectMapper.nodeFactory.booleanNode(true))
        }
        if (allows("null")) yield(NullNode.instance)
    }

    private fun minimalObject(constraint: ObjectSchemaConstraint, checkCancellation: () -> Unit): ObjectNode? {
        val result = objectMapper.createObjectNode()
        val budget = SchemaOutput(checkCancellation)
        for (name in constraint.requiredProperties) {
            checkCancellation()
            val rule = constraint.propertyConstraints[name] ?: constraint.additionalPropertiesConstraint
            val value = if (rule == null) TextNode("value") else {
                val compiled = validationService.compileSchema(rule.schemaNode)
                fallbackCandidates(rule, SchemaPropertyGenerationMode.REQUIRED_ONLY, checkCancellation).firstOrNull {
                    checkCancellation()
                    validationService.validateInstance(compiled, it).isValid
                } ?: tryGenerate(rule, SchemaPropertyGenerationMode.REQUIRED_ONLY, checkCancellation) ?: return null
            }
            budget.countNodes(value)
            result.set<JsonNode>(name, value)
        }
        return result
    }

    /** One budget for all requested instances, including commented previews and serialized indentation. */
    private class SchemaOutput(val checkCancellation: () -> Unit) : Writer() {
        private val text = StringBuilder()
        private var nodes = 0
        private var characters = 0L

        fun countNodes(node: JsonNode) {
            checkCancellation()
            nodes++
            if (node.isTextual) characters += node.textValue().length
            if (nodes > MAX_OUTPUT_NODES || characters > MAX_OUTPUT_CHARACTERS) tooLarge()
            if (node.isObject) {
                for ((name, child) in node.properties()) {
                    characters += name.length
                    countNodes(child)
                }
            } else if (node.isArray) {
                node.forEach { countNodes(it) }
            }
        }

        fun checkSize(length: Int) {
            checkCancellation()
            if (length > MAX_OUTPUT_CHARACTERS) tooLarge()
        }

        private fun tooLarge(): Nothing = throw JsonSchemaGenerationException(
            LocalizationBundle.message("dialog.generate.json.schema.too.large"), "#"
        )

        override fun write(buffer: CharArray, offset: Int, length: Int) {
            checkSize(text.length + length)
            text.appendRange(buffer, offset, offset + length)
        }

        override fun write(value: String, offset: Int, length: Int) {
            checkSize(text.length + length)
            text.appendRange(value, offset, offset + length)
        }

        override fun flush() = Unit
        override fun close() = Unit
        override fun toString(): String = text.toString()
    }

    companion object {
        private const val INDENT_UNIT = "  "
        private const val MAX_PREPARED_SCHEMA_CACHE_SIZE = 16
        private const val MAX_PREVIEW_RETRIES = 64
        private const val MAX_OUTPUT_NODES = 100_000
        private const val MAX_OUTPUT_CHARACTERS = 10_000_000
        private val COMMENT_PREFIX = Regex("(?dm)^[ \\t]*// ")
    }
}
