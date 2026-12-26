package com.livteam.jsoninja.services.schema

import com.fasterxml.jackson.core.JsonPointer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonHttpConnection
import com.livteam.jsoninja.utils.utf8SizeBytes
import com.networknt.schema.SpecificationVersion
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import java.util.IdentityHashMap

@Service(Service.Level.PROJECT)
class JsonSchemaNormalizer(private val project: Project) {
    private val validationService by lazy { project.service<JsonSchemaValidationService>() }

    data class NormalizedJsonSchema(
        val resolvedSchemaNode: JsonNode,
        val rootConstraint: JsonSchemaConstraint
    )

    internal data class NormalizedSchemaWithMetadata(
        val normalized: NormalizedJsonSchema,
        val referencedFileTimestamps: Map<Path, Long>,
        val hasRemoteReferences: Boolean = false
    )

    private class SchemaDocumentContext(
        val rootNode: JsonNode,
        val baseDirectory: Path?,
        val baseUri: String?,
        val contextsByNode: MutableMap<JsonNode, SchemaDocumentContext>,
        val isRemoteDocument: Boolean,
        val dialect: SpecificationVersion
    ) {
        val anchorNodes = mutableMapOf<String, JsonNode>()
    }

    fun normalize(schemaNode: JsonNode): NormalizedJsonSchema = normalize(schemaNode, null)

    fun normalize(schemaNode: JsonNode, retrievalUri: String?): NormalizedJsonSchema =
        normalizeWithMetadata(schemaNode, retrievalUri).normalized

    // A limit failure must escape SchemaStore fallback, unlike a missing or malformed candidate.
    private class ExternalDocumentLimitExceeded : RuntimeException()

    private class Resolution(val checkCancellation: () -> Unit) {
        val files = mutableMapOf<Path, SchemaDocumentContext>()
        val resources = mutableMapOf<String, SchemaDocumentContext>()
        val activeDepths = IdentityHashMap<JsonNode, Int>()
        val resolvedNodes = IdentityHashMap<JsonNode, JsonNode>()
        val dynamicTargets = IdentityHashMap<JsonNode, MutableSet<JsonNode>>()
        // BooleanNode is a singleton: node identity alone cannot distinguish a schema from instance data.
        val booleanSchemaSlots = IdentityHashMap<JsonNode, MutableSet<String>>()
        var hasRemoteReferences = false
        var requiresInlining = false
        var recursiveReference: String? = null
        var reboundAnchor: String? = null
        private var externalDocuments = 0
        private var remainingBytes = MAX_EXTERNAL_BYTES

        fun beginDocument(): Int {
            checkCancellation()
            if (++externalDocuments > MAX_EXTERNAL_DOCUMENTS || remainingBytes == 0) throw ExternalDocumentLimitExceeded()
            return minOf(remainingBytes, MAX_DOCUMENT_BYTES)
        }

        fun accountDocument(bytes: Long) {
            if (bytes > remainingBytes || bytes > MAX_DOCUMENT_BYTES) throw ExternalDocumentLimitExceeded()
            remainingBytes -= bytes.toInt()
        }
    }

    internal fun normalizeWithMetadata(
        schemaNode: JsonNode,
        retrievalUri: String?,
        checkCancellation: () -> Unit = { ProgressManager.checkCanceled() }
    ): NormalizedSchemaWithMetadata {
        checkCancellation()
        val resolution = Resolution(checkCancellation)
        val root = createDocumentContext(schemaNode.deepCopy(), project.basePath?.let { Paths.get(it) }, retrievalUri, resolution)
        val generationSchema = resolveReferences(root.rootNode, root, resolution, instanceDepth = 0)
        // Keep reference scope, annotations and dynamic dispatch intact for final validation.
        // Only external resources and URI fragments requiring exact decoding need inlining:
        // the validator must neither fetch a second copy nor interpret an encoded key differently.
        val validationSchema = if (resolution.requiresInlining) {
            (resolution.recursiveReference ?: resolution.reboundAnchor)?.let { unsupportedReference(it) }
            generationSchema
        } else root.rootNode
        checkExpansionSize(generationSchema, checkCancellation)
        val normalized = NormalizedJsonSchema(validationSchema, createConstraint(generationSchema, "#"))
        val timestamps = resolution.files.keys.associateWith { path ->
            checkCancellation()
            try {
                Files.getLastModifiedTime(path).toMillis()
            } catch (_: IOException) {
                -1L
            }
        }
        return NormalizedSchemaWithMetadata(normalized, timestamps, resolution.hasRemoteReferences)
    }

