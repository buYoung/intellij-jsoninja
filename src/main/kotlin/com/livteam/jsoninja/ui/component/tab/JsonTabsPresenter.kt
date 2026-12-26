package com.livteam.jsoninja.ui.component.tab

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsonHelperService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.ui.component.editor.JsonEditorView
import com.livteam.jsoninja.ui.component.model.TabUiState
import java.awt.Component
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class JsonTabsPresenter(
    private val project: Project,
    private val parentDisposable: Disposable,
    private val view: JsonTabsView
) {
    private var tabCounter = 1
    private var isInitializingTabs = false
    private var isBulkClosingTabs = false
    private var onTabSelectedListener: ((JsonEditorView?) -> Unit)? = null
    private var onTabContentChangedListener: ((String) -> Unit)? = null
    private var onLastJsonTabClosedListener: (() -> Unit)? = null

    private val formatterService = project.getService(JsonFormatterService::class.java)
    private val helperService = project.getService(JsonHelperService::class.java)
    private val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
    private val tabContextFactory = JsonTabContextFactory(
        project = project,
        parentDisposable = parentDisposable,
        formatterService = formatterService,
        helperService = helperService,
        onOpenInNewTabRequested = { content ->
            addNewTabFromPlusTab(content = content, fileExtension = "json")
        },
    )

    private val tabContexts = mutableMapOf<Component, TabUiState>()

    companion object {
        private const val TAB_TITLE_PREFIX = "JSON "
    }

    init {
        view.setPresenter(this)
        view.addChangeListener {
            val currentEditor = getCurrentEditor()
            onTabSelectedListener?.invoke(currentEditor)
            if (!isInitializingTabs && !isBulkClosingTabs && currentEditor != null) {
                requestFocusOnEditor(currentEditor)
            }
        }
        Disposer.register(parentDisposable) {
            coroutineScope.cancel()
            tabContexts.clear()
        }
    }

    fun setupInitialTabs() {
        launchOnEdt {
            isInitializingTabs = true
            try {
                addNewTabInternal(index = 0, shouldRequestFocus = false)
            } finally {
                isInitializingTabs = false
            }
        }
    }

    fun onPlusTabSelected() {
        launchOnEdt {
            addNewTabFromPlusTab()
        }
    }

    fun addNewTabFromPlusTab(
        content: String = "",
        fileExtension: String? = null,
        title: String? = null,
        tooltip: String? = null,
    ) {
        addNewTabInternal(
            index = view.tabCount,
            content = content,
            fileExtension = fileExtension,
            customTitle = title,
            tooltip = tooltip,
            shouldRequestFocus = true,
        )
    }

    internal fun addFileCopyTab(file: VirtualFile, content: String) {
        addNewTabInternal(
            index = view.tabCount,
            content = content,
            fileExtension = file.extension,
            customTitle = file.name,
            tooltip = file.presentableUrl,
            isFileCopy = true,
        )
    }

    private fun addNewTabInternal(
        index: Int,
        content: String = "",
        fileExtension: String? = null,
        customTitle: String? = null,
        tooltip: String? = null,
        shouldRequestFocus: Boolean = true,
        isFileCopy: Boolean = false,
    ): JsonEditorView {
        val title = customTitle?.takeIf { it.isNotBlank() } ?: nextAutomaticTitle()
        val tabContext = tabContextFactory.create(
            title = title,
            content = content,
            fileExtension = fileExtension,
            onTabContentChangedListener = onTabContentChangedListener
        )

        tabContext.hasAutomaticTitle = customTitle.isNullOrBlank()
        tabContext.fileExtension = fileExtension
        if (isFileCopy) {
            // Snapshot after the editor has normalized line endings. Immutable text shares document storage.
            tabContext.initialFileText = tabContext.editor.editor.document.immutableCharSequence
        }
        tabContexts[tabContext.panel] = tabContext

        view.insertEditorTab(title, tabContext.panel, index, tooltip)
        tabContext.panel.border = JBUI.Borders.empty()

        val insertedIndex = view.indexOfComponent(tabContext.panel)
        if (insertedIndex != -1) {
            view.selectedIndex = insertedIndex
        }
        if (shouldRequestFocus) {
            requestFocusOnEditor(tabContext.editor)
        }

        return tabContext.editor
    }

    fun onTabCloseClicked(tabContentComponent: Component) {
        launchOnEdt {
            val closableTabIndex = view.indexOfComponent(tabContentComponent)
            if (closableTabIndex == -1) return@launchOnEdt
            closeTabAt(closableTabIndex)
        }
    }

    fun closeOtherTabs(keepComponent: Component) {
        val targets = view.getAllTabComponents().filter { it !== keepComponent }
        launchOnEdt {
            if (!isOpen(keepComponent) || !canDiscardTabs(targets) || !isOpen(keepComponent)) return@launchOnEdt
            removeTabs(targets)
            view.selectedIndex = view.indexOfComponent(keepComponent)
            getCurrentEditor()?.let(::requestFocusOnEditor)
        }
    }

    fun closeAllTabs() {
        val targets = view.getAllTabComponents()
        launchOnEdt {
            if (!canDiscardTabs(targets)) return@launchOnEdt
            removeTabs(targets)
            if (view.tabCount == 0) resetAfterLastTabClosed()
        }
    }

    private fun isOpen(component: Component): Boolean = component in tabContexts && view.indexOfComponent(component) >= 0

    private fun canDiscardTabs(targets: List<Component>): Boolean {
        if (targets.isEmpty() || targets.any { !isOpen(it) }) return false
        val hasEdits = targets.any { component ->
            val tab = tabContexts.getValue(component)
            val initial = tab.initialFileText ?: return@any false
            val current = tab.queryPresenter.filteredSourceOrNull() ?: tab.editor.editor.document.immutableCharSequence
            tab.queryPresenter.hasEditedFilterResult() || !StringUtil.equals(initial, current)
        }
        if (!hasEdits) return true

        // Modal dialogs can pump events. Never apply approval to a changed document or a replacement tab.
        val stamps = targets.associateWith { tabContexts.getValue(it).editor.editor.document.modificationStamp }
        if (!view.confirmDiscardFileCopies() || project.isDisposed) return false
        return stamps.all { (component, stamp) ->
            isOpen(component) && tabContexts.getValue(component).editor.editor.document.modificationStamp == stamp
        }
    }

    private fun removeTabs(targets: List<Component>) {
        isBulkClosingTabs = true
        try {
            for (component in targets) {
                disposeTabComponent(component)
                view.removeTab(component)
            }
        } finally {
            isBulkClosingTabs = false
        }
    }

    private fun resetAfterLastTabClosed() {
        tabCounter = 1
        addNewTabInternal(index = 0, shouldRequestFocus = false)
        onLastJsonTabClosedListener?.invoke()
    }

    fun renameTab(tabContentComponent: Component, newTitle: String) {
        val trimmedTitle = newTitle.trim()
        if (trimmedTitle.isEmpty()) return
        if (view.indexOfComponent(tabContentComponent) == -1) return

        view.setTabTitle(tabContentComponent, trimmedTitle)
        tabContexts[tabContentComponent]?.apply {
            panel.name = trimmedTitle
            hasAutomaticTitle = false
        }
    }

    fun duplicateTab(sourceComponent: Component) {
        launchOnEdt {
            val sourceContext = tabContexts[sourceComponent] ?: return@launchOnEdt
            val sourceIndex = view.indexOfComponent(sourceComponent)
            if (sourceIndex == -1) return@launchOnEdt

            val sourceTitle = view.getTabTitle(sourceComponent).orEmpty()
            val duplicateTitle = if (sourceContext.hasAutomaticTitle) null else buildDuplicateTitle(sourceTitle)
            addNewTabInternal(
                index = sourceIndex + 1,
                content = sourceContext.editor.getText(),
                fileExtension = sourceContext.fileExtension,
                customTitle = duplicateTitle,
                shouldRequestFocus = true,
            )
        }
    }

    private fun nextAutomaticTitle(): String {
        val existingTitles = tabContexts.values.map { it.panel.name }.toSet()
        var candidate: String
        do {
            candidate = "$TAB_TITLE_PREFIX${tabCounter++}"
        } while (candidate in existingTitles)
        return candidate
    }

    private fun buildDuplicateTitle(sourceTitle: String): String {
        val existingTitles = tabContexts.values.map { it.panel.name }.toSet()
        var copyNumber = 2
        var candidate = "$sourceTitle ($copyNumber)"
        while (candidate in existingTitles) {
            copyNumber += 1
            candidate = "$sourceTitle ($copyNumber)"
        }
        return candidate
    }

    private fun launchOnEdt(action: () -> Unit) {
        coroutineScope.launch {
            withContext(Dispatchers.EDT) {
                if (project.isDisposed) return@withContext
                action()
            }
        }
    }

    fun canCloseCurrentTab(): Boolean {
        val selectedComponent = view.selectedComponent ?: return false
        return getJsonTabCount() > 0 && !view.isPlusTabComponent(selectedComponent)
    }

    fun isPlusTabSelected(): Boolean = false

    fun closeCurrentTab(): Boolean {
        return closeTabAt(view.selectedIndex)
    }

    private fun closeTabAt(index: Int): Boolean {
        if (index < 0 || index >= view.tabCount) {
            return false
        }

        val component = view.getComponentAt(index) ?: return false
        if (!canDiscardTabs(listOf(component))) return false
        val selected = view.selectedComponent
        val currentIndex = view.indexOfComponent(component)
        disposeTabComponent(component)
        view.removeTab(component)

        if (view.tabCount == 0) {
            resetAfterLastTabClosed()
        } else if (selected != null && selected !== component && isOpen(selected)) {
            if (view.selectedComponent !== selected) view.selectedIndex = view.indexOfComponent(selected)
        } else {
            view.selectedIndex = (currentIndex - 1).coerceIn(0, view.tabCount - 1)
            getCurrentEditor()?.let(::requestFocusOnEditor)
        }

        return true
    }

    private fun requestFocusOnEditor(editor: JsonEditorView) {
        if (project.isDisposed) return
        ApplicationManager.getApplication().invokeLater({
            if (!project.isDisposed && getCurrentEditor() === editor) {
                editor.focusContent()
            }
        }, ModalityState.stateForComponent(view))
    }

    private fun disposeTabComponent(component: Component?) {
        if (component == null) return
        tabContexts.remove(component)?.let { Disposer.dispose(it.disposable) }
    }

    fun getJsonTabCount(): Int {
        var count = 0
        for (i in 0 until view.tabCount) {
            val component = view.getComponentAt(i)
            if (component != null && !view.isPlusTabComponent(component)) {
                count++
            }
        }
        return count
    }

    fun getCurrentFileExtension(): String? = view.selectedComponent?.let { tabContexts[it]?.fileExtension }

    fun getCurrentEditor(): JsonEditorView? {
        val currentSelectedComponent = view.selectedComponent
        if (currentSelectedComponent == null || view.isPlusTabComponent(currentSelectedComponent)) {
            return null
        }

        return tabContexts[currentSelectedComponent]?.editor
    }

    fun hasEditor(editor: JsonEditorView): Boolean = tabContexts.values.any { it.editor === editor }

    fun setOnTabSelectedListener(listener: (JsonEditorView?) -> Unit) {
        this.onTabSelectedListener = listener
    }

    fun setOnTabContentChangedListener(listener: (String) -> Unit) {
        this.onTabContentChangedListener = listener
    }

    fun setOnLastJsonTabClosedListener(listener: () -> Unit) {
        this.onLastJsonTabClosedListener = listener
    }

    fun getView(): JsonTabsView {
        return view
    }
}
