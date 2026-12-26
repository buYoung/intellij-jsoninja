package com.livteam.jsoninja.diff

import com.intellij.diff.EditorDiffViewer
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.editor.DiffEditorViewerFileEditor
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.diff.util.Side
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.common.runAll
import com.intellij.ui.UiInterceptors
import com.livteam.jsoninja.model.JsonDiffDisplayMode
import com.livteam.jsoninja.model.JsonDiffSortMode
import com.livteam.jsoninja.services.JsonDiffService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.dialog.LargeFileWarningDialog
import com.livteam.jsoninja.ui.diff.JsonDiffVirtualFile
import com.livteam.jsoninja.ui.diff.JsonDiffWindowDialog

class JsonDiffReliabilityTest : FileEditorManagerTestCase() {
    private val service get() = project.service<JsonDiffService>()
    private val mode = JsonDiffDisplayMode.EDITOR_TAB
    private var wasDiffInEditor = false
    private var window: JsonDiffWindowDialog? = null

    override fun setUp() {
        super.setUp()
        wasDiffInEditor = DiffEditorTabFilesManager.isDiffInEditor
        DiffEditorTabFilesManager.isDiffInEditor = true
    }

    override fun tearDown() {
        runAll(
            { window?.takeUnless { it.isDisposed }?.close(DialogWrapper.CANCEL_EXIT_CODE) },
            { openFile()?.let { manager!!.closeFile(it) } },
            { UiInterceptors.clear() },
            { DiffEditorTabFilesManager.isDiffInEditor = wasDiffInEditor },
            { super.tearDown() }
        )
    }

    fun testFocusWithoutInputKeepsRestoreAndSwitchDoesNotSortAgain() {
        val session = openTab("""{"z":1,"a":2}""")
        val before = session.leftDocument.text
        service.changeAutoSort(session, true, { true }) { fail("Sort failed") }
        await("Missing restore snapshot") { service.canRestoreSort(session) }
        val snapshot = session.getRestorableSnapshot()
        service.openDiff(mode, null, false)
        assertSame(snapshot, session.getRestorableSnapshot())
        assertTrue(service.restoreSort(session) { true })
        session.updateValidationState(Side.LEFT, false, "stale")
        UiInterceptors.register(object : UiInterceptors.UiInterceptor<JsonDiffWindowDialog>(JsonDiffWindowDialog::class.java) {
            override fun doIntercept(component: JsonDiffWindowDialog) {
                window = component
            }
        })
        service.switchDisplayMode(session)
        await("Reattached viewer did not validate") { window != null && session.getValidationState(Side.LEFT).isValid }
        assertEquals(JsonDiffDisplayMode.WINDOW, service.getDisplayMode(session))
        assertEquals(before, session.leftDocument.text)
        assertTrue(session.shouldAutoSort)
        checkNotNull(window).close(DialogWrapper.CANCEL_EXIT_CODE)
        await("Closing the last window must release the session") { session.isClosed }
        assertNull(service.getDisplayMode(session))
    }

    fun testNewerOpenAndInterveningEditWinAndClosingTabCancelsOpen() {
        val session = openTab("{}")
        service.openDiff(mode, """{"old":1}""", false)
        service.openDiff(mode, """{"new":2}""", false)
        await("Latest input missing") { session.leftDocument.text.contains("new") }
        service.openDiff(mode, """{"stale":3}""", false)
        replace(session.leftDocument, "{")
        await("Intervening edit lost") { !session.getValidationState(Side.LEFT).isValid }
        assertEquals("{", session.leftDocument.text)
        service.openDiff(mode, """{"late":4}""", false)
        manager!!.closeFile(checkNotNull(openFile()))
        await("Closing the last tab must release the session") { session.isClosed }
        assertNull(openFile())
        assertNull(service.getDisplayMode(session))
    }

