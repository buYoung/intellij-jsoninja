package com.livteam.jsoninja.actions

import com.intellij.json.psi.JsonFile
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.actions.editor.EditorPrettifyJsonAction
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.utils.JsonPathHelper

class JsonEditorActionTargetTest : BasePlatformTestCase() {
    fun testCopyActionsRequireJsonPsiEvenIfTextLooksLikeJson() {
        myFixture.configureByText("plain.txt", "[{\"id\":1}]")
        myFixture.editor.caretModel.moveToOffset(3)
        assertFalse(enabled(CopyJsonQueryAction()))
        assertFalse(enabled(CopyJsonArrayQueryAction()))
    }

    fun testWildcardActionUsesEventCaretAndTemplateOffsetsInJson5() {
        val text = "{first:{{one}},items:[{id:{{two}}}]}"
        val file = myFixture.configureByText("path.json5", text) as JsonFile
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(text.indexOf("one"))
        val offset = text.indexOf("two")
        val second = checkNotNull(editor.caretModel.addCaret(editor.offsetToVisualPosition(offset), false))
        assertTrue(enabled(CopyJsonQueryAction()))
        assertFalse(enabled(CopyJsonArrayQueryAction()))
        assertTrue(enabled(CopyJsonArrayQueryAction(), second))
        val path = JsonPathHelper.getPathAtOffset(file, editor.document, offset, JsonQueryType.JAYWAY_JSONPATH)
        assertEquals("$.items[0].id", path?.path)
        assertTrue(path?.isInsidePlaceholder == true)
    }

    fun testTransformRequiresWritableDocumentAndNonViewerEditor() {
        myFixture.configureByText("readonly.json", "{}")
        val editor = myFixture.editor as EditorEx
        val action = EditorPrettifyJsonAction()
        assertTrue(enabled(action))
        try {
            editor.setViewer(true)
            assertFalse(enabled(action))
            editor.setViewer(false)
            editor.document.setReadOnly(true)
            assertFalse(enabled(action))
        } finally {
            editor.document.setReadOnly(false)
            editor.setViewer(false)
        }
    }

    private fun enabled(action: AnAction, caret: Caret = myFixture.editor.caretModel.primaryCaret): Boolean {
        val data = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, myFixture.editor)
            .add(CommonDataKeys.CARET, caret)
            .build()
        val event = TestActionEvent.createTestEvent(action, data)
        action.update(event)
        return event.presentation.isEnabledAndVisible
    }
}
