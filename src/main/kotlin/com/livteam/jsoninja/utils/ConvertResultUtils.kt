package com.livteam.jsoninja.utils

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.awt.RelativePoint
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.ui.component.main.JsoninjaPanelPresenter
import com.livteam.jsoninja.ui.component.main.JsoninjaPanelView
import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.util.concurrent.CancellationException
import javax.swing.JComponent
import javax.swing.RootPaneContainer

object ConvertResultUtils {
    private const val TOOL_WINDOW_ID = "JSONinja"

    fun copyToClipboard(text: String, project: Project?): Boolean {
        val copied = tryDestination {
            val clipboard = CopyPasteManager.getInstance()
            clipboard.setContents(StringSelection(text))
            clipboard.getContents<String>(DataFlavor.stringFlavor) == text
        }
        if (copied) {
            showBalloon(project, LocalizationBundle.message("notification.convert.copied"), MessageType.INFO)
        } else {
            showBalloon(project, LocalizationBundle.message("notification.convert.copy.failed"), MessageType.ERROR)
        }
        return copied
    }

    fun insertToNewTab(text: String, panel: JsoninjaPanelPresenter, fileExtension: String? = null): Boolean {
        val project = panel.getProject()
        if (project.isDisposed) return false
        val inserted = tryDestination {
            val previous = panel.getCurrentEditor()
            panel.addNewTab(content = text, fileExtension = fileExtension)
            val current = panel.getCurrentEditor()
            current != null && current !== previous && current.editor.document.immutableCharSequence.contentEquals(text)
        }
        if (inserted) {
            showBalloon(project, LocalizationBundle.message("notification.convert.inserted"), MessageType.INFO)
        }
        return inserted
    }

    fun hasToolWindow(project: Project): Boolean {
        return !project.isDisposed && ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) != null
    }

    fun insertToNewTabInToolWindow(text: String, project: Project, fileExtension: String?): Boolean {
        if (project.isDisposed) return false
        return tryDestination {
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return false
            if (toolWindow.isDisposed || !toolWindow.isAvailable) return false
            // Accessing the content manager initializes the factory synchronously, even in a modal dialog.
            toolWindow.show()
            val contents = toolWindow.contentManager
            val panelView = findPanelView(contents.selectedContent?.component)
                ?: contents.contents.firstNotNullOfOrNull { findPanelView(it.component) }
                ?: return false
            !panelView.isDisposed && insertToNewTab(text, panelView.presenter, fileExtension)
        }
    }

    private fun findPanelView(component: Component?): JsoninjaPanelView? {
        if (component == null) return null
        if (component is JsoninjaPanelView) return component
        if (component !is Container) return null
        for (child in component.components) {
            findPanelView(child)?.let { return it }
        }
        return null
    }

    class EditorTarget(val editor: Editor) {
        private val document = editor.document
        private val stamp = document.modificationStamp
        private val caret = editor.caretModel.primaryCaret
        private val offset = caret.offset
        private val start = caret.selectionStart
        private val end = caret.selectionEnd

        fun isCurrent(): Boolean = !editor.isDisposed && editor.document === document &&
            document.modificationStamp == stamp && editor.caretModel.primaryCaret === caret && caret.isValid &&
            caret.offset == offset && caret.selectionStart == start && caret.selectionEnd == end

        fun canInsert(): Boolean = isCurrent() && !editor.isViewer && document.isWritable

        internal fun insert(text: String): Boolean {
            if (!canInsert()) return false
            // Without a selection both offsets are the original caret position.
            document.replaceString(start, end, text)
            caret.removeSelection()
            caret.moveToOffset(start + text.length)
            return true
        }
    }

    fun insertToEditor(text: String, project: Project, target: EditorTarget): Boolean {
        if (project.isDisposed || !target.canInsert()) return false
        val inserted = tryDestination {
            var applied = false
            WriteCommandAction.runWriteCommandAction(project) {
                applied = target.insert(text)
            }
            applied
        }
        if (inserted) {
            showBalloon(project, LocalizationBundle.message("notification.convert.inserted.editor"), MessageType.INFO)
        }
        return inserted
    }

    private inline fun tryDestination(action: () -> Boolean): Boolean = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cancelled: ProcessCanceledException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun showBalloon(project: Project?, message: String, messageType: MessageType) {
        val rootPane = resolveRootPane(project)?.takeIf { it.isShowing } ?: return
        JBPopupFactory.getInstance()
            .createHtmlTextBalloonBuilder(message, messageType, null)
            .setFadeoutTime(1800)
            .createBalloon()
            .show(RelativePoint.getNorthEastOf(rootPane), Balloon.Position.below)
    }

    private fun resolveRootPane(project: Project?): JComponent? {
        val projectComponent = project?.let { WindowManager.getInstance().getIdeFrame(it)?.component }
        if (projectComponent != null) {
            return projectComponent.rootPane ?: projectComponent
        }
        val activeWindow = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        return (activeWindow as? RootPaneContainer)?.rootPane
    }
}