    private fun createDocumentContext(
        rootNode: JsonNode,
        baseDirectory: Path?,
        retrievalUri: String?,
        resolution: Resolution,
        inheritedDialect: SpecificationVersion = SpecificationVersion.DRAFT_2020_12
    ): SchemaDocumentContext {
        val contextsByNode = IdentityHashMap<JsonNode, SchemaDocumentContext>()
        // A remote document cannot acquire filesystem access by declaring a local $id.
        val isRemoteDocument = retrievalUri != null && isHttpUrl(retrievalUri)
        fun register(node: JsonNode, parentContext: SchemaDocumentContext?): SchemaDocumentContext {
            resolution.checkCancellation()
            val dialect = JsonSchemaTraversal.dialect(node, parentContext?.dialect ?: inheritedDialect)
            val idKeyword = if (dialect == SpecificationVersion.DRAFT_4) "id" else "\$id"
            val ignoresSiblings = parentContext != null && dialect.order <= SpecificationVersion.DRAFT_7.order && node.has("\$ref")
            val declaredId = if (ignoresSiblings) null else node.get(idKeyword)?.textValue()
            val parentBaseUri = parentContext?.baseUri ?: retrievalUri
            val effectiveUri = if (declaredId != null) {
                resolveSchemaUri(declaredId, parentBaseUri, baseDirectory)
            } else parentBaseUri
            val context = if (parentContext == null || declaredId != null) {
                SchemaDocumentContext(node, baseDirectory, effectiveUri, contextsByNode, isRemoteDocument, dialect)
            } else parentContext
            contextsByNode[node] = context
            if (dialect.order >= SpecificationVersion.DRAFT_2019_09.order) {
                node.get("\$anchor")?.textValue()?.let { context.anchorNodes[it] = node }
            }
            if (dialect == SpecificationVersion.DRAFT_2020_12) {
                node.get("\$dynamicAnchor")?.textValue()?.let { context.anchorNodes[it] = node }
            }
            if (effectiveUri != null && (parentContext == null || declaredId != null)) {
                resolution.resources[effectiveUri] = context
            }
            JsonSchemaTraversal.forEachChild(node, dialect) { child, path ->
                if (child.isBoolean) {
                    val container = if (path.size == 1) node else node.path(path.first())
                    resolution.booleanSchemaSlots.getOrPut(container) { mutableSetOf() }.add(path.last())
                }
                register(child, context)
            }
            return context
        }
        return register(rootNode, null).also { context ->
            if (retrievalUri != null) resolution.resources[retrievalUri] = context
        }
    }

    private fun resolveSchemaUri(reference: String, baseUri: String?, baseDirectory: Path?): String {
        return try {
            val uri = URI(reference)
            when {
                uri.isAbsolute -> uri.normalize().toString()
                baseUri != null -> URI(baseUri).resolve(uri).normalize().toString()
                baseDirectory != null -> baseDirectory.toUri().resolve(uri).normalize().toString()
                else -> throw JsonSchemaGenerationException(LocalizationBundle.message("validation.error.schema.reference.unresolved", reference), reference)
            }
        } catch (exception: JsonSchemaGenerationException) {
            throw exception
        } catch (exception: Exception) {
            throw JsonSchemaGenerationException(LocalizationBundle.message("validation.error.schema.reference.unresolved", reference), reference, exception)
        }
    }

