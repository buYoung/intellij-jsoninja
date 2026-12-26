package com.livteam.jsoninja.ui.component.editor

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.TextNode
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.PlaceholderMapping
import com.livteam.jsoninja.services.TemplatePlaceholderSupport
import com.livteam.jsoninja.utils.JsonPathHelper
import com.livteam.jsoninja.utils.JsonPathSegment
import java.util.Collections
import java.util.Enumeration
import java.util.NoSuchElementException
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class JsonEditorTreePresenter(
    private val project: Project,
    private val view: JsonEditorTreeView
) {
    private val objectMapperService = service<JsonObjectMapperService>()
    private val coroutineScope: CoroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
    private var refreshTreeJob: Job? = null
    private val refreshSequence = AtomicInteger()
    private var isDisposed = false

    fun refreshTreeFromJson(jsonText: String) {
        refreshTreeFromJson(jsonText) { true }
    }

    fun refreshTreeFromJson(jsonText: String, isCurrentDocument: () -> Boolean) {
        if (isDisposed) return
        val sequence = refreshSequence.incrementAndGet()
        refreshTreeJob?.cancel()
        refreshTreeJob = coroutineScope.launch {
            try {
                val buildResult = withContext(Dispatchers.Default) {
                    buildTreeModel(jsonText)
                }

                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (project.isDisposed || isDisposed || sequence != refreshSequence.get() || !isCurrentDocument()) {
                        return@withContext
                    }
                    when (buildResult) {
                        is TreeBuildResult.Success -> view.setTreeModel(buildResult.model) {
                            sequence == refreshSequence.get() && isCurrentDocument()
                        }
                        TreeBuildResult.Empty -> view.setEmptyState()
                        is TreeBuildResult.InvalidJson -> view.setInvalidJsonState(buildResult.line, buildResult.column)
                    }
                }
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            }
        }
    }

    fun cancelRefresh() {
        refreshSequence.incrementAndGet()
        refreshTreeJob?.cancel()
        refreshTreeJob = null
    }

    fun dispose() {
        isDisposed = true
        cancelRefresh()
        coroutineScope.cancel()
    }

    private fun buildTreeModel(jsonText: String): TreeBuildResult {
        if (jsonText.isBlank()) {
            return TreeBuildResult.Empty
        }

        return try {
            val replacement = TemplatePlaceholderSupport.extractAndReplaceValuePlaceholders(jsonText)
            if (!replacement.isSuccessful) return TreeBuildResult.InvalidJson(null, null)
            val jsonNode = objectMapperService.readTreeFast(replacement.replacedText)
            if (jsonNode.isMissingNode) return TreeBuildResult.Empty
            TreeBuildResult.Success(JsonEditorTreeModel(jsonNode, replacement.mappings))
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (exception: JsonProcessingException) {
            val location = exception.location
            TreeBuildResult.InvalidJson(
                line = location?.lineNr?.takeIf { it > 0 },
                column = location?.columnNr?.takeIf { it > 0 },
            )
        } catch (_: Exception) {
            TreeBuildResult.InvalidJson(line = null, column = null)
        }
    }

    private sealed interface TreeBuildResult {
        data class Success(val model: DefaultTreeModel) : TreeBuildResult
        data object Empty : TreeBuildResult
        data class InvalidJson(val line: Int?, val column: Int?) : TreeBuildResult
    }
}

internal class JsonEditorTreeModel(
    private val jsonNode: JsonNode,
    private val mappings: List<PlaceholderMapping>,
) : DefaultTreeModel(createRootTreeNode(jsonNode, mappings.associate { it.sentinelToken to it.originalPlaceholder })) {
    // Search shares only the parsed JSON, never the mutable child cache used by Swing.
    fun searchRoot(): LazyJsonTreeNode =
        createRootTreeNode(jsonNode, mappings.associate { it.sentinelToken to it.originalPlaceholder })

    fun restorePlaceholders(serialized: String): String = TemplatePlaceholderSupport.restorePlaceholders(serialized, mappings)

    companion object {
        private const val TREE_ROOT_LABEL = "ROOT"
        private const val TREE_VALUE_PREFIX = "value"

        private fun createRootTreeNode(
            jsonNode: JsonNode,
            placeholderLookup: Map<String, String>,
        ): LazyJsonTreeNode {
            return when {
                jsonNode.isObject && !jsonNode.isEmpty -> ObjectContainerJsonTreeNode(
                    parentNode = null,
                    indexInParent = 0,
                    depth = 0,
                    keyText = TREE_ROOT_LABEL,
                    rawKeyName = null,
                    pathSegment = null,
                    objectNode = jsonNode,
                    placeholderLookup = placeholderLookup,
                )
                jsonNode.isArray && !jsonNode.isEmpty -> ArrayContainerJsonTreeNode(
                    parentNode = null,
                    indexInParent = 0,
                    depth = 0,
                    keyText = TREE_ROOT_LABEL,
                    rawKeyName = null,
                    pathSegment = null,
                    arrayNode = jsonNode,
                    placeholderLookup = placeholderLookup,
                )
                else -> SingleChildJsonTreeNode(
                    displayText = TREE_ROOT_LABEL,
                    childKeyText = TREE_VALUE_PREFIX,
                    childJsonNode = jsonNode,
                    placeholderLookup = placeholderLookup,
                )
            }
        }
    }
}

