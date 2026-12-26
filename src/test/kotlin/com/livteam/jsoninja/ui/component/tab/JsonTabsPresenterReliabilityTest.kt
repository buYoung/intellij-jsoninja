package com.livteam.jsoninja.ui.component.tab

import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.util.concurrent.TimeUnit

class JsonTabsPresenterReliabilityTest : BasePlatformTestCase() {
    fun testClosingInactiveTabKeepsSelectedEditorAndExtension() {
        val tabs = createTabs()
        tabs.addNewTabFromPlusTab()
        tabs.addNewTabFromPlusTab()
        val middle = checkNotNull(tabs.getView().selectedComponent)
        tabs.addNewTabFromPlusTab(fileExtension = "json5")
        val active = checkNotNull(tabs.getCurrentEditor())
        tabs.onTabCloseClicked(middle)
        awaitCondition { tabs.getJsonTabCount() == 2 }
        assertSame(active, tabs.getCurrentEditor())
        assertEquals("json5", tabs.getCurrentFileExtension())
    }

    fun testRenamedTabDuplicateRetainsCustomTitleAndNumberingSkipsTakenNames() {
        val tabs = createTabs()
        val view = tabs.getView()
        tabs.addNewTabFromPlusTab()
        val source = checkNotNull(view.selectedComponent)
        tabs.renameTab(source, "JSON 2")
        tabs.duplicateTab(source)
        awaitCondition { view.tabCount == 2 }
        tabs.addNewTabFromPlusTab()
        assertEquals(listOf("JSON 2", "JSON 2 (2)", "JSON 3"), view.getAllTabComponents().map(view::getTabTitle))
    }

    fun testOnlyEditedFileCopiesPromptAndCancelPreservesContent() {
        val tabs = createTabs()
        var prompts = 0
        TestDialogManager.setTestDialog({ prompts++; 1 }, testRootDisposable)
        tabs.addNewTabFromPlusTab(content = "[]", fileExtension = "json")
        checkNotNull(tabs.getCurrentEditor()).setText("[1]")
        assertTrue(tabs.closeCurrentTab())
        val file = LightVirtualFile("source.json", "{}")
        tabs.addFileCopyTab(file, "{\r\n}")
        val editor = checkNotNull(tabs.getCurrentEditor())
        editor.setText("[]")
        editor.setText("{\n}")
        assertTrue(tabs.closeCurrentTab())
        assertEquals(0, prompts)
        tabs.addFileCopyTab(file, "{}")
        val edited = checkNotNull(tabs.getCurrentEditor())
        edited.setText("{\"n\":1}")
        assertFalse(tabs.closeCurrentTab())
        assertEquals(1, prompts)
        assertSame(edited, tabs.getCurrentEditor())
        assertEquals("{\"n\":1}", edited.getText())
        assertEquals("{}", file.content.toString())
    }

    fun testBulkCloseConfirmsOnceBeforeRemovingAnyTab() {
        val tabs = createTabs()
        tabs.addNewTabFromPlusTab()
        val keep = checkNotNull(tabs.getView().selectedComponent)
        repeat(2) {
            tabs.addFileCopyTab(LightVirtualFile("$it.json", "[]"), "[]")
            checkNotNull(tabs.getCurrentEditor()).setText("[1]")
        }
        var prompts = 0
        TestDialogManager.setTestDialog({ prompts++; if (prompts == 1) 1 else 0 }, testRootDisposable)
        tabs.closeAllTabs()
        awaitCondition { prompts > 0 }
        assertEquals(1, prompts)
        assertEquals(3, tabs.getJsonTabCount())
        tabs.closeOtherTabs(keep)
        awaitCondition { tabs.getJsonTabCount() == 1 }
        assertEquals(2, prompts)
        assertSame(keep, tabs.getView().selectedComponent)
    }

    fun testCloseOthersAbortsWhenKeptTabClosesDuringConfirmation() {
        val tabs = createTabs()
        val view = tabs.getView()
        tabs.addNewTabFromPlusTab()
        val keep = checkNotNull(view.selectedComponent)
        tabs.addFileCopyTab(LightVirtualFile("data.json", "[]"), "[]")
        val edited = checkNotNull(tabs.getCurrentEditor())
        edited.setText("[1]")
        var prompted = false
        TestDialogManager.setTestDialog({
            view.selectedIndex = view.indexOfComponent(keep)
            tabs.closeCurrentTab()
            prompted = true
            0
        }, testRootDisposable)
        tabs.closeOtherTabs(keep)
        awaitCondition { prompted }
        assertEquals(1, tabs.getJsonTabCount())
        assertSame(edited, tabs.getCurrentEditor())
    }

    private fun createTabs(): JsonTabsPresenter =
        JsonTabsPresenter(project, testRootDisposable, JsonTabsView(project, testRootDisposable))

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Tab operation did not settle before the deadline", condition())
    }
}
