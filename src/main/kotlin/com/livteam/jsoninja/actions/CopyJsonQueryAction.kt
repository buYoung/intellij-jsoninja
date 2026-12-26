package com.livteam.jsoninja.actions

import com.intellij.codeInsight.hint.HintManager
import com.intellij.json.psi.JsonFile
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.psi.PsiDocumentManager
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.utils.ClipboardCopyRequest
import com.livteam.jsoninja.utils.JsonPathHelper
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CopyJsonQueryAction : BaseCopyJsonQueryAction(wildcardArrays = false)

abstract class BaseCopyJsonQueryAction(private val wildcardArrays: Boolean) : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val (editor, file, offset, queryType) = target(e) ?: return
        val project = file.project
        val document = editor.document
        val stamp = document.modificationStamp
        val request = ClipboardCopyRequest()
        val clipboard = CopyPasteManager.getInstance()
        val scope = project.service<JsoninjaCoroutineScopeService>()
        val job = scope.launch {
            val path = constrainedReadAction(ReadConstraint.withDocumentsCommitted(project)) {
                if (!file.isValid || document.modificationStamp != stamp || !request.isCurrent) {
                    return@constrainedReadAction null
                }
                JsonPathHelper.getPathAtOffset(file, document, offset, queryType, wildcardArrays)?.path
            }
            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (project.isDisposed || editor.isDisposed || document.modificationStamp != stamp ||
                    !request.isCurrent
                ) return@withContext
                if (path != null) {
                    clipboard.setContents(StringSelection(path))
                    HintManager.getInstance().showInformationHint(
                        editor,
                        LocalizationBundle.message("action.copy.json.query.copied", path),
                    )
                } else if (!wildcardArrays) {
                    HintManager.getInstance().showErrorHint(
                        editor,
                        "JSONinja: ${LocalizationBundle.message("action.copy.json.query.unavailable")}",
                    )
                }
            }
        }
        request.track(job)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = false
        val (editor, file, offset, queryType) = target(e) ?: return
        if (wildcardArrays && JsonPathHelper.getPathAtOffset(file, editor.document, offset, queryType, true) == null) {
            return
        }
        val engineLabel = when (queryType) {
            JsonQueryType.JAYWAY_JSONPATH -> LocalizationBundle.message("query.engine.jsonpath")
            JsonQueryType.JMESPATH -> LocalizationBundle.message("query.engine.jmespath")
            JsonQueryType.JACKSON_JQ -> LocalizationBundle.message("query.engine.jq")
        }
        val key = if (wildcardArrays) "action.copy.json.array.query.by.type" else "action.copy.json.query.by.type"
        e.presentation.text = LocalizationBundle.message(key, engineLabel)
        e.presentation.isVisible = true
        e.presentation.isEnabled = wildcardArrays || file.findElementAt(offset) != null
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun target(e: AnActionEvent): CopyTarget? {
        val project = e.project ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        if (project.isDisposed || editor.isDisposed) return null
        val file = PsiDocumentManager.getInstance(project).getPsiFile(editor.document) as? JsonFile ?: return null
        val caret = e.getData(CommonDataKeys.CARET) ?: editor.caretModel.currentCaret
        if (!caret.isValid || caret.editor !== editor) return null
        val queryType = JsonQueryType.fromString(JsoninjaSettingsState.getInstance(project).jsonQueryType)
        return CopyTarget(editor, file, caret.offset, queryType)
    }

    private data class CopyTarget(val editor: Editor, val file: JsonFile, val offset: Int, val queryType: JsonQueryType)
}