internal enum class JsonTreeValueKind {
    OBJECT,
    ARRAY,
    EMPTY_OBJECT,
    EMPTY_ARRAY,
    STRING,
    NUMBER,
    BOOLEAN,
    NULL,
    PLACEHOLDER,
    RANGE,
}

internal sealed interface JsonTreePathSegment {
    data class Property(val name: String) : JsonTreePathSegment
    data class ArrayIndex(val index: Int) : JsonTreePathSegment
    data class PropertyArrayIndex(val name: String, val index: Int) : JsonTreePathSegment
}

internal sealed class LazyJsonTreeNode(
    val parentNode: LazyJsonTreeNode?,
    val indexInParent: Int,
    val depth: Int,
    val keyText: String,
    val rawKeyName: String?,
    val valueText: String?,
    val rawCopyValue: String?,
    val valueKind: JsonTreeValueKind,
    val containerCount: Int,
    val jsonNode: JsonNode?,
    val pathSegment: JsonTreePathSegment?,
    val displayText: String,
) : TreeNode {
    private var childCache: Array<LazyJsonTreeNode?>? = null

    final override fun getChildAt(childIndex: Int): LazyJsonTreeNode {
        if (childIndex !in 0 until childCount) throw IndexOutOfBoundsException(childIndex)
        val cache = childCache ?: arrayOfNulls<LazyJsonTreeNode>(childCount).also { childCache = it }
        return cache[childIndex] ?: createChild(childIndex).also { cache[childIndex] = it }
    }

    internal abstract fun createChild(index: Int): LazyJsonTreeNode

    override fun getParent(): TreeNode? = parentNode

    override fun toString(): String = displayText

    fun isLastSibling(): Boolean {
        val parent = parentNode ?: return true
        return indexInParent == parent.childCount - 1
    }

    fun buildQueryPath(queryType: JsonQueryType): String {
        return JsonPathHelper.formatPathSegments(
            segments = collectJsonPathSegments(),
            queryType = queryType,
            wildcardArrays = false,
        )
    }

    fun buildArrayWildcardQueryPath(queryType: JsonQueryType): String? {
        val segments = collectJsonPathSegments()
        if (!JsonPathHelper.hasArrayIndexSegment(segments)) {
            return null
        }
        return JsonPathHelper.formatPathSegments(
            segments = segments,
            queryType = queryType,
            wildcardArrays = true,
        )
    }

    private fun collectJsonPathSegments(): List<JsonPathSegment> {
        val treeSegments = ArrayList<JsonTreePathSegment>()
        var current: LazyJsonTreeNode? = this
        while (current != null) {
            current.pathSegment?.let(treeSegments::add)
            current = current.parentNode
        }

        if (treeSegments.isEmpty()) return emptyList()

        val result = ArrayList<JsonPathSegment>(treeSegments.size)
        for (i in treeSegments.lastIndex downTo 0) {
            when (val segment = treeSegments[i]) {
                is JsonTreePathSegment.Property -> result.add(JsonPathSegment.Property(segment.name))
                is JsonTreePathSegment.ArrayIndex -> result.add(JsonPathSegment.ArrayIndex(segment.index))
                is JsonTreePathSegment.PropertyArrayIndex -> {
                    result.add(JsonPathSegment.Property(segment.name))
                    result.add(JsonPathSegment.ArrayIndex(segment.index))
                }
            }
        }
        return result
    }

    override fun getIndex(node: TreeNode?): Int {
        val child = node as? LazyJsonTreeNode ?: return -1
        return if (child.parentNode === this) child.indexInParent else -1
    }

    override fun children(): Enumeration<out TreeNode> {
        val count = childCount
        if (count == 0) {
            return Collections.emptyEnumeration()
        }
        return object : Enumeration<TreeNode> {
            private var currentIndex = 0

            override fun hasMoreElements(): Boolean = currentIndex < count

            override fun nextElement(): TreeNode {
                if (currentIndex >= count) {
                    throw NoSuchElementException()
                }
                return getChildAt(currentIndex++)
            }
        }
    }
}