    private fun resolveReferences(
        schemaNode: JsonNode,
        currentContext: SchemaDocumentContext,
        resolution: Resolution,
        instanceDepth: Int
    ): JsonNode {
        resolution.checkCancellation()
        if (schemaNode !is ObjectNode) return schemaNode
        resolution.resolvedNodes[schemaNode]?.let { return it }
        if (resolution.activeDepths.size >= MAX_RESOLUTION_DEPTH) expansionLimitExceeded()
        resolution.activeDepths[schemaNode] = instanceDepth
        try {
            val context = currentContext.contextsByNode[schemaNode] ?: currentContext
            val dialect = context.dialect
            val legacy = dialect.order <= SpecificationVersion.DRAFT_7.order
            val references = mutableListOf<JsonNode>()
            // A cached subtree can be reached under different dynamic scopes. Propagate its
            // named targets on each path and reject inlining only if an outer resource rebinds one.
            fun recordDynamicTarget(target: JsonNode) {
                val name = target.path("\$dynamicAnchor").asText()
                val binding = context.anchorNodes[name]
                if (binding != null && binding !== target && binding.get("\$dynamicAnchor")?.textValue() == name) {
                    resolution.reboundAnchor = "#$name"
                }
                resolution.dynamicTargets.getOrPut(schemaNode) {
                    Collections.newSetFromMap(IdentityHashMap<JsonNode, Boolean>())
                }.add(target)
            }
            fun resolveChild(child: JsonNode, document: SchemaDocumentContext, depth: Int): JsonNode {
                val resolved = resolveReferences(child, document, resolution, depth)
                resolution.dynamicTargets[child]?.forEach(::recordDynamicTarget)
                return resolved
            }
            fun applyReference(keyword: String) {
                val reference = schemaNode.get(keyword) ?: return
                if (!reference.isTextual) unsupportedReference(keyword)
                val value = reference.asText()
                val (target, document) = resolveSingleReference(value, context, resolution)
                if (keyword == "\$dynamicRef" && document.dialect == SpecificationVersion.DRAFT_2020_12 &&
                    target.get("\$dynamicAnchor")?.textValue() == decodeFragment(value.substringAfter('#', ""))) {
                    recordDynamicTarget(target)
                }
                val activeDepth = resolution.activeDepths[target]
                if (activeDepth != null) {
                    // Only recursion that descends into a child instance can terminate safely.
                    // Close this branch for candidate generation, never for validation.
                    if (activeDepth >= instanceDepth) unsupportedReference(value)
                    resolution.recursiveReference = value
                    references.add(BooleanNode.FALSE)
                } else {
                    val resolved = resolveChild(target, document, instanceDepth)
                    // A fragment does not carry the resource root's $schema into its new position.
                    // Cache the annotated target too, so repeated references still share the node.
                    val inlined = if (document.dialect != dialect) preserveDialect(document.dialect, resolved) else resolved
                    if (inlined !== resolved) resolution.resolvedNodes[target] = inlined
                    references.add(inlined)
                }
            }
            applyReference("\$ref")
            if (dialect == SpecificationVersion.DRAFT_2020_12) applyReference("\$dynamicRef")
            if (dialect == SpecificationVersion.DRAFT_2019_09 && schemaNode.has("\$recursiveRef")) {
                unsupportedReference("\$recursiveRef")
            }
            val resolved = if (legacy && references.isNotEmpty()) {
                // Drafts 4-7 treat a reference object as the reference alone, ignoring siblings.
                if (schemaNode.has("\$schema")) preserveDialect(dialect, references.single()) else references.single()
            } else {
                val siblings = JsonSchemaTraversal.mapChildren(schemaNode, dialect) { child, path ->
                    val childDepth = if (path.first() in CHILD_INSTANCE_KEYWORDS) instanceDepth + 1 else instanceDepth
                    resolveChild(child, context, childDepth)
                } as ObjectNode
                if (siblings.has("\$id") && context.baseUri != null) siblings.put("\$id", context.baseUri)
                siblings.remove("\$ref")
                if (dialect == SpecificationVersion.DRAFT_2020_12) siblings.remove("\$dynamicRef")
                when {
                    references.isEmpty() -> siblings
                    siblings.isEmpty && references.size == 1 -> references.single()
                    else -> {
                        // Keep unevaluated* adjacent to all applicators, not in a separate allOf branch.
                        val allOf = JsonNodeFactory.instance.arrayNode()
                        siblings.get("allOf")?.let { existing ->
                            if (!existing.isArray) throw JsonSchemaGenerationException(LocalizationBundle.message("validation.error.schema.invalid"))
                            existing.forEach { allOf.add(it) }
                        }
                        references.forEach { allOf.add(it) }
                        siblings.set<ObjectNode>("allOf", allOf)
                    }
                }
            }
            resolution.resolvedNodes[schemaNode] = resolved
            return resolved
        } finally {
            resolution.activeDepths.remove(schemaNode)
        }
    }

    private fun preserveDialect(dialect: SpecificationVersion, target: JsonNode): JsonNode {
        if (target !is ObjectNode || target.has("\$schema")) return target
        return JsonNodeFactory.instance.objectNode().setAll<ObjectNode>(target).put("\$schema", dialect.dialectId)
    }

