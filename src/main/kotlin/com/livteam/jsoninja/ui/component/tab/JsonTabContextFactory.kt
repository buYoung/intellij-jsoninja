package com.livteam.jsoninja.ui.component.tab

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.EditorNotificationPanel
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsonHelperService
import com.livteam.jsoninja.ui.component.editor.JsonEditorView
import com.livteam.jsoninja.ui.component.jsonQuery.JsonQueryPresenter
import com.livteam.jsoninja.ui.component.model.JsonQueryUiState
import com.livteam.jsoninja.ui.component.model.TabUiState
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

class JsonTabContextFactory(
    private val project: Project,
    private val parentDisposable: Disposable,
    private val formatterService: JsonFormatterService,
    private val helperService: JsonHelperService,
    private val onOpenInNewTabRequested: ((String) -> Unit)? = null,
) {
    companion object {
        internal fun clearFilterAfterGeneration(editor: JsonEditorView) {
            (editor.getClientProperty(JsonQueryPresenter::class.java) as? JsonQueryPresenter)?.applyFilteredResult()
        }
    }

    fun create(
        title: String,
        content: String,
        fileExtension: String?,
        onTabContentChangedListener: ((String) -> Unit)?
    ): TabUiState {
        val model = JsonQueryUiState()
        val editor = createEditor(fileExtension, onTabContentChangedListener)

        if (content.isNotEmpty()) {
            editor.setText(content)
        }

        val tabContentPanel = JPanel(BorderLayout(0, 0)).apply {
            name = title
        }

        val tabDisposable = Disposer.newDisposable("JsonHelperTab-$title")
        Disposer.register(parentDisposable, tabDisposable)
        Disposer.register(tabDisposable, editor)

        val jsonQueryPresenter = JsonQueryPresenter(project, model, formatterService, helperService) {
            editor.editor.document
        }
        editor.putClientProperty(JsonQueryPresenter::class.java, jsonQueryPresenter)
        Disposer.register(tabDisposable) { editor.putClientProperty(JsonQueryPresenter::class.java, null) }
        Disposer.register(tabDisposable, jsonQueryPresenter)
        val modeToolbar = createModeAndTreeToolbar(editor, tabContentPanel)
        jsonQueryPresenter.setToolbar(modeToolbar.component)
        val treeSearch by lazy {
            editor.treeSearch.also { it.installShortcuts(tabContentPanel, tabDisposable, jsonQueryPresenter::showTreeFind) }
        }
        editor.setOnDisplayModeChangedListener { treeMode ->
            jsonQueryPresenter.setTreeSearch(if (treeMode) treeSearch else null)
            modeToolbar.updateActionsAsync()
        }
        registerToggleDisplayModeShortcut(editor, tabContentPanel, tabDisposable)

        val headerBar = jsonQueryPresenter.getComponent().apply {
            border = JBUI.Borders.emptyTop(3)
        }
        val filterBanner = createFilterBanner(jsonQueryPresenter, editor)
        val topContainer = JPanel(BorderLayout(0, 0)).apply {
            add(headerBar, BorderLayout.CENTER)
            add(filterBanner, BorderLayout.SOUTH)
        }

        tabContentPanel.add(topContainer, BorderLayout.NORTH)
        tabContentPanel.add(editor, BorderLayout.CENTER)

        setupQueryPresenter(jsonQueryPresenter, editor, filterBanner, topContainer, tabDisposable)

        return TabUiState(
            panel = tabContentPanel,
            editor = editor,
            queryPresenter = jsonQueryPresenter,
            disposable = tabDisposable
        )
    }

    private fun createModeAndTreeToolbar(
        editor: JsonEditorView,
        targetComponent: JComponent,
    ): ActionToolbar {
        val actionGroup = DefaultActionGroup().apply {
            add(object : DumbAwareAction(
                LocalizationBundle.messagePointer("tree.action.expand.all"),
                LocalizationBundle.messagePointer("tree.action.expand.all"),
                AllIcons.Actions.Expandall,
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    editor.expandAllTreeNodes()
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabledAndVisible = editor.isTreeMode()
                }

                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })

            add(object : DumbAwareAction(
                LocalizationBundle.messagePointer("tree.action.collapse.all"),
                LocalizationBundle.messagePointer("tree.action.collapse.all"),
                AllIcons.Actions.Collapseall,
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    editor.collapseAllTreeNodes()
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabledAndVisible = editor.isTreeMode()
                }

                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })

            addSeparator()

            add(object : DumbAwareToggleAction(
                LocalizationBundle.messagePointer("editor.mode.text"),
                LocalizationBundle.messagePointer("editor.mode.toggle.tooltip"),
                null,
            ) {
                init {
                    templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
                }

                override fun isSelected(e: AnActionEvent): Boolean = editor.isTextMode()

                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state && !editor.isTextMode()) {
                        editor.switchToTextMode()
                    }
                }

                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })

            add(object : DumbAwareToggleAction(
                LocalizationBundle.messagePointer("editor.mode.tree"),
                LocalizationBundle.messagePointer("editor.mode.toggle.tooltip"),
                null,
            ) {
                init {
                    templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
                }

                override fun isSelected(e: AnActionEvent): Boolean = editor.isTreeMode()

                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state && !editor.isTreeMode()) {
                        editor.switchToTreeMode()
                    }
                }

                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
        }

        return ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLBAR, actionGroup, true)
            .apply {
                this.targetComponent = targetComponent
                setReservePlaceAutoPopupIcon(false)
            }
    }

    private fun registerToggleDisplayModeShortcut(
        editor: JsonEditorView,
        tabContentPanel: JComponent,
        tabDisposable: Disposable,
    ) {
        val shortcut = CustomShortcutSet.fromString(
            if (SystemInfo.isMac) "control shift T" else "alt shift T",
        )
        val toggleAction = object : DumbAwareAction(
            LocalizationBundle.messagePointer("editor.mode.toggle.tooltip"),
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                editor.toggleDisplayMode()
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        }
        toggleAction.registerCustomShortcutSet(shortcut, tabContentPanel, tabDisposable)
    }

    private fun createFilterBanner(
        jsonQueryPresenter: JsonQueryPresenter,
        editor: JsonEditorView,
    ): EditorNotificationPanel {
        return EditorNotificationPanel(EditorNotificationPanel.Status.Info).apply {
            isVisible = false
            noIcon()
            text = LocalizationBundle.message("query.filtered.status")
            createActionLabel(LocalizationBundle.message("query.filtered.restore")) {
                jsonQueryPresenter.restoreOriginalJson()
            }
            if (onOpenInNewTabRequested != null) {
                createActionLabel(LocalizationBundle.message("query.filtered.open.tab")) {
                    onOpenInNewTabRequested.invoke(editor.getText())
                }
            }
            createActionLabel(LocalizationBundle.message("query.filtered.apply")) {
                jsonQueryPresenter.applyFilteredResult()
                editor.focusContent()
            }
        }
    }

    private fun createEditor(
        fileExtension: String? = null,
        onTabContentChangedListener: ((String) -> Unit)?
    ): JsonEditorView {
        return JsonEditorView(project, fileExtension).apply {
            if (onTabContentChangedListener != null) {
                setOnContentChangeCallback(onTabContentChangedListener)
            }
        }
    }

    private fun setupQueryPresenter(
        jsonQueryPresenter: JsonQueryPresenter,
        editor: JsonEditorView,
        filterBanner: EditorNotificationPanel,
        topContainer: JPanel,
        tabDisposable: Disposable,
    ) {
        var isApplyingQueryResult = false

        fun updateFilterBanner(activeQuery: String?) {
            filterBanner.toolTipText = activeQuery?.let { LocalizationBundle.message("query.filtered.banner", it) }
            filterBanner.isVisible = !activeQuery.isNullOrBlank()
            topContainer.revalidate()
            topContainer.repaint()
        }

        editor.editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                // Edits to a filtered result invalidate in-flight work, not the saved original.
                if (!isApplyingQueryResult) jsonQueryPresenter.onDocumentChanged()
            }
        }, tabDisposable)

        jsonQueryPresenter.setOnDisplayJsonCallback { json ->
            isApplyingQueryResult = true
            try {
                editor.setText(json)
            } finally {
                isApplyingQueryResult = false
            }
        }
        jsonQueryPresenter.setOnFilterChangedCallback(::updateFilterBanner)
        jsonQueryPresenter.setOnFocusEditorRequested {
            editor.focusContent()
        }
    }
}
