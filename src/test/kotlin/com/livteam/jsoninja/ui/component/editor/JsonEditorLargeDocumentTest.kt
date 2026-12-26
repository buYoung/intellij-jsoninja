package com.livteam.jsoninja.ui.component.editor

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EmptyEditorHighlighter
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class JsonEditorLargeDocumentTest : BasePlatformTestCase() {
    fun testLongLineTrackingHandlesSplitsJoinsAndUnrelatedLines() {
        val view = JsonEditorTextView(project, isEmbeddedInDialog = true)
        try {
            val editor = view.editor.getEditor(true) as EditorEx
            val document = editor.document
            val line = "a".repeat(10_000)
            WriteCommandAction.runWriteCommandAction(project) {
                document.setText("$line\n$line")
                assertTrue(editor.highlighter is EmptyEditorHighlighter)
                document.insertString(5_000, "\n")
                assertTrue(editor.highlighter is EmptyEditorHighlighter)
                document.insertString(15_002, "\n")
                assertFalse(editor.highlighter is EmptyEditorHighlighter)
                document.deleteString(5_000, 5_001)
                assertTrue(editor.highlighter is EmptyEditorHighlighter)
                document.deleteString(0, 1)
                assertFalse(editor.highlighter is EmptyEditorHighlighter)
            }
        } finally {
            Disposer.dispose(view)
        }
    }

    fun testFoldBudgetKeepsOuterArrayAndLaterShallowSiblings() {
        val text = "[\n[\n" + "{\n},".repeat(15_000) + "{\n}\n],\n{\n}\n]"
        val regions = collectJsonFoldRegions(text)
        assertEquals(15_000, regions.size)
        assertTrue(regions.any { it.startOffset == 0 && it.endOffset == text.length })
        assertTrue(regions.any { it.startOffset == 2 })
        assertTrue(regions.any { it.startOffset == text.lastIndexOf('{') })
    }

    fun testUnmatchedClosersDoNotDiscardOpenersOrPreventLaterFolding() {
        val text = "[".repeat(30_000) + "}".repeat(30_000) + "\n]\n{\n[\n}\n[\n]"
        val regions = collectJsonFoldRegions(text)
        assertEquals(listOf(29_999, text.indexOf('{'), text.lastIndexOf('[')), regions.map { it.startOffset })
    }
}
