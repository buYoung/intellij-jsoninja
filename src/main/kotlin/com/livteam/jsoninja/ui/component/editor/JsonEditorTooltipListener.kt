package com.livteam.jsoninja.ui.component.editor

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.hint.HintManagerImpl
import com.intellij.codeInsight.hint.HintUtil
import com.intellij.json.psi.JsonFile
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.ui.LightweightHint
import com.intellij.util.ui.UIUtil
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.utils.JsonPathHelper
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.lang.ref.WeakReference
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlinx.coroutines.*

class JsonEditorTooltipListener(
    private val project: Project,
    private val editorContainer: JComponent,
    parentDisposable: Disposable
) : EditorMouseMotionListener {

    companion object {
        private const val HINT_DELAY_MS = 200
    }

    private val settings: JsoninjaSettingsState
        get() = JsoninjaSettingsState.getInstance(project)
    private var tooltipJob: Job? = null
    @Volatile
    private var pendingTooltip: PendingTooltip? = null
    private var activeHint: LightweightHint? = null
    private var lastTooltipEditor: WeakReference<EditorEx>? = null

    private val modifierRelease = KeyEventDispatcher { event ->
        if (event.id == KeyEvent.KEY_RELEASED &&
            (event.keyCode == KeyEvent.VK_CONTROL || event.keyCode == KeyEvent.VK_META)
        ) cancelPending()
        false
    }

    init {
        Disposer.register(parentDisposable) { cancelPending() }
    }

    override fun mouseMoved(e: EditorMouseEvent) {
        if (project.isDisposed || e.editor.isDisposed || e.editor.project != project) return

        if (!UIUtil.isControlKeyDown(e.mouseEvent)) {
            cancelPending()
            return
        }

        val editorEx = e.editor as? EditorEx ?: return
        if (!SwingUtilities.isDescendingFrom(editorEx.component, editorContainer)) {
            cancelPending()
            return
        }

        val document = editorEx.document
        val offset = e.offset
        if (offset !in 0 until document.textLength) {
            cancelPending()
            return
        }
        val expectedModificationStamp = document.modificationStamp
        val currentPending = pendingTooltip
        if (currentPending != null &&
            currentPending.offset == offset &&
            currentPending.modificationStamp == expectedModificationStamp
        ) {
            return
        }

        cancelPending()

        val pending = PendingTooltip(offset, expectedModificationStamp)
        pendingTooltip = pending
        // A modifier may be released without a subsequent mouse event or editor focus.
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(modifierRelease)

        tooltipJob = project.service<JsoninjaCoroutineScopeService>().launch {
            delay(HINT_DELAY_MS.toLong())
            if (pendingTooltip !== pending) return@launch

            val result = try {
                readAction {
                    if (project.isDisposed || editorEx.isDisposed) return@readAction null
                    if (document.modificationStamp != expectedModificationStamp) return@readAction null
                    val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(document) as? JsonFile
                        ?: return@readAction null
                    val queryType = JsonQueryType.fromString(settings.jsonQueryType)
                    val path = JsonPathHelper.getPathAtOffset(psiFile, document, offset, queryType)
                        ?: return@readAction null

                    val label = when (queryType) {
                        JsonQueryType.JMESPATH -> "JMESPath"
                        JsonQueryType.JAYWAY_JSONPATH -> "Jayway JsonPath"
                        JsonQueryType.JACKSON_JQ -> "jq"
                    }

                    TooltipResult(
                        text = "<html>$label: <b>${StringUtil.escapeXmlEntities(path.path)}</b></html>",
                        isTemplatePlaceholder = path.isInsidePlaceholder
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (_: Exception) {
                null
            }

            if (project.isDisposed || editorEx.isDisposed) return@launch

            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (pendingTooltip !== pending ||
                    project.isDisposed ||
                    editorEx.isDisposed ||
                    document.modificationStamp != expectedModificationStamp
                ) {
                    return@withContext
                }
                if (result != null) {
                    lastTooltipEditor = WeakReference(editorEx)
                    if (result.isTemplatePlaceholder) {
                        editorEx.contentComponent.toolTipText = null
                        showTemplateHint(editorEx, result.text, offset)
                    } else {
                        editorEx.contentComponent.toolTipText = result.text
                    }
                } else {
                    editorEx.contentComponent.toolTipText = null
                    lastTooltipEditor = null
                }
            }
        }
    }

    private fun showTemplateHint(editor: EditorEx, text: String, offset: Int) {
        activeHint?.hide()
        activeHint = null

        val label = HintUtil.createInformationLabel(text)
        val hint = LightweightHint(label)
        activeHint = hint

        val logicalPos = editor.offsetToLogicalPosition(offset)
        val point = HintManagerImpl.getHintPosition(hint, editor, logicalPos, HintManager.UNDER)

        val flags = HintManager.HIDE_BY_ANY_KEY or
            HintManager.HIDE_BY_TEXT_CHANGE or
            HintManager.HIDE_BY_SCROLLING or
            HintManager.HIDE_BY_OTHER_HINT
        HintManagerImpl.getInstanceImpl().showEditorHint(
            hint, editor, point, flags, 0, false
        )
    }

    private fun cancelPending() {
        if (pendingTooltip == null) return
        pendingTooltip = null
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(modifierRelease)
        lastTooltipEditor?.get()?.takeUnless { it.isDisposed }?.contentComponent?.toolTipText = null
        lastTooltipEditor = null
        tooltipJob?.cancel()
        tooltipJob = null
        activeHint?.hide()
        activeHint = null
    }

    private data class TooltipResult(
        val text: String,
        val isTemplatePlaceholder: Boolean
    )

    private data class PendingTooltip(
        val offset: Int,
        val modificationStamp: Long
    )
}