    fun testArrayOrderOffRestoresOrderButNotOverSubsequentEdits() {
        val session = openTab("[1,2]")
        replace(session.rightDocument, "[2,1]")
        fun ignoreOrder(enabled: Boolean) {
            service.changeIgnoreArrayOrder(session, enabled, { true }) { fail("Array alignment failed") }
        }
        fun right() = session.rightDocument.text.filterNot { it.isWhitespace() }
        ignoreOrder(true)
        await("Array was not aligned") { right() == "[1,2]" }
        ignoreOrder(false)
        assertEquals("[2,1]", right())
        ignoreOrder(true)
        await("Array was not realigned") { right() == "[1,2]" }
        replace(session.rightDocument, "[3,1]")
        ignoreOrder(false)
        assertEquals("[3,1]", right())
        assertFalse(service.canRestoreSort(session))
    }

    fun testSwapPreservesOriginalArrayOrderWhenAlignedSidesAreIdentical() {
        val session = openTab("[1,2]")
        replace(session.rightDocument, "[2,1]")
        service.changeIgnoreArrayOrder(session, true, { true }) { fail("Array alignment failed") }
        await("Array was not aligned") { session.rightDocument.text == session.leftDocument.text }
        service.swapSides(session) { true }
        service.changeIgnoreArrayOrder(session, false, { true }) { fail() }
        assertEquals("[2,1]", session.leftDocument.text.filterNot { it.isWhitespace() })
        assertEquals("[1,2]", session.rightDocument.text.filterNot { it.isWhitespace() })
    }

    fun testUndoSwapRestoresArrayOrderSnapshotAfterDocumentChanges() {
        val session = openTab("[1,2]")
        val editor = (checkNotNull(processor()?.activeViewer) as EditorDiffViewer).editors.first()
        val fileEditor = TextEditorProvider.getInstance().getTextEditor(editor)
        val undo = UndoManager.getInstance(project)
        fun right() = session.rightDocument.text.filterNot { it.isWhitespace() }
        replace(session.rightDocument, "[2,1,3]")
        service.changeIgnoreArrayOrder(session, true, { true }) { fail("Array alignment failed") }
        await("Array was not aligned") { right() == "[1,2,3]" }
        service.swapSides(session) { true }
        undo.undo(fileEditor)
        assertEquals("[1,2,3]", right())
        undo.redo(fileEditor)
        assertEquals("[1,2]", right())
        undo.undo(fileEditor)
        replace(session.leftDocument, "[4]")
        service.changeIgnoreArrayOrder(session, false, { true }) { fail() }
        assertEquals("[4]", session.leftDocument.text)
        assertEquals("[2,1,3]", right())
    }

    fun testSwapValidatesPendingEditAndUndoRedoMovesTitlesWithText() {
        val session = openTab("{}")
        val editor = (checkNotNull(processor()?.activeViewer) as EditorDiffViewer).editors.first()
        val fileEditor = TextEditorProvider.getInstance().getTextEditor(editor)
        val undo = UndoManager.getInstance(project)
        val invalid = "{\n// comment\n  key: ]\n}"
        session.changeTitles("one", "two")
        replace(session.leftDocument, invalid)
        service.swapSides(session) { true }
        await("Swapped side was not validated") { !session.getValidationState(Side.RIGHT).isValid }
        assertTrue(session.getValidationState(Side.RIGHT).errorMessage.orEmpty().contains("Line 3"))
        assertEquals("one", session.getTitle(Side.RIGHT))
        assertTrue(undo.isUndoAvailable(fileEditor))
        undo.undo(fileEditor)
        assertEquals(invalid, session.leftDocument.text)
        assertEquals("one", session.getTitle(Side.LEFT))
        assertEquals("two", session.getTitle(Side.RIGHT))
        undo.redo(fileEditor)
        assertEquals(invalid, session.rightDocument.text)
        assertEquals("two", session.getTitle(Side.LEFT))
        assertEquals("one", session.getTitle(Side.RIGHT))
    }

    fun testSingleCharacterDeletionSortsAndBothValidationStatesFollowEdits() {
        val session = openTab("""{"b":1,"za":2}""", true)
        val left = session.leftDocument
        val index = left.text.indexOf("za")
        WriteCommandAction.runWriteCommandAction(project) { left.deleteString(index, index + 1) }
        replace(session.rightDocument, "[")
        await("Deletion or opposite-side validation lost") {
            left.text.indexOf("\"a\"") < left.text.indexOf("\"b\"") && !session.getValidationState(Side.RIGHT).isValid
        }
        replace(left, "{")
        replace(session.rightDocument, "[]")
        await("Both validation states must be current") {
            !session.getValidationState(Side.LEFT).isValid && session.getValidationState(Side.RIGHT).isValid
        }
    }