// Keep each expansion within the smallest manual row increment, even for nested or flattened arrays.
internal const val JSON_TREE_PAGE_SIZE = 500

private class JsonTreeChildren(
    private val end: Int,
    private val start: Int = 0,
    private val createItem: (parent: LazyJsonTreeNode, indexInParent: Int, itemIndex: Int) -> LazyJsonTreeNode,
) {
    private val span = run {
        var size = 1
        while ((end - start - 1) / size >= JSON_TREE_PAGE_SIZE) size *= JSON_TREE_PAGE_SIZE
        size
    }
    val count = if (end == start) 0 else (end - start - 1) / span + 1

    fun createChild(parent: LazyJsonTreeNode, index: Int): LazyJsonTreeNode {
        val first = start + index * span
        return if (span == 1) {
            createItem(parent, index, first)
        } else {
            val limit = first + minOf(span, end - first)
            JsonTreeRangeNode(parent, index, "[$first…${limit - 1}]", JsonTreeChildren(limit, first, createItem))
        }
    }
}

private class JsonTreeRangeNode(
    parent: LazyJsonTreeNode,
    index: Int,
    label: String,
    private val items: JsonTreeChildren,
) : LazyJsonTreeNode(
    parentNode = parent,
    indexInParent = index,
    depth = parent.depth + 1,
    keyText = label,
    rawKeyName = null,
    valueText = null,
    rawCopyValue = null,
    valueKind = JsonTreeValueKind.RANGE,
    containerCount = items.count,
    jsonNode = null,
    pathSegment = null,
    displayText = label,
) {
    override fun getChildCount(): Int = items.count
    override fun getAllowsChildren(): Boolean = true
    override fun isLeaf(): Boolean = false
    override fun createChild(index: Int) = items.createChild(this, index)
}

private class LeafJsonTreeNode(
    parentNode: LazyJsonTreeNode?,
    indexInParent: Int,
    depth: Int,
    keyText: String,
    rawKeyName: String?,
    valueText: String,
    rawCopyValue: String,
    valueKind: JsonTreeValueKind,
    jsonNode: JsonNode?,
    pathSegment: JsonTreePathSegment?,
) : LazyJsonTreeNode(
    parentNode = parentNode,
    indexInParent = indexInParent,
    depth = depth,
    keyText = keyText,
    rawKeyName = rawKeyName,
    valueText = valueText,
    rawCopyValue = rawCopyValue,
    valueKind = valueKind,
    containerCount = 0,
    jsonNode = jsonNode,
    pathSegment = pathSegment,
    displayText = "$keyText : $valueText",
) {
    override fun getChildCount(): Int = 0

    override fun getAllowsChildren(): Boolean = false

    override fun isLeaf(): Boolean = true

    override fun createChild(index: Int): Nothing = throw IndexOutOfBoundsException(index)
}

private class SingleChildJsonTreeNode(
    displayText: String,
    private val childKeyText: String,
    private val childJsonNode: JsonNode,
    private val placeholderLookup: Map<String, String>,
) : LazyJsonTreeNode(
    parentNode = null,
    indexInParent = 0,
    depth = 0,
    keyText = displayText,
    rawKeyName = null,
    valueText = null,
    rawCopyValue = null,
    valueKind = JsonTreeValueKind.OBJECT,
    containerCount = 1,
    jsonNode = childJsonNode,
    pathSegment = null,
    displayText = displayText,
) {
    override fun getChildCount(): Int = 1

    override fun getAllowsChildren(): Boolean = true

    override fun isLeaf(): Boolean = false

    override fun createChild(index: Int): LazyJsonTreeNode = createScalarLeafNode(
        parentNode = this,
        indexInParent = index,
        depth = depth + 1,
        keyText = childKeyText,
        rawKeyName = null,
        valueNode = childJsonNode,
        pathSegment = null,
        placeholderLookup = placeholderLookup,
    )
}

