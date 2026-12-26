package com.livteam.jsoninja.ui.component.editor

import javax.swing.tree.TreePath

// Keep indices rather than Swing nodes: matches share their ancestors even in a deep tree.
internal class JsonTreeMatch(val parent: JsonTreeMatch?, private val index: Int) {
    fun resolve(model: JsonEditorTreeModel): TreePath {
        val indices = ArrayDeque<Int>()
        var match: JsonTreeMatch? = this
        while (match != null) {
            indices.addFirst(match.index)
            match = match.parent
        }
        var node = model.root as LazyJsonTreeNode
        var path = TreePath(node)
        for (childIndex in indices) {
            node = node.getChildAt(childIndex)
            path = path.pathByAddingChild(node)
        }
        return path
    }
}

internal fun JsonEditorTreeModel.findRows(term: String, checkCancellation: () -> Unit): List<JsonTreeMatch> {
    if (term.isEmpty()) return emptyList()
    val matches = ArrayList<JsonTreeMatch>()
    var branch = searchRoot()
    var parent: JsonTreeMatch? = null
    var nextIndex = 0
    // Walk the same flattened rows and pages as the renderer, without populating its child caches.
    while (true) {
        checkCancellation()
        if (nextIndex == branch.childCount) {
            nextIndex = branch.indexInParent + 1
            branch = branch.parentNode ?: break
            parent = parent?.parent
            continue
        }
        val row = branch.createChild(nextIndex++)
        val found = row.valueKind != JsonTreeValueKind.RANGE &&
            (row.keyText.contains(term, ignoreCase = true) || row.valueText?.contains(term, ignoreCase = true) == true)
        if (!found && row.isLeaf) continue
        val match = JsonTreeMatch(parent, row.indexInParent)
        if (found) matches.add(match)
        if (!row.isLeaf) {
            branch = row
            parent = match
            nextIndex = 0
        }
    }
    return matches
}