    fun testDuplicateKeysProtectBothInputsIncludingNestedJson5AndPlaceholders() {
        val left = "{items:[{z:1,z:{{value}},a:0}]}"
        val right = """{"z":2,"a":0}"""
        val request = service.createDiffRequest(left, right, semantic = true)
        val session = checkNotNull(request.getUserData(JsonDiffKeys.JSON_DIFF_SESSION))
        assertEquals(left, session.leftDocument.text)
        assertEquals(right, session.rightDocument.text)
        for (sort in JsonDiffSortMode.entries) {
            session.changeSortMode(sort)
            for (ignore in listOf(false, true)) {
                session.changeIgnoreArrayOrder(ignore)
                var unavailable = false
                service.applySortOnce(session, { true }) { unavailable = true }
                await("Duplicate keys must prevent $sort, ignore=$ignore") { unavailable }
                assertEquals(left, session.leftDocument.text)
                assertEquals(right, session.rightDocument.text)
            }
        }
    }

    fun testUtf8WarningCancelPreservesOptionsAndPreventsOpening() {
        val settings = JsoninjaSettingsState.getInstance(project)
        val previousWarning = settings.showLargeFileWarning
        val previousThreshold = settings.largeFileThresholdMB
        val input = "\"${"한".repeat(350_000)}\""
        val factory = EditorFactory.getInstance()
        val session = JsonDiffSession(factory.createDocument(input), factory.createDocument("{}"), false)
        var warnings = 0
        fun cancelWarning() {
            UiInterceptors.register(object : UiInterceptors.UiInterceptor<LargeFileWarningDialog>(LargeFileWarningDialog::class.java) {
                override fun doIntercept(component: LargeFileWarningDialog) {
                    warnings++
                    component.close(DialogWrapper.CANCEL_EXIT_CODE)
                }
            })
        }
        try {
            settings.showLargeFileWarning = true
            settings.largeFileThresholdMB = 1
            cancelWarning()
            service.changeAutoSort(session, true, { true }) { fail() }
            cancelWarning()
            service.changeSortMode(session, JsonDiffSortMode.LEFT_ORDER, { true }) { fail() }
            cancelWarning()
            service.changeIgnoreArrayOrder(session, true, { true }) { fail() }
            assertEquals(3, warnings)
            assertFalse(session.shouldAutoSort)
            assertFalse(session.shouldIgnoreArrayOrder)
            assertEquals(JsonDiffSortMode.KEY_ASCENDING, session.sortMode)
            assertEquals(0L, session.currentGeneration)
            assertEquals(input, session.leftDocument.text)
            cancelWarning()
            service.openDiff(mode, input, true)
            await("UTF-8 size must be checked before opening") { warnings == 4 }
            assertNull(openFile())
        } finally {
            settings.showLargeFileWarning = previousWarning
            settings.largeFileThresholdMB = previousThreshold
        }
    }

    private fun openFile() = manager!!.openFiles.filterIsInstance<JsonDiffVirtualFile>().singleOrNull()

    private fun processor(): DiffRequestProcessor? {
        val file = openFile() ?: return null
        val editor = manager!!.getEditors(file).filterIsInstance<DiffEditorViewerFileEditor>().firstOrNull()
        return editor?.editorViewer as? DiffRequestProcessor
    }

    private fun openTab(input: String, autoSort: Boolean = false): JsonDiffSession {
        service.openDiff(mode, input, autoSort)
        await("Expected an editor diff viewer") {
            val current = processor() ?: return@await false
            if (current.activeViewer !is EditorDiffViewer) current.fireProcessorActivated()
            current.activeViewer is EditorDiffViewer
        }
        return checkNotNull(openFile()).jsonDiffChain.session
    }

    private fun replace(document: Document, text: String) {
        WriteCommandAction.runWriteCommandAction(project, "Edit JSON", null, { document.setText(text) })
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail(message)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(10)
        }
    }
}