private class ArrayContainerJsonTreeNode(
    parentNode: LazyJsonTreeNode?,
    indexInParent: Int,
    depth: Int,
    keyText: String,
    rawKeyName: String?,
    pathSegment: JsonTreePathSegment?,
    private val arrayNode: JsonNode,
    private val placeholderLookup: Map<String, String>,
) : LazyJsonTreeNode(
    parentNode = parentNode,
    indexInParent = indexInParent,
    depth = depth,
    keyText = keyText,
    rawKeyName = rawKeyName,
    valueText = if (arrayNode.isEmpty) "[]" else null,
    rawCopyValue = if (arrayNode.isEmpty) "[]" else null,
    valueKind = if (arrayNode.isEmpty) JsonTreeValueKind.EMPTY_ARRAY else JsonTreeValueKind.ARRAY,
    containerCount = arrayNode.size(),
    jsonNode = arrayNode,
    pathSegment = pathSegment,
    displayText = if (arrayNode.isEmpty) "$keyText : []" else "$keyText [${arrayNode.size()}]",
) {
    private val items = JsonTreeChildren(arrayNode.size()) { parent, index, itemIndex ->
        createJsonTreeNode(
            parentNode = parent,
            indexInParent = index,
            depth = parent.depth + 1,
            itemLabel = "[$itemIndex]",
            rawKeyName = null,
            pathSegment = JsonTreePathSegment.ArrayIndex(itemIndex),
            itemNode = arrayNode.get(itemIndex),
            placeholderLookup = placeholderLookup,
        )
    }

    override fun getChildCount(): Int = items.count
    override fun getAllowsChildren(): Boolean = !arrayNode.isEmpty
    override fun isLeaf(): Boolean = arrayNode.isEmpty
    override fun createChild(index: Int) = items.createChild(this, index)
}

private class ObjectContainerJsonTreeNode(
    parentNode: LazyJsonTreeNode?,
    indexInParent: Int,
    depth: Int,
    keyText: String,
    rawKeyName: String?,
    pathSegment: JsonTreePathSegment?,
    private val objectNode: JsonNode,
    private val placeholderLookup: Map<String, String>,
) : LazyJsonTreeNode(
    parentNode = parentNode,
    indexInParent = indexInParent,
    depth = depth,
    keyText = keyText,
    rawKeyName = rawKeyName,
    valueText = if (objectNode.isEmpty) "{}" else null,
    rawCopyValue = if (objectNode.isEmpty) "{}" else null,
    valueKind = if (objectNode.isEmpty) JsonTreeValueKind.EMPTY_OBJECT else JsonTreeValueKind.OBJECT,
    containerCount = objectNode.size(),
    jsonNode = objectNode,
    pathSegment = pathSegment,
    displayText = if (objectNode.isEmpty) "$keyText : {}" else "$keyText {${objectNode.size()}}",
) {
    private class FieldLayout(
        val fieldNames: Array<String>,
        val fieldNodes: Array<JsonNode>,
        val cumulativeEndIndices: IntArray,
        val totalChildCount: Int,
    )

    private val layout by lazy(LazyThreadSafetyMode.NONE) { buildLayout() }
    private val items by lazy(LazyThreadSafetyMode.NONE) { JsonTreeChildren(layout.totalChildCount, createItem = ::createItem) }

    override fun getChildCount(): Int = items.count
    override fun getAllowsChildren(): Boolean = !objectNode.isEmpty
    override fun isLeaf(): Boolean = objectNode.isEmpty
    override fun createChild(index: Int) = items.createChild(this, index)

    private fun createItem(parent: LazyJsonTreeNode, index: Int, itemIndex: Int): LazyJsonTreeNode {
        val fieldIndex = findFieldIndex(layout.cumulativeEndIndices, itemIndex)
        val fieldName = layout.fieldNames[fieldIndex]
        val fieldNode = layout.fieldNodes[fieldIndex]
        val label = displayKey(fieldName)
        val flatten = fieldNode.isArray && !fieldNode.isEmpty
        val rangeStart = if (fieldIndex == 0) 0 else layout.cumulativeEndIndices[fieldIndex - 1]
        val arrayIndex = itemIndex - rangeStart
        return createJsonTreeNode(
            parentNode = parent,
            indexInParent = index,
            depth = parent.depth + 1,
            itemLabel = if (flatten) "$label[$arrayIndex]" else label,
            rawKeyName = fieldName,
            pathSegment = if (flatten) JsonTreePathSegment.PropertyArrayIndex(fieldName, arrayIndex)
                else JsonTreePathSegment.Property(fieldName),
            itemNode = if (flatten) fieldNode.get(arrayIndex) else fieldNode,
            placeholderLookup = placeholderLookup,
        )
    }

    private fun buildLayout(): FieldLayout {
        val fieldCount = objectNode.size()
        val fieldNames = Array(fieldCount) { "" }
        val fieldNodes = arrayOfNulls<JsonNode>(fieldCount)
        val cumulativeEndIndices = IntArray(fieldCount)
        var index = 0
        var totalChildren = 0
        val fieldNamesIterator = objectNode.fieldNames()
        while (fieldNamesIterator.hasNext() && index < fieldCount) {
            val fieldName = fieldNamesIterator.next()
            val fieldNode = objectNode.get(fieldName)
            fieldNames[index] = fieldName
            fieldNodes[index] = fieldNode
            val span = if (fieldNode.isArray && !fieldNode.isEmpty) fieldNode.size() else 1
            totalChildren += span
            cumulativeEndIndices[index] = totalChildren
            index += 1
        }
        @Suppress("UNCHECKED_CAST")
        return FieldLayout(
            fieldNames = fieldNames,
            fieldNodes = fieldNodes as Array<JsonNode>,
            cumulativeEndIndices = cumulativeEndIndices,
            totalChildCount = totalChildren,
        )
    }
}

