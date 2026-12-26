package com.livteam.jsoninja.ui.component.jsonQuery

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.SearchTextField
import com.intellij.util.ui.UIUtil
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.settings.JsoninjaSettingsListener
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.component.main.JsoninjaPanelPresenter
import com.livteam.jsoninja.ui.component.model.JsonQueryUiState
import com.livteam.jsoninja.ui.component.tab.JsonTabsPresenter
import com.livteam.jsoninja.ui.component.tab.JsonTabsView
import java.awt.Component
import java.awt.Container
import java.awt.event.KeyEvent
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

class JsonQueryPresenterReliabilityTest : BasePlatformTestCase() {
    fun testFilteredRequestRejectsAnEditAnotherDocumentOrDifferentQuery() {
        val model = JsonQueryUiState()
        val factory = EditorFactory.getInstance()
        val original = """{"id":1,"item":{"id":2}}"""
        val document = factory.createDocument("""{"id":2}""")
        val engine = JsonQueryType.JAYWAY_JSONPATH
        val initial = document.immutableCharSequence
        model.resultApplied(original, original, initial)
        assertFalse(model.hasEditedFilterResult(initial))
        val request = model.capture(document, "$.id", engine, searchDisplayed = false)
        assertTrue(request.matches(document, "$.id", engine))
        assertFalse(request.matches(factory.createDocument(document.text), "$.id", engine))
        assertFalse(request.matches(document, "$.item", engine))
        assertFalse(request.matches(document, "$.id", JsonQueryType.JMESPATH))
        WriteCommandAction.runWriteCommandAction(project) { document.setText("""{"id":3}""") }
        assertFalse(request.matches(document, "$.id", engine))
        assertEquals(original, request.source.toString())
        assertEquals(document.text, model.capture(document, "$.id", engine, searchDisplayed = true).source.toString())
        assertEquals(original, model.originalJson)
        assertTrue(model.hasEditedFilterResult(document.immutableCharSequence))
        assertFalse(model.hasEditedFilterResult(initial.toString()))
        model.clear()
        assertFalse(model.hasEditedFilterResult(document.immutableCharSequence))
    }

    fun testEnterSearchesOriginalShiftEnterSearchesDisplayAndGenerationClearsFilter() {
        val settings = JsoninjaSettingsState.getInstance(project)
        val previousType = settings.jsonQueryType
        val history = PropertiesComponent.getInstance()
        val key = "com.livteam.jsoninja.query.history"
        val oldHistory = history.getValue(key)
        try {
            settings.jsonQueryType = JsonQueryType.JAYWAY_JSONPATH.name
            history.unsetValue(key)
            val tabs = JsonTabsView(project, testRootDisposable)
            val panel = JsoninjaPanelPresenter(project, testRootDisposable, tabs)
            val original = """{"id":1,"item":{"id":2}}"""
            panel.addNewTab(original)
            val editor = checkNotNull(panel.getCurrentEditor())
            val components = descendants(checkNotNull(tabs.selectedComponent))
            val field = components.filterIsInstance<SearchTextField>().single()
            val banner = components.filterIsInstance<EditorNotificationPanel>().single {
                !SwingUtilities.isDescendingFrom(it, editor)
            }

            field.text = "$.item.id"
            press(field, KeyEvent.VK_ENTER)
            field.text = "unfinished"
            field.addCurrentTextToHistory()
            assertTrue(field.history.isEmpty())

            field.text = "$.item"
            press(field, KeyEvent.VK_ENTER)
            project.messageBus.syncPublisher(JsoninjaSettingsListener.TOPIC).onSettingsChanged(settings)
            awaitUi { banner.isVisible }
            assertEquals(listOf("$.item"), field.history)
            field.text = "$.id"
            press(field, KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK)
            awaitUi { editor.getText() == "2" }
            press(field, KeyEvent.VK_ENTER)
            awaitUi { editor.getText() == "1" }
            press(field, KeyEvent.VK_ESCAPE)
            assertEquals(original, editor.getText())
            assertFalse(banner.isVisible)

            field.text = "$.item"
            press(field, KeyEvent.VK_ENTER)
            awaitUi { banner.isVisible }
            val generated = """{"id":42}"""
            panel.setRandomJsonData(generated, skipFormatting = true)
            assertFalse(banner.isVisible)
            press(field, KeyEvent.VK_ESCAPE)
            assertEquals(generated, editor.getText())
        } finally {
            settings.jsonQueryType = previousType
            history.setValue(key, oldHistory)
        }
    }

