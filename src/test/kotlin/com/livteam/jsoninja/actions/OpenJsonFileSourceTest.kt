package com.livteam.jsoninja.actions

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class OpenJsonFileSourceTest : BasePlatformTestCase() {
    fun testUnsavedDocumentWinsOverDiskAndIsRecheckedAfterLoading() {
        val file = myFixture.configureByText("unsaved.json", "[]").virtualFile
        val document = myFixture.editor.document
        val first = "[\"한글\"]"
        WriteCommandAction.runWriteCommandAction(project) { document.setText(first) }
        val source = JsonFileSource.capture(file)
        val loaded = source.loadText()
        assertEquals(first, loaded)
        assertEquals(first.toByteArray().size.toLong(), source.sizeBytes())
        WriteCommandAction.runWriteCommandAction(project) { document.setText("[2]") }
        assertEquals("[2]", source.latestText(loaded))
    }
}