private fun displayKey(name: String): String =
    if (name.isBlank() || name.any { it == '[' || it == ']' || it == '\"' || it == '\\' || it < ' ' }) {
        TextNode.valueOf(name).toString()
    } else name

private fun createJsonTreeNode(
    parentNode: LazyJsonTreeNode,
    indexInParent: Int,
    depth: Int,
    itemLabel: String,
    rawKeyName: String?,
    pathSegment: JsonTreePathSegment?,
    itemNode: JsonNode,
    placeholderLookup: Map<String, String>,
): LazyJsonTreeNode {
    return when {
        itemNode.isObject -> ObjectContainerJsonTreeNode(
            parentNode = parentNode,
            indexInParent = indexInParent,
            depth = depth,
            keyText = itemLabel,
            rawKeyName = rawKeyName,
            pathSegment = pathSegment,
            objectNode = itemNode,
            placeholderLookup = placeholderLookup,
        )
        itemNode.isArray -> ArrayContainerJsonTreeNode(
            parentNode = parentNode,
            indexInParent = indexInParent,
            depth = depth,
            keyText = itemLabel,
            rawKeyName = rawKeyName,
            pathSegment = pathSegment,
            arrayNode = itemNode,
            placeholderLookup = placeholderLookup,
        )
        else -> createScalarLeafNode(
            parentNode = parentNode,
            indexInParent = indexInParent,
            depth = depth,
            keyText = itemLabel,
            rawKeyName = rawKeyName,
            valueNode = itemNode,
            pathSegment = pathSegment,
            placeholderLookup = placeholderLookup,
        )
    }
}

private fun createScalarLeafNode(
    parentNode: LazyJsonTreeNode,
    indexInParent: Int,
    depth: Int,
    keyText: String,
    rawKeyName: String?,
    valueNode: JsonNode,
    pathSegment: JsonTreePathSegment?,
    placeholderLookup: Map<String, String>,
): LeafJsonTreeNode {
    val (valueText, rawCopyValue, kind) = when {
        valueNode.isObject -> Triple("{}", "{}", JsonTreeValueKind.EMPTY_OBJECT)
        valueNode.isArray -> Triple("[]", "[]", JsonTreeValueKind.EMPTY_ARRAY)
        valueNode.isNull -> Triple("null", "null", JsonTreeValueKind.NULL)
        valueNode.isBoolean -> {
            val boolText = valueNode.booleanValue().toString()
            Triple(boolText, boolText, JsonTreeValueKind.BOOLEAN)
        }
        valueNode.isNumber -> {
            val numberText = valueNode.asText()
            Triple(numberText, numberText, JsonTreeValueKind.NUMBER)
        }
        valueNode.isTextual -> {
            val rawText = valueNode.textValue()
            val placeholder = placeholderLookup[rawText]
            if (placeholder != null) {
                Triple(placeholder, placeholder, JsonTreeValueKind.PLACEHOLDER)
            } else {
                Triple(valueNode.toString(), rawText, JsonTreeValueKind.STRING)
            }
        }
        else -> {
            val text = valueNode.toString()
            Triple(text, text, JsonTreeValueKind.STRING)
        }
    }

    return LeafJsonTreeNode(
        parentNode = parentNode,
        indexInParent = indexInParent,
        depth = depth,
        keyText = keyText,
        rawKeyName = rawKeyName,
        valueText = valueText,
        rawCopyValue = rawCopyValue,
        valueKind = kind,
        jsonNode = valueNode,
        pathSegment = pathSegment,
    )
}

private fun findFieldIndex(cumulativeEndIndices: IntArray, childIndex: Int): Int {
    var low = 0
    var high = cumulativeEndIndices.lastIndex
    while (low < high) {
        val mid = (low + high) ushr 1
        if (cumulativeEndIndices[mid] <= childIndex) {
            low = mid + 1
        } else {
            high = mid
        }
    }
    return low
}
