package com.livteam.jsoninja.ui.component.editor

import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.TemplatePlaceholderSupport
import javax.swing.JTree

class JsonEditorTreeReliabilityTest : BasePlatformTestCase() {
    fun testSubtreeCopyRestoresOnlyUnquotedPlaceholdersFromTheSourceModel() {
        val model = treeModel("""{"a":{"id":{{ user }},"literal":"{{user}}"},"unrelated":{{other}}}""")
        val subtree = model.rootNode().child(0)
        val formatter = project.service<JsonFormatterService>()
        fun copy(node: LazyJsonTreeNode): String = model.restorePlaceholders(
            formatter.formatJsonNode(checkNotNull(node.jsonNode), JsonFormatState.UGLIFY),
        )
        assertEquals("""{"id":{{ user }},"literal":"{{user}}"}""", copy(subtree))
        assertEquals("{{ user }}", copy(subtree.child(0)))
        assertEquals("\"{{user}}\"", copy(subtree.child(1)))
    }

    fun testDisplayedStringAndKeysAreDistinctFromTheirCopyValues() {
        val root = treeModel("""{"":"a\"b\nc","a[0]":1,"a":[2]}""").rootNode()
        assertEquals("\"\"", root.child(0).keyText)
        assertEquals("", root.child(0).rawKeyName)
        assertEquals("\"a\\\"b\\nc\"", root.child(0).valueText)
        assertEquals("a\"b\nc", root.child(0).rawCopyValue)
        assertEquals("\"a[0]\"", root.child(1).keyText)
        assertEquals("a[0]", root.child(1).rawKeyName)
        assertEquals("a[0]", root.child(2).keyText)
        assertEquals("a", root.child(2).rawKeyName)
        val emptyKeyItem = treeModel("""{"":[7]}""").rootNode().child(0)
        assertEquals("", emptyKeyItem.rawKeyName)
        assertEquals("\"\"[0]", emptyKeyItem.keyText)
        assertEquals("$[\"\"][0]", emptyKeyItem.buildQueryPath(JsonQueryType.JAYWAY_JSONPATH))
        assertNull(treeModel("[7]").rootNode().child(0).rawKeyName)
    }

    fun testStaleModelDisablesCopyActionsButEmptyKeyCanBeCopied() {
        val view = JsonEditorTreeView(project)
        Disposer.register(testRootDisposable, view)
        var current = true
        view.setTreeModel(treeModel("""{"":1}""")) { current }
        (view.focusTarget as JTree).setSelectionRow(0)
        val actions = view.createTreePopupGroup().getChildren(null as AnActionEvent?).take(3)
        for (isCurrent in listOf(true, false)) {
            current = isCurrent
            for (action in actions) {
                val event = AnActionEvent.createEvent(action, DataContext.EMPTY_CONTEXT, null, ActionPlaces.POPUP, ActionUiKind.NONE, null)
                action.update(event)
                assertEquals(isCurrent, event.presentation.isEnabled)
            }
        }
    }

    fun testEmptyRootAndNestedContainersHaveExactlyOneVisibleLeaf() {
        for (input in listOf("{}", "[]", "[[]]", "[{}]")) {
            val root = treeModel(input).rootNode()
            assertEquals(1, root.childCount)
            val leaf = root.child(0)
            assertTrue(leaf.isLeaf)
            assertEquals(0, leaf.childCount)
            assertEquals(if ('{' in input) "{}" else "[]", leaf.rawCopyValue)
        }
    }

    fun testExpandAllMakesBoundedProgressAndPreservesFlattenedArrayIndices() {
        val values = (0 until 3000).joinToString(",")
        val model = treeModel("""{"nested":{"data":[$values]}}""")
        val view = JsonEditorTreeView(project)
        Disposer.register(testRootDisposable, view)
        view.setTreeModel(model)
        val tree = view.focusTarget as JTree
        assertTrue(tree.rowCount <= JSON_TREE_PAGE_SIZE)
        val nested = model.rootNode().child(0)
        val range = nested.child(nested.childCount - 1)
        assertNull(range.jsonNode)
        val last = range.child(range.childCount - 1)
        assertEquals("2999", last.rawCopyValue)
        assertEquals("$.nested.data[2999]", last.buildQueryPath(JsonQueryType.JAYWAY_JSONPATH))
        val totalRows = 1 + nested.childCount + 3000
        repeat(8) {
            if (tree.rowCount == totalRows) return@repeat
            val before = tree.rowCount
            view.expandAllBounded()
            assertTrue(tree.rowCount > before)
            assertTrue(tree.rowCount <= maxOf(2000, before + JSON_TREE_PAGE_SIZE))
        }
        assertEquals(totalRows, tree.rowCount)
    }

    fun testFindReachesCollapsedPagesByKeyAndValueWithoutSearchingRangeLabels() {
        val items = List(JSON_TREE_PAGE_SIZE) { "0" }.joinToString(",")
        val model = treeModel("""{"nested":{"items":[$items,{"Needle":"needle","other":"NEEDLE","ref":{{needle}}}]}}""")
        val view = JsonEditorTreeView(project)
        Disposer.register(testRootDisposable, view)
        view.setTreeModel(model)
        view.collapseAll()
        val tree = view.focusTarget as JTree
        val before = tree.rowCount
        val matches = model.findRows("needle") {}
        assertEquals(before, tree.rowCount)
        assertEquals(3, matches.size)
        assertTrue(model.findRows("…") {}.isEmpty())
        val path = matches[1].resolve(model)
        tree.scrollPathToVisible(path)
        assertTrue(tree.isVisible(path))
        val row = path.lastPathComponent as LazyJsonTreeNode
        assertEquals("$.nested.items[$JSON_TREE_PAGE_SIZE].other", row.buildQueryPath(JsonQueryType.JAYWAY_JSONPATH))
        assertEquals("NEEDLE", row.rawCopyValue)
    }

    private fun treeModel(source: String): JsonEditorTreeModel {
        val replacement = TemplatePlaceholderSupport.extractAndReplaceValuePlaceholders(source)
        val node = service<JsonObjectMapperService>().readTreeFast(replacement.replacedText)
        return JsonEditorTreeModel(node, replacement.mappings)
    }

    private fun JsonEditorTreeModel.rootNode() = root as LazyJsonTreeNode
    private fun LazyJsonTreeNode.child(index: Int) = getChildAt(index) as LazyJsonTreeNode
}