    private fun resolveSingleReference(
        referenceValue: String,
        currentDocumentContext: SchemaDocumentContext,
        resolution: Resolution
    ): Pair<JsonNode, SchemaDocumentContext> {
        val target = referenceValue.substringBefore('#')
        try {
            val rawFragment = referenceValue.substringAfter('#', "")
            val fragment = "#" + decodeFragment(rawFragment)
            if (target.isNotEmpty() || '%' in rawFragment) resolution.requiresInlining = true
            val targetUri = if (target.isEmpty()) null else {
                resolveSchemaUri(target, currentDocumentContext.baseUri, currentDocumentContext.baseDirectory)
            }
            val context = when {
                targetUri == null -> currentDocumentContext
                currentDocumentContext.isRemoteDocument && URI(targetUri).scheme.equals("file", ignoreCase = true) ->
                    unsupportedReference(referenceValue)
                targetUri in resolution.resources -> resolution.resources.getValue(targetUri)
                isHttpUrl(targetUri) -> loadReferencedRemoteDocumentContext(targetUri, resolution, currentDocumentContext.dialect)
                URI(targetUri).scheme == "file" -> loadReferencedDocumentContext(Paths.get(URI(targetUri)), resolution, currentDocumentContext.dialect)
                else -> unsupportedReference(referenceValue)
            }
            val (node, document) = resolveFragmentReferenceWithFallback(context, fragment, resolution)
            val isSchema = if (node.isBoolean && fragment.startsWith("#/")) {
                val pointer = JsonPointer.compile(fragment.substring(1))
                val container = document.rootNode.at(pointer.head())
                resolution.booleanSchemaSlots[container]?.contains(pointer.last().matchingProperty) == true
            } else document.contextsByNode.containsKey(node)
            if (!isSchema) {
                throw JsonSchemaGenerationException(LocalizationBundle.message("validation.error.schema.reference.target", referenceValue), referenceValue)
            }
            if (document !== context) resolution.requiresInlining = true
            return node to (document.contextsByNode[node] ?: document)
        } catch (_: ExternalDocumentLimitExceeded) {
            expansionLimitExceeded()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ProcessCanceledException) {
            throw exception
        } catch (exception: JsonSchemaGenerationException) {
            throw exception
        } catch (exception: Exception) {
            throw JsonSchemaGenerationException(LocalizationBundle.message("validation.error.schema.reference.unresolved", referenceValue), referenceValue, exception)
        }
    }

    private fun resolveFragmentReferenceWithFallback(
        context: SchemaDocumentContext,
        fragment: String,
        resolution: Resolution
    ): Pair<JsonNode, SchemaDocumentContext> {
        if (fragment == "#") return context.rootNode to context
        val name = fragment.substring(1)
        if (!name.startsWith('/')) {
            context.anchorNodes[name]?.let { return it to context }
        } else if (!INVALID_POINTER_ESCAPE.containsMatchIn(name)) {
            val pointer = JsonPointer.compile(name)
            val target = context.rootNode.at(pointer)
            if (!target.isMissingNode) return target to context
            if (context.baseUri != null) {
                firstSchemaStoreMatch(context.baseUri) { uri ->
                    val document = loadReferencedRemoteDocumentContext(uri, resolution, context.dialect)
                    val fallback = document.rootNode.at(pointer)
                    if (fallback.isMissingNode) null else fallback to document
                }?.let { return it }
            }
        }
        throw JsonSchemaGenerationException(LocalizationBundle.message("validation.error.schema.reference.unresolved", fragment), fragment)
    }

    internal fun <T : Any> firstSchemaStoreMatch(referenceUri: String, lookup: (String) -> T?): T? {
        for (uri in buildRemoteReferenceFallbackUris(referenceUri)) {
            try {
                lookup(uri)?.let { return it }
            } catch (_: IOException) {
                continue
            } catch (_: JsonSchemaGenerationException) {
                continue
            }
        }
        return null
    }

    private fun buildRemoteReferenceFallbackUris(referenceUri: String): List<String> {
        val referenceUriValue = runCatching { URI(referenceUri) }.getOrNull() ?: return emptyList()
        val scheme = referenceUriValue.scheme ?: return emptyList()
        val host = referenceUriValue.host?.lowercase() ?: return emptyList()
        val path = referenceUriValue.path ?: return emptyList()
        if (host != "schemastore.org" && !host.endsWith(".schemastore.org")) {
            return emptyList()
        }

        val candidatePaths = mutableListOf(path)
        if (!path.endsWith(".json")) {
            candidatePaths.add("$path.json")
        }

        val candidateHosts = mutableListOf(host)
        if (host == "json.schemastore.org") {
            candidateHosts.add("www.schemastore.org")
        } else if (host == "www.schemastore.org") {
            candidateHosts.add("json.schemastore.org")
        }

        return buildList {
            candidateHosts.forEach { candidateHost ->
                candidatePaths.forEach { candidatePath ->
                    val candidateUri = URI(
                        scheme,
                        referenceUriValue.userInfo,
                        candidateHost,
                        referenceUriValue.port,
                        candidatePath,
                        referenceUriValue.query,
                        null
                    ).toString()
                    if (candidateUri != referenceUri) {
                        add(candidateUri)
                    }
                }
            }
        }.distinct()
    }