    fun testClosingFileCopyAfterSearchingAnEditedResultStillConfirmsDiscardUntilRestore() {
        val settings = JsoninjaSettingsState.getInstance(project)
        val previousType = settings.jsonQueryType
        val history = PropertiesComponent.getInstance()
        val key = "com.livteam.jsoninja.query.history"
        val oldHistory = history.getValue(key)
        try {
            settings.jsonQueryType = JsonQueryType.JAYWAY_JSONPATH.name
            val view = JsonTabsView(project, testRootDisposable)
            val tabs = JsonTabsPresenter(project, testRootDisposable, view)
            val original = """{"id":1,"item":{"id":2}}"""
            tabs.addFileCopyTab(LightVirtualFile("source.json", original), original)
            val editor = checkNotNull(tabs.getCurrentEditor())
            val field = descendants(checkNotNull(view.selectedComponent)).filterIsInstance<SearchTextField>().single()
            var prompts = 0
            TestDialogManager.setTestDialog({ prompts++; 1 }, testRootDisposable)

            field.text = "$.item"
            press(field, KeyEvent.VK_ENTER)
            awaitUi { editor.getText() != original }
            editor.setText("""{"id":3}""")
            field.text = "$.id"
            press(field, KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK)
            awaitUi { editor.getText() == "3" }
            assertFalse(tabs.closeCurrentTab())
            press(field, KeyEvent.VK_ENTER)
            awaitUi { editor.getText() == "1" }
            assertFalse(tabs.closeCurrentTab())
            press(field, KeyEvent.VK_ESCAPE)
            assertEquals(original, editor.getText())
            assertTrue(tabs.closeCurrentTab())
            assertEquals(2, prompts)
        } finally {
            settings.jsonQueryType = previousType
            history.setValue(key, oldHistory)
        }
    }

    fun testFormattingIsIndependentAcrossTabsAndDoesNotOverwriteEdits() {
        val tabs = JsonTabsView(project, testRootDisposable)
        val panel = JsoninjaPanelPresenter(project, testRootDisposable, tabs)
        panel.addNewTab("""{ "a": 1 }""")
        val first = checkNotNull(panel.getCurrentEditor())
        panel.formatJson(JsonFormatState.UGLIFY)
        panel.addNewTab("""{ "b": 2 }""")
        val second = checkNotNull(panel.getCurrentEditor())
        panel.formatJson(JsonFormatState.UGLIFY)
        awaitUi { first.getText() == """{"a":1}""" && second.getText() == """{"b":2}""" }
        panel.formatJson(JsonFormatState.PRETTIFY)
        second.setText("""{"edited":true}""")
        tabs.selectedIndex = 0
        panel.formatJson(JsonFormatState.PRETTIFY)
        awaitUi { first.getText().contains('\n') }
        assertEquals("""{"edited":true}""", second.getText())
    }

    private fun press(field: SearchTextField, key: Int, modifiers: Int = 0) {
        val editor = field.textEditor
        val event = KeyEvent(editor, KeyEvent.KEY_PRESSED, 0L, modifiers, key, KeyEvent.CHAR_UNDEFINED)
        editor.keyListeners.forEach { it.keyPressed(event) }
        assertTrue(event.isConsumed)
    }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Query or document operation did not finish", condition())
    }
}
