package com.livteam.jsoninja.ui.component.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.LocalizationBundle
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.tree.TreePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class JsonTreeSearch(
    private val tree: JTree,
    private val scope: CoroutineScope,
    private val isCurrent: () -> Boolean,
) {
    private companion object {
        const val SEARCH_DELAY_MS = 120L
    }

    val field = SearchTextField(false)
    private val counter = JBLabel()
    private val previous = navigationButton(AllIcons.Actions.PreviousOccurence, "tree.find.previous", -1)
    private val next = navigationButton(AllIcons.Actions.NextOccurence, "tree.find.next", 1)
    val navigation = JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
        add(counter)
        add(previous)
        add(next)
        isVisible = false
    }

    private var job: Job? = null
    private var active = false
    private var matches = emptyList<JsonTreeMatch>()
    private var position = 0
    private val opened = mutableListOf<TreePath>()
    var highlight: String = ""
        private set

    init {
        val placeholder = LocalizationBundle.message("tree.find.placeholder")
        field.textEditor.emptyText.text = placeholder
        field.textEditor.accessibleContext.accessibleName = placeholder
        field.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refresh()
        })
        field.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> move(if (e.isShiftDown) -1 else 1)
                    KeyEvent.VK_UP -> move(-1)
                    KeyEvent.VK_DOWN -> move(1)
                    KeyEvent.VK_ESCAPE -> {
                        field.text = ""
                        tree.requestFocusInWindow()
                    }
                    else -> return
                }
                e.consume()
            }
        })
    }

    fun installShortcuts(tab: JComponent, parent: Disposable, showFind: () -> Unit) {
        fun focus() {
            showFind()
            field.textEditor.requestFocusInWindow()
            field.textEditor.selectAll()
        }
        fun bind(actionId: String, available: () -> Boolean, perform: () -> Unit) {
            val shortcuts = ActionManager.getInstance().getAction(actionId)?.shortcutSet ?: return
            val action = object : DumbAwareAction() {
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = tree.isShowing && available()
                }

                override fun actionPerformed(e: AnActionEvent) = perform()
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }
            action.registerCustomShortcutSet(shortcuts, tab, parent)
        }
        bind(IdeActions.ACTION_FIND, { true }, ::focus)
        bind(IdeActions.ACTION_FIND_NEXT, { matches.isNotEmpty() }) { move(1) }
        bind(IdeActions.ACTION_FIND_PREVIOUS, { matches.isNotEmpty() }) { move(-1) }
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyTyped(e: KeyEvent) {
                if (e.isConsumed || e.isControlDown || e.isMetaDown || e.isAltDown ||
                    e.keyChar == KeyEvent.CHAR_UNDEFINED || e.keyChar.isISOControl()
                ) return
                e.consume()
                focus()
                field.textEditor.replaceSelection(e.keyChar.toString())
            }
        })
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        refresh()
    }

    private fun refresh() {
        job?.cancel()
        matches = emptyList()
        position = 0
        highlight = ""
        navigation.isVisible = false
        tree.repaint()
        val model = tree.model as? JsonEditorTreeModel ?: return
        val term = field.text
        if (!active || term.isEmpty() || !isCurrent()) return
        job = scope.launch(Dispatchers.Default) {
            delay(SEARCH_DELAY_MS)
            val results = model.findRows(term) { ensureActive() }
            withContext(Dispatchers.EDT) {
                ensureActive()
                if (!active || model !== tree.model || !isCurrent() || term != field.text) return@withContext
                matches = results
                previous.isVisible = results.size > 1
                next.isVisible = results.size > 1
                if (results.isEmpty()) {
                    tree.clearSelection()
                    counter.text = LocalizationBundle.message("query.error.no.matches")
                } else {
                    highlight = term
                    move(0)
                }
                navigation.isVisible = true
                tree.repaint()
            }
        }
    }

    fun modelChanged() {
        opened.clear()
        refresh()
    }

    private fun move(delta: Int) {
        val model = tree.model as? JsonEditorTreeModel ?: return
        if (matches.isEmpty() || !isCurrent()) return
        position = Math.floorMod(position + delta, matches.size)
        counter.text = "${position + 1}/${matches.size}"
        val path = matches[position].resolve(model)
        // Leave manually opened branches alone when jumping between pages.
        opened.removeAll { branch ->
            if (tree.isExpanded(branch) && branch.isDescendant(path)) return@removeAll false
            tree.collapsePath(branch)
            true
        }
        var ancestor = path.parentPath
        while (ancestor != null && !tree.isExpanded(ancestor)) {
            opened.add(ancestor)
            ancestor = ancestor.parentPath
        }
        tree.selectionPath = path
        tree.scrollPathToVisible(path)
    }

    private fun navigationButton(icon: Icon, key: String, delta: Int) = JButton(icon).apply {
        toolTipText = LocalizationBundle.message(key)
        accessibleContext.accessibleName = toolTipText
        isContentAreaFilled = false
        border = JBUI.Borders.empty()
        preferredSize = JBUI.size(26, 26)
        addActionListener {
            move(delta)
            field.textEditor.requestFocusInWindow()
        }
    }
}
