package com.livteam.jsoninja.services

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.util.JsonGeneratorDelegate
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.InvalidJsonException
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.PathNotFoundException
import com.jayway.jsonpath.spi.json.JacksonJsonProvider
import com.jayway.jsonpath.spi.mapper.JacksonMappingProvider
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import io.burt.jmespath.Expression
import io.burt.jmespath.jackson.JacksonRuntime
import java.io.ByteArrayOutputStream
import java.lang.ref.SoftReference
import net.thisptr.jackson.jq.BuiltinFunctionLoader
import net.thisptr.jackson.jq.JsonQuery
import net.thisptr.jackson.jq.Scope
import net.thisptr.jackson.jq.Versions
import kotlinx.coroutines.CancellationException

internal sealed interface QueryOutcome {
    data class Success(val resultJson: String) : QueryOutcome
    data object InvalidSyntax : QueryOutcome
    data object InvalidJson : QueryOutcome
    data object NoMatches : QueryOutcome
    data object EvaluationFailed : QueryOutcome
    data object OutputLimitExceeded : QueryOutcome
}

/**
 * 다양한 쿼리 언어(Jayway JsonPath, JMESPath, jq)를 사용하여 JSON 데이터를 쿼리하는 서비스입니다.
 */
@Service(Service.Level.PROJECT)
class JsonQueryService(private val project: Project) : Disposable {
    private val LOG = logger<JsonQueryService>()
    private val objectMapperService by lazy { service<JsonObjectMapperService>() }
    private val standardObjectMapper: ObjectMapper
        get() = objectMapperService.standardObjectMapper
    private val objectMapper: ObjectMapper
        get() = objectMapperService.objectMapper

    // Jayway JsonPath 설정: 표준 JSON fast-path (Json5InputNormalizer 생략) + JSON5 fallback
    private val standardJsonPathConfiguration by lazy {
        Configuration.builder()
            .jsonProvider(JacksonJsonProvider(standardObjectMapper))
            .mappingProvider(JacksonMappingProvider(standardObjectMapper))
            .build()
    }

    private val jsonPathConfiguration by lazy {
        Configuration.builder()
            .jsonProvider(JacksonJsonProvider(objectMapper))
            .mappingProvider(JacksonMappingProvider(objectMapper))
            .build()
    }

    // JMESPath 런타임
    private val jmesPathRuntime by lazy { JacksonRuntime() }

    // Jackson-jq Scope (built-in functions loaded once)
    private val jqScope: Scope by lazy {
        Scope.newEmptyScope().also {
            BuiltinFunctionLoader.getInstance().loadFunctions(Versions.JQ_1_6, it)
        }
    }

    // Compiled expression LRU caches (thread-safe, bounded, cleared on dispose)
    private val jsonPathExpressionCache = BoundedLruCache<String, JsonPath>(MAX_EXPRESSION_CACHE_SIZE)
    private val jmesPathExpressionCache = BoundedLruCache<String, Expression<JsonNode>>(MAX_EXPRESSION_CACHE_SIZE)
    private val jqExpressionCache = BoundedLruCache<String, JsonQuery>(MAX_EXPRESSION_CACHE_SIZE)

    // Parsed document LRU cache (thread-safe, bounded, soft-referenced values, cleared on dispose)
    private val documentCacheLock = Any()
    private val documentCache = ArrayDeque<CachedDocumentEntry>(MAX_DOCUMENT_CACHE_SIZE)

    private fun configuredType() = JsonQueryType.fromString(JsoninjaSettingsState.getInstance(project).jsonQueryType)

    fun query(jsonString: String, expression: String): String? {
        return (evaluate(jsonString, expression, configuredType()) as? QueryOutcome.Success)?.resultJson
    }