    private fun loadReferencedDocumentContext(
        path: Path,
        resolution: Resolution,
        dialect: SpecificationVersion
    ): SchemaDocumentContext {
        val normalizedPath = path.normalize()
        resolution.files[normalizedPath]?.let { return it }
        val limit = resolution.beginDocument()
        if (!Files.isRegularFile(normalizedPath)) unsupportedReference(path.toString())
        if (Files.size(normalizedPath) > limit) throw ExternalDocumentLimitExceeded()
        // Bound the read as well: the file can grow between the size check and the read.
        val bytes = Files.newInputStream(normalizedPath).use { it.readNBytes(limit + 1) }
        resolution.accountDocument(bytes.size.toLong())
        resolution.checkCancellation()
        val root = validationService.parseStrictSchema(bytes.decodeToString(throwOnInvalidSequence = true))
        val document = createDocumentContext(root, normalizedPath.parent, normalizedPath.toUri().toString(), resolution, dialect)
        resolution.files[normalizedPath] = document
        return document
    }

    private fun loadReferencedRemoteDocumentContext(
        referenceUri: String,
        resolution: Resolution,
        dialect: SpecificationVersion
    ): SchemaDocumentContext {
        resolution.resources[referenceUri]?.let { return it }
        resolution.hasRemoteReferences = true
        resolution.beginDocument()
        val response = JsonHttpConnection.fetchSchema(referenceUri, resolution.checkCancellation)
        resolution.checkCancellation()
        resolution.accountDocument(utf8SizeBytes(response.text))
        val root = validationService.parseStrictSchema(response.text)
        val document = createDocumentContext(root, null, response.finalUrl, resolution, dialect)
        resolution.resources[referenceUri] = document
        return document
    }

