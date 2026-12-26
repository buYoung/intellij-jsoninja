package com.livteam.jsoninja.extensions

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoType
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EmptyEditorHighlighter
import com.intellij.openapi.util.TextRange
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.component.editor.JsonDocumentFactory

class JsoninjaEditorPreprocessingTest : BasePlatformTestCase() {
    fun testFastModePreservesPasteInsideLongStringsAndCommentsButFormatsSelectAll() {
        val text = "[\"${"a".repeat(10_000)}\", /* block */ 1] // line"
        val file = myFixture.configureByText("paste.json5", text)
        val editor = myFixture.editor as EditorEx
        editor.document.putUserData(JsonDocumentFactory.JSONINJA_EDITOR_KEY, true)
        editor.highlighter = EmptyEditorHighlighter(editor.colorsScheme, HighlighterColors.TEXT)
        val settings = JsoninjaSettingsState.getInstance(project)
        val previous = settings.pasteFormatState
        val processor = JsoninjaPastePreProcessor()
        fun paste() = processor.preprocessOnPaste(project, file, editor, "[1, 2]", null)
        try {
            settings.pasteFormatState = JsonFormatState.UGLIFY.name
            for (offset in listOf(9_999, text.indexOf("block"), text.indexOf("line"))) {
                editor.caretModel.moveToOffset(offset)
                assertEquals("[1, 2]", paste())
            }
            editor.selectionModel.setSelection(0, text.length)
            assertEquals("[1,2]", paste())
        } finally {
            settings.pasteFormatState = previous
        }
    }

    fun testDeferredPasteDoesNotStealMovedCaretOrReplaceNewSelection() {
        val text = "[0, [1, 2]]"
        myFixture.configureByText("deferred.json", text)
        val editor = myFixture.editor
        val processor = JsoninjaPastePreProcessor()
        val range = TextRange(4, 10)
        fun apply() = WriteCommandAction.runWriteCommandAction(project) {
            processor.applyDeferredPaste(editor, range, "[1, 2]", "[1,2]")
        }
        editor.caretModel.moveToOffset(6)
        apply()
        assertEquals(6, editor.caretModel.offset)
        assertEquals(text, editor.document.text)
        editor.selectionModel.setSelection(5, 9)
        apply()
        assertEquals("1, 2", editor.selectionModel.selectedText)
        editor.selectionModel.removeSelection()
        editor.caretModel.moveToOffset(1)
        apply()
        assertEquals("[0, [1,2]]", editor.document.text)
        assertEquals(1, editor.caretModel.offset)
    }

    fun testHighlightSuppressionIsLimitedToValidValuePlaceholderRangesAndLanguage() {
        val filter = JsoninjaTemplateHighlightErrorFilter()
        fun accepts(name: String, text: String, token: String, marked: Boolean = true): Boolean {
            val file = myFixture.configureByText(name, text)
            if (marked) myFixture.editor.document.putUserData(JsonDocumentFactory.JSONINJA_EDITOR_KEY, true)
            val start = text.indexOf(token)
            val error = HighlightInfo.newHighlightInfo(HighlightInfoType.ERROR)
                .range(start, start + token.length).createUnconditionally()
            return filter.accept(error, file)
        }
        val text = """{"id":{{user}},"other":"{{literal}}"}"""
        assertFalse(accepts("valid.json", text, "user"))
        assertTrue(accepts("quoted.json", text, "literal"))
        assertTrue(accepts("span.json", text, "{{user}},"))
        assertTrue(accepts("unmarked.json", text, "user", marked = false))
        assertTrue(accepts("strict.json", "{id:{{user}}}", "user"))
        assertFalse(accepts("permissive.json5", "{id:{{user}}}", "user"))
    }
}