    internal fun evaluate(
        jsonString: String,
        expression: String,
        type: JsonQueryType,
        checkCanceled: () -> Unit = {},
    ): QueryOutcome {
        checkCanceled()
        if (jsonString.isBlank()) return QueryOutcome.InvalidJson
        if (!isValidExpression(expression, type)) return QueryOutcome.InvalidSyntax

        return try {
            checkCanceled()
            val input = TemplatePlaceholderSupport.extractAndReplaceValuePlaceholders(jsonString)
            if (!input.isSuccessful) return QueryOutcome.InvalidJson
            val outcome = evaluateInput(input, expression, type, checkCanceled)
            if (input.mappings.isEmpty() || outcome !is QueryOutcome.Success) return outcome

            // Slices and encodings can erase the sentinel prefix. Restored output must not depend
            // on the tokens' alphabet or length, so verify it with longer, private-use tokens.
            checkCanceled()
            val verification = TemplatePlaceholderSupport.extractAndReplaceValuePlaceholders(jsonString) { part ->
                buildString {
                    append('\uE000')
                    for (char in part) append('\uE001' + char.code)
                }
            }
            val verified = evaluateInput(verification, expression, type, checkCanceled)
            if (verified == outcome) outcome else QueryOutcome.EvaluationFailed
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (_: PathNotFoundException) {
            QueryOutcome.NoMatches
        } catch (_: QueryOutputLimitException) {
            QueryOutcome.OutputLimitExceeded
        } catch (e: Exception) {
            LOG.debug("Query evaluation failed ($type, ${e.javaClass.simpleName})")
            QueryOutcome.EvaluationFailed
        }
    }

    private fun evaluateInput(
        input: ReplacementResult,
        expression: String,
        type: JsonQueryType,
        checkCanceled: () -> Unit,
    ): QueryOutcome {
        val source = input.replacedText
        val result = when (type) {
            JsonQueryType.JAYWAY_JSONPATH -> {
                val context = getOrParseJsonPathContext(source) ?: return QueryOutcome.InvalidJson
                checkCanceled()
                val value = context.read<Any?>(getOrCompileJsonPath(expression))
                standardObjectMapper.writeValueAsString(value)
            }
            JsonQueryType.JMESPATH -> {
                val node = getOrParseJsonNode(source) ?: return QueryOutcome.InvalidJson
                checkCanceled()
                val value = getOrCompileJmesPath(expression).search(node) ?: return QueryOutcome.NoMatches
                standardObjectMapper.writeValueAsString(value)
            }
            JsonQueryType.JACKSON_JQ -> {
                val node = getOrParseJsonNode(source) ?: return QueryOutcome.InvalidJson
                checkCanceled()
                queryJq(node, expression, input.mappings, checkCanceled) ?: return QueryOutcome.NoMatches
            }
        }
        checkCanceled()
        val restored = if (type == JsonQueryType.JACKSON_JQ) result else {
            TemplatePlaceholderSupport.restorePlaceholders(result, input.mappings)
        }
        if (input.mappings.isNotEmpty() && restored.contains(input.sentinelPrefix, ignoreCase = true)) {
            // A string operation changed a placeholder; never display an internal token as user data.
            return QueryOutcome.EvaluationFailed
        }
        return QueryOutcome.Success(restored)
    }

    private fun queryJq(
        inputNode: JsonNode,
        expression: String,
        mappings: List<PlaceholderMapping>,
        checkCanceled: () -> Unit,
    ): String? {
        val compiledQuery = getOrCompileJq(expression)
        val output = JqOutput(checkCanceled)
        var count = 0
        standardObjectMapper.createGenerator(output).use { generator ->
            // Restore before accounting for bytes: jq can emit the same large placeholder many times.
            val writer = if (mappings.isEmpty()) generator else object : JsonGeneratorDelegate(generator) {
                private val placeholders = mappings.associate { it.sentinelToken to it.originalPlaceholder }

                override fun writeString(text: String) {
                    val placeholder = placeholders[text]
                    if (placeholder != null) writeRawValue(placeholder) else super.writeString(text)
                }
            }
            val provider = standardObjectMapper.serializerProviderInstance
            writer.writeStartArray()
            compiledQuery.apply(Scope.newChildScope(jqScope), inputNode) { result ->
                checkCanceled()
                if (++count > MAX_JQ_RESULTS) throw QueryOutputLimitException()
                result.serialize(writer, provider)
            }
            writer.writeEndArray()
        }
        return output.result(count)
    }

    private class QueryOutputLimitException : RuntimeException()

    private class JqOutput(private val checkCanceled: () -> Unit) : ByteArrayOutputStream() {
        private fun checkSize(length: Int) {
            checkCanceled()
            // The framing brackets are removed for a single result.
            if (length > MAX_JQ_BYTES + 2 - count) throw QueryOutputLimitException()
        }

        override fun write(b: Int) {
            checkSize(1)
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            checkSize(len)
            super.write(b, off, len)
        }

        fun result(resultCount: Int): String? {
            if (resultCount == 0) return null
            val inset = if (resultCount == 1) 1 else 0
            val length = count - 2 * inset
            if (length > MAX_JQ_BYTES) throw QueryOutputLimitException()
            return String(buf, inset, length, Charsets.UTF_8)
        }
    }

    fun isValidExpression(expression: String): Boolean = isValidExpression(expression, configuredType())

    private fun isValidExpression(expression: String, type: JsonQueryType): Boolean {
        if (expression.isBlank()) return false
        return try {
            when (type) {
                JsonQueryType.JAYWAY_JSONPATH -> getOrCompileJsonPath(expression)
                JsonQueryType.JMESPATH -> getOrCompileJmesPath(expression)
                JsonQueryType.JACKSON_JQ -> getOrCompileJq(expression)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.debug("Invalid query expression ($type, ${e.javaClass.simpleName})")
            false
        }
    }

    override fun dispose() {
        jsonPathExpressionCache.clear()
        jmesPathExpressionCache.clear()
        jqExpressionCache.clear()
        synchronized(documentCacheLock) {
            documentCache.clear()
        }
    }

    private fun getOrCompileJsonPath(expression: String): JsonPath {
        return jsonPathExpressionCache.getOrPut(expression) { JsonPath.compile(expression) }
    }

    private fun getOrCompileJmesPath(expression: String): Expression<JsonNode> {
        return jmesPathExpressionCache.getOrPut(expression) { jmesPathRuntime.compile(expression) }
    }

    private fun getOrCompileJq(expression: String): JsonQuery {
        return jqExpressionCache.getOrPut(expression) { JsonQuery.compile(expression, Versions.JQ_1_6) }
    }

    private fun getOrParseJsonNode(jsonString: String): JsonNode? {
        if (jsonString.length > MAX_CACHED_DOCUMENT_CHARS) return parseSingleValidJsonNode(jsonString)
        val entry = findOrCreateDocumentEntry(jsonString)
        entry.jsonNodeRef?.get()?.let { return it }

        val parsedNode = parseSingleValidJsonNode(jsonString) ?: return null
        entry.jsonNodeRef = SoftReference(parsedNode)
        return parsedNode
    }

    private fun getOrParseJsonPathContext(jsonString: String): DocumentContext? {
        if (jsonString.length > MAX_CACHED_DOCUMENT_CHARS) return parseJsonPathContextFast(jsonString)
        val entry = findOrCreateDocumentEntry(jsonString)
        entry.jsonPathContextRef?.get()?.let { return it }

        val parsedContext = parseJsonPathContextFast(jsonString) ?: return null
        entry.jsonPathContextRef = SoftReference(parsedContext)
        return parsedContext
    }

    private fun parseSingleValidJsonNode(jsonString: String): JsonNode? {
        return try {
            parseSingleNode(standardObjectMapper, jsonString)
        } catch (_: JsonProcessingException) {
            try {
                parseSingleNode(objectMapper, jsonString)
            } catch (_: JsonProcessingException) {
                null
            }
        }
    }

    private fun parseSingleNode(mapper: ObjectMapper, jsonString: String): JsonNode? {
        return mapper.factory.createParser(jsonString).use { parser ->
            if (parser.nextToken() == null) return null
            val node = mapper.readTree<JsonNode>(parser) ?: return null
            if (parser.nextToken() != null) return null
            node
        }
    }

    private fun parseJsonPathContextFast(jsonString: String): DocumentContext? {
        return try {
            JsonPath.using(standardJsonPathConfiguration).parse(jsonString)
        } catch (_: InvalidJsonException) {
            try {
                JsonPath.using(jsonPathConfiguration).parse(jsonString)
            } catch (_: InvalidJsonException) {
                null
            }
        }
    }

    private fun findOrCreateDocumentEntry(jsonString: String): CachedDocumentEntry {
        val length = jsonString.length
        synchronized(documentCacheLock) {
            // Fast O(1) identity check first for repeated queries against the same String instance.
            for (index in documentCache.indices) {
                val existing = documentCache[index]
                if (existing.sourceJson === jsonString) {
                    promoteEntryLocked(index, existing)
                    return existing
                }
            }

            val contentHash = jsonString.hashCode()
            for (index in documentCache.indices) {
                val existing = documentCache[index]
                if (existing.length == length &&
                    existing.contentHash == contentHash &&
                    existing.sourceJson == jsonString
                ) {
                    promoteEntryLocked(index, existing)
                    return existing
                }
            }

            val newEntry = CachedDocumentEntry(
                sourceJson = jsonString,
                length = length,
                contentHash = contentHash
            )
            if (documentCache.size >= MAX_DOCUMENT_CACHE_SIZE) {
                documentCache.removeLast()
            }
            documentCache.addFirst(newEntry)
            return newEntry
        }
    }

    private fun promoteEntryLocked(index: Int, entry: CachedDocumentEntry) {
        if (index > 0) {
            documentCache.removeAt(index)
            documentCache.addFirst(entry)
        }
    }

    private class CachedDocumentEntry(
        val sourceJson: String,
        val length: Int,
        val contentHash: Int,
        @Volatile var jsonNodeRef: SoftReference<JsonNode>? = null,
        @Volatile var jsonPathContextRef: SoftReference<DocumentContext>? = null,
    )

    private class BoundedLruCache<K, V>(private val maxEntries: Int) {
        private val map = object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
                return size > maxEntries
            }
        }

        fun getOrPut(key: K, compute: () -> V): V {
            synchronized(map) {
                map[key]?.let { return it }
            }
            val computed = compute()
            synchronized(map) {
                map[key]?.let { return it }
                map[key] = computed
                return computed
            }
        }

        fun clear() {
            synchronized(map) {
                map.clear()
            }
        }
    }

    companion object {
        private const val MAX_EXPRESSION_CACHE_SIZE = 64
        private const val MAX_DOCUMENT_CACHE_SIZE = 4
        private const val MAX_CACHED_DOCUMENT_CHARS = 1024 * 1024
        private const val MAX_JQ_RESULTS = 100_000
        private const val MAX_JQ_BYTES = 16 * 1024 * 1024
    }
}