    private fun isHttpUrl(target: String): Boolean {
        return target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)
    }

    // URI fragments are not form data: a literal '+' is part of the key. Decode UTF-8
    // exactly once, before splitting the JSON pointer and interpreting ~0 and ~1.
    private fun decodeFragment(fragment: String): String {
        if ('%' !in fragment) return fragment
        val bytes = ByteArray(fragment.length / 3)
        return buildString {
            var index = 0
            while (index < fragment.length) {
                if (fragment[index] != '%') {
                    append(fragment[index++])
                    continue
                }
                var count = 0
                while (index < fragment.length && fragment[index] == '%') {
                    val high = fragment[index + 1].digitToInt(16)
                    val low = fragment[index + 2].digitToInt(16)
                    bytes[count++] = (high * 16 + low).toByte()
                    index += 3
                }
                append(bytes.decodeToString(endIndex = count, throwOnInvalidSequence = true))
            }
        }
    }

    private fun unsupportedReference(reference: String): Nothing = throw JsonSchemaGenerationException(
        LocalizationBundle.message("validation.error.schema.reference.unsupported", reference), reference
    )

    private fun expansionLimitExceeded(): Nothing = throw JsonSchemaGenerationException(
        LocalizationBundle.message("validation.error.schema.reference.limit"), "#"
    )

    // The shared reference graph is cheap to resolve but constraint pointers and downstream
    // copies are per occurrence. Count those paths without first expanding the graph.
    private fun checkExpansionSize(root: JsonNode, checkCancellation: () -> Unit) {
        val sizes = IdentityHashMap<JsonNode, Int>()
        fun size(node: JsonNode): Int {
            if (!node.isContainerNode) return 1
            sizes[node]?.let { return it }
            checkCancellation()
            var count = 1
            for (child in node) {
                count += size(child)
                if (count > MAX_EXPANDED_NODES) expansionLimitExceeded()
            }
            sizes[node] = count
            return count
        }
        size(root)
    }

    private fun JsonNode.nonNegativeInt(): Int? {
        if (!isNumber || !canConvertToInt() || !canConvertToExactIntegral()) return null
        return intValue().takeIf { it >= 0 }
    }

    fun createConstraint(schemaNode: JsonNode, jsonPointer: String): JsonSchemaConstraint {
        if (schemaNode.isBoolean) {
            return BooleanLiteralSchemaConstraint(
                jsonPointer = jsonPointer,
                schemaNode = schemaNode,
                allowsAllValues = schemaNode.booleanValue()
            )
        }

        val possibleTypeNames = extractTypeNames(schemaNode)
        val hasCompositeKeywords = schemaNode.has("allOf") ||
            schemaNode.has("anyOf") ||
            schemaNode.has("oneOf") ||
            schemaNode.has("not") ||
            schemaNode.has("if")

        if (hasCompositeKeywords || possibleTypeNames.size > 1) {
            return CompositeSchemaConstraint(
                jsonPointer = jsonPointer,
                schemaNode = schemaNode,
                allOfConstraints = normalizeKeywordArray(schemaNode, "allOf", jsonPointer),
                anyOfConstraints = normalizeKeywordArray(schemaNode, "anyOf", jsonPointer),
                oneOfConstraints = normalizeKeywordArray(schemaNode, "oneOf", jsonPointer),
                notConstraint = schemaNode.path("not")
                    .takeIf { it.isObject || it.isBoolean }
                    ?.let { createConstraint(it, buildJsonPointer(jsonPointer, "not")) },
                ifConstraint = schemaNode.path("if")
                    .takeIf { it.isObject || it.isBoolean }
                    ?.let { createConstraint(it, buildJsonPointer(jsonPointer, "if")) },
                thenConstraint = schemaNode.path("then")
                    .takeIf { it.isObject || it.isBoolean }
                    ?.let { createConstraint(it, buildJsonPointer(jsonPointer, "then")) },
                elseConstraint = schemaNode.path("else")
                    .takeIf { it.isObject || it.isBoolean }
                    ?.let { createConstraint(it, buildJsonPointer(jsonPointer, "else")) },
                baseConstraint = createSimpleConstraint(schemaNode, jsonPointer, possibleTypeNames.firstOrNull()),
                possibleTypeNames = possibleTypeNames
            )
        }

        return createSimpleConstraint(schemaNode, jsonPointer, possibleTypeNames.firstOrNull())
    }

    private fun normalizeKeywordArray(
        schemaNode: JsonNode,
        keyword: String,
        jsonPointer: String
    ): List<JsonSchemaConstraint> {
        val keywordArrayNode = schemaNode.path(keyword)
        if (!keywordArrayNode.isArray) return emptyList()
        return keywordArrayNode.mapIndexed { index, elementNode ->
            createConstraint(elementNode, buildJsonPointer(jsonPointer, keyword, index.toString()))
        }
    }

    private fun createSimpleConstraint(
        schemaNode: JsonNode,
        jsonPointer: String,
        explicitTypeName: String?
    ): JsonSchemaConstraint {
        val typeName = explicitTypeName ?: inferTypeName(schemaNode)

        return when (typeName) {
            "object" -> createObjectConstraint(schemaNode, jsonPointer)
            "array" -> createArrayConstraint(schemaNode, jsonPointer)
            "string" -> createStringConstraint(schemaNode, jsonPointer)
            "number" -> createNumberConstraint(schemaNode, jsonPointer)
            "integer" -> createIntegerConstraint(schemaNode, jsonPointer)
            "boolean" -> BooleanSchemaConstraint(jsonPointer, schemaNode)
            "null" -> NullSchemaConstraint(jsonPointer, schemaNode)
            else -> AnySchemaConstraint(jsonPointer, schemaNode)
        }
    }

    private fun createObjectConstraint(schemaNode: JsonNode, jsonPointer: String): ObjectSchemaConstraint {
        val propertyConstraints = mutableMapOf<String, JsonSchemaConstraint>()
        schemaNode.path("properties")
            .takeIf { it.isObject }
            ?.properties()
            ?.forEach { field ->
                propertyConstraints[field.key] = createConstraint(
                    field.value,
                    buildJsonPointer(jsonPointer, "properties", field.key)
                )
            }

        val patternPropertyConstraints = mutableMapOf<String, JsonSchemaConstraint>()
        schemaNode.path("patternProperties")
            .takeIf { it.isObject }
            ?.properties()
            ?.forEach { field ->
                patternPropertyConstraints[field.key] = createConstraint(
                    field.value,
                    buildJsonPointer(jsonPointer, "patternProperties", field.key)
                )
            }

        val requiredProperties = schemaNode.path("required")
            .takeIf { it.isArray }
            ?.mapNotNull { requiredPropertyNode -> requiredPropertyNode.takeIf { it.isTextual }?.asText() }
            ?.toSet()
            ?: emptySet()

        val additionalPropertiesNode = schemaNode.path("additionalProperties")
        val additionalPropertiesConstraint =
            if (additionalPropertiesNode.isObject || additionalPropertiesNode.isBoolean) {
                createConstraint(additionalPropertiesNode, buildJsonPointer(jsonPointer, "additionalProperties"))
            } else {
                null
            }

        val unevaluatedPropertiesNode = schemaNode.path("unevaluatedProperties")
        val unevaluatedPropertiesConstraint =
            if (unevaluatedPropertiesNode.isObject || unevaluatedPropertiesNode.isBoolean) {
                createConstraint(unevaluatedPropertiesNode, buildJsonPointer(jsonPointer, "unevaluatedProperties"))
            } else {
                null
            }

        val dependentRequiredProperties = mutableMapOf<String, Set<String>>()
        schemaNode.path("dependentRequired")
            .takeIf { it.isObject }
            ?.properties()
            ?.forEach { field ->
                val dependentPropertyNames = field.value
                    .takeIf { it.isArray }
                    ?.mapNotNull { dependentPropertyNode -> dependentPropertyNode.takeIf { it.isTextual }?.asText() }
                    ?.toSet()
                    ?: emptySet()
                dependentRequiredProperties[field.key] = dependentPropertyNames
            }

        val dependentSchemaConstraints = mutableMapOf<String, JsonSchemaConstraint>()
        schemaNode.path("dependentSchemas")
            .takeIf { it.isObject }
            ?.properties()
            ?.forEach { field ->
                dependentSchemaConstraints[field.key] = createConstraint(
                    field.value,
                    buildJsonPointer(jsonPointer, "dependentSchemas", field.key)
                )
            }

        return ObjectSchemaConstraint(
            jsonPointer = jsonPointer,
            schemaNode = schemaNode,
            propertyConstraints = propertyConstraints,
            requiredProperties = requiredProperties,
            patternPropertyConstraints = patternPropertyConstraints,
            additionalPropertiesConstraint = additionalPropertiesConstraint,
            allowsAdditionalProperties = !additionalPropertiesNode.isBoolean || additionalPropertiesNode.booleanValue(),
            unevaluatedPropertiesConstraint = unevaluatedPropertiesConstraint,
            allowsUnevaluatedProperties = !unevaluatedPropertiesNode.isBoolean || unevaluatedPropertiesNode.booleanValue(),
            dependentRequiredProperties = dependentRequiredProperties,
            dependentSchemaConstraints = dependentSchemaConstraints,
            minimumProperties = schemaNode.path("minProperties").nonNegativeInt(),
            maximumProperties = schemaNode.path("maxProperties").nonNegativeInt()
        )
    }

    private fun createArrayConstraint(schemaNode: JsonNode, jsonPointer: String): ArraySchemaConstraint {
        val tuple = schemaNode.path("items").isArray
        val prefixKeyword = if (tuple) "items" else "prefixItems"
        val prefixItemConstraints = normalizeKeywordArray(schemaNode, prefixKeyword, jsonPointer)
        val itemKeyword = if (tuple) "additionalItems" else "items"
        val itemSchemaNode = schemaNode.path(itemKeyword)
        val itemConstraint = if (itemSchemaNode.isObject || itemSchemaNode.isBoolean) {
            createConstraint(itemSchemaNode, buildJsonPointer(jsonPointer, itemKeyword))
        } else {
            null
        }

        val containsSchemaNode = schemaNode.path("contains")
        val containsConstraint = if (containsSchemaNode.isObject || containsSchemaNode.isBoolean) {
            createConstraint(containsSchemaNode, buildJsonPointer(jsonPointer, "contains"))
        } else {
            null
        }

        val unevaluatedItemsNode = schemaNode.path("unevaluatedItems")
        val unevaluatedItemsConstraint = if (unevaluatedItemsNode.isObject || unevaluatedItemsNode.isBoolean) {
            createConstraint(unevaluatedItemsNode, buildJsonPointer(jsonPointer, "unevaluatedItems"))
        } else {
            null
        }

        return ArraySchemaConstraint(
            jsonPointer = jsonPointer,
            schemaNode = schemaNode,
            prefixItemConstraints = prefixItemConstraints,
            itemConstraint = itemConstraint,
            containsConstraint = containsConstraint,
            minimumItems = schemaNode.path("minItems").nonNegativeInt(),
            maximumItems = schemaNode.path("maxItems").nonNegativeInt(),
            uniqueItems = schemaNode.path("uniqueItems").takeIf { it.isBoolean }?.booleanValue() ?: false,
            minimumContains = schemaNode.path("minContains").nonNegativeInt(),
            maximumContains = schemaNode.path("maxContains").nonNegativeInt(),
            unevaluatedItemsConstraint = unevaluatedItemsConstraint,
            allowsUnevaluatedItems = !unevaluatedItemsNode.isBoolean || unevaluatedItemsNode.booleanValue()
        )
    }

    private fun createStringConstraint(schemaNode: JsonNode, jsonPointer: String): StringSchemaConstraint {
        return StringSchemaConstraint(
            jsonPointer = jsonPointer,
            schemaNode = schemaNode,
            minimumLength = schemaNode.path("minLength").nonNegativeInt(),
            maximumLength = schemaNode.path("maxLength").nonNegativeInt(),
            patternExpression = schemaNode.path("pattern").takeIf { it.isTextual }?.asText(),
            formatName = schemaNode.path("format").takeIf { it.isTextual }?.asText()
        )
    }

    private fun createNumberConstraint(schemaNode: JsonNode, jsonPointer: String): NumberSchemaConstraint {
        return NumberSchemaConstraint(
            jsonPointer = jsonPointer,
            schemaNode = schemaNode,
            minimumValue = schemaNode.path("minimum").takeIf { it.isNumber }?.decimalValue(),
            maximumValue = schemaNode.path("maximum").takeIf { it.isNumber }?.decimalValue(),
            exclusiveMinimumValue = schemaNode.path("exclusiveMinimum").takeIf { it.isNumber }?.decimalValue(),
            exclusiveMaximumValue = schemaNode.path("exclusiveMaximum").takeIf { it.isNumber }?.decimalValue(),
            multipleOfValue = schemaNode.path("multipleOf").takeIf { it.isNumber }?.decimalValue()
        )
    }

    private fun createIntegerConstraint(schemaNode: JsonNode, jsonPointer: String): IntegerSchemaConstraint {
        return IntegerSchemaConstraint(
            jsonPointer = jsonPointer,
            schemaNode = schemaNode,
            minimumValue = schemaNode.path("minimum").takeIf { it.isNumber }?.decimalValue(),
            maximumValue = schemaNode.path("maximum").takeIf { it.isNumber }?.decimalValue(),
            exclusiveMinimumValue = schemaNode.path("exclusiveMinimum").takeIf { it.isNumber }?.decimalValue(),
            exclusiveMaximumValue = schemaNode.path("exclusiveMaximum").takeIf { it.isNumber }?.decimalValue(),
            multipleOfValue = schemaNode.path("multipleOf").takeIf { it.isNumber }?.decimalValue()
        )
    }

    private fun extractTypeNames(schemaNode: JsonNode): List<String> {
        val typeNode = schemaNode.path("type")
        if (typeNode.isTextual) {
            return listOf(typeNode.asText())
        }
        if (typeNode.isArray) {
            return typeNode
                .mapNotNull { typeElementNode -> typeElementNode.takeIf { it.isTextual }?.asText() }
        }
        return emptyList()
    }

    private fun inferTypeName(schemaNode: JsonNode): String? {
        if (schemaNode.has("properties") || schemaNode.has("required") || schemaNode.has("dependentRequired")) {
            return "object"
        }
        if (schemaNode.has("items") || schemaNode.has("prefixItems") || schemaNode.has("contains")) {
            return "array"
        }
        if (schemaNode.has("minLength") || schemaNode.has("maxLength") || schemaNode.has("pattern")) {
            return "string"
        }
        if (schemaNode.has("minimum") || schemaNode.has("maximum") || schemaNode.has("multipleOf")) {
            return if (schemaNode.path("type").asText() == "integer") "integer" else "number"
        }

        val constNode = schemaNode.path("const")
        if (!constNode.isMissingNode) {
            return when {
                constNode.isTextual -> "string"
                constNode.isIntegralNumber -> "integer"
                constNode.isNumber -> "number"
                constNode.isBoolean -> "boolean"
                constNode.isArray -> "array"
                constNode.isObject -> "object"
                constNode.isNull -> "null"
                else -> null
            }
        }

        return null
    }

    private fun buildJsonPointer(parentPointer: String, vararg nextTokens: String): String {
        return nextTokens.fold(parentPointer) { pointer, token ->
            val escapedToken = token.replace("~", "~0").replace("/", "~1")
            "$pointer/$escapedToken"
        }
    }

    companion object {
        private const val MAX_EXTERNAL_DOCUMENTS = 64
        private const val MAX_EXTERNAL_BYTES = 32 * 1024 * 1024
        private const val MAX_DOCUMENT_BYTES = 10 * 1024 * 1024
        private const val MAX_RESOLUTION_DEPTH = 128
        private const val MAX_EXPANDED_NODES = 100_000
        private val INVALID_POINTER_ESCAPE = Regex("~(?![01])")
        private val CHILD_INSTANCE_KEYWORDS = setOf(
            "properties", "patternProperties", "additionalProperties", "unevaluatedProperties",
            "items", "prefixItems", "additionalItems", "unevaluatedItems", "contains"
        )
    }
}
