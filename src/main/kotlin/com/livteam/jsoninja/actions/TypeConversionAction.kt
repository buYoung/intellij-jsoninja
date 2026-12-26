package com.livteam.jsoninja.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.icons.JsoninjaIcons
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.dialog.LargeFileWarningDialog
import com.livteam.jsoninja.ui.dialog.convertType.ConvertTypeDialog
import com.livteam.jsoninja.ui.dialog.convertType.ConvertTypeInputSeedResolver
import com.livteam.jsoninja.utils.ConvertResultUtils
import com.livteam.jsoninja.utils.utf8SizeBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

open class TypeConversionAction(
    actionTextKey: String = "action.type.conversion.text",
    actionDescriptionKey: String = "action.type.conversion.description",
    private val forcedTabIndex: Int? = null,
) : DumbAwareAction(
    LocalizationBundle.messagePointer(actionTextKey),
    LocalizationBundle.messagePointer(actionDescriptionKey),
    when (forcedTabIndex) {
        0 -> JsoninjaIcons.JsonToTypeIconV3
        1 -> JsoninjaIcons.TypeToJsonIconV3
        else -> JsoninjaIcons.ConvertTypeIconV3
    },
) {
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val panel = JsonHelperActionUtils.getPanel(event)
        val panelEditor = panel?.presenter?.getCurrentEditor()
        if (panel != null && panelEditor == null) return
        val editor = if (panelEditor != null) {
            panelEditor.editor.editor?.takeIf { panelEditor.isTextMode() }
        } else {
            event.getData(CommonDataKeys.EDITOR)
        }
        if (editor?.isDisposed == true) return
        val document = editor?.document ?: panelEditor?.editor?.document ?: return
        val stamp = document.modificationStamp
        val target = editor?.let { ConvertResultUtils.EditorTarget(it) }
        val caret = editor?.caretModel?.primaryCaret
        val snapshot = document.immutableCharSequence
        val seed = if (caret != null && caret.hasSelection()) {
            snapshot.subSequence(caret.selectionStart, caret.selectionEnd)
        } else {
            snapshot
        }
        val extension = if (panel != null) {
            panel.presenter.getTabsPresenter().getCurrentFileExtension() ?: "json5"
        } else {
            FileDocumentManager.getInstance().getFile(document)?.extension
                ?: event.getData(CommonDataKeys.VIRTUAL_FILE)?.extension
        }
        fun isCurrent(): Boolean = !project.isDisposed && document.modificationStamp == stamp &&
            target?.isCurrent() != false && (panel == null || (!panel.isDisposed && panel.presenter.getCurrentEditor() === panelEditor))

        val settings = JsoninjaSettingsState.getInstance(project)
        // A UTF-16 code unit needs at most three UTF-8 bytes, including surrogate pairs.
        val checkSize = settings.showLargeFileWarning && seed.length * 3L >= settings.largeFileThresholdMB * 1024L * 1024L
        project.service<JsoninjaCoroutineScopeService>().launch {
            if (checkSize) {
                val size = withContext(Dispatchers.Default) { utf8SizeBytes(seed) }
                val proceed = withContext(Dispatchers.EDT) {
                    isCurrent() && LargeFileWarningDialog.showWarningIfNeeded(
                        project = project,
                        fileSizeBytes = size,
                        messageKey = "warning.large.file.convert.message",
                    )
                }
                if (!proceed) return@launch
            }
            val resolution = withContext(Dispatchers.Default) {
                ConvertTypeInputSeedResolver(service<JsonObjectMapperService>())
                    .resolve(seed.toString(), extension, forcedTabIndex)
            }
            withContext(Dispatchers.EDT) {
                if (!isCurrent()) return@withContext
                ConvertTypeDialog(project, resolution, panel, target, extension).show()
            }
        }
    }

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = hasAvailableSource(event)
        event.presentation.icon = when (forcedTabIndex) {
            0 -> JsoninjaIcons.getJsonToTypeIcon(event.project)
            1 -> JsoninjaIcons.getTypeToJsonIcon(event.project)
            else -> JsoninjaIcons.getConvertTypeIcon(event.project)
        }
    }

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.EDT
    }

    private fun hasAvailableSource(event: AnActionEvent): Boolean {
        if (event.project == null) return false
        if (event.getData(CommonDataKeys.EDITOR) != null) return true
        val panelPresenter = JsonHelperActionUtils.getPanel(event)?.presenter ?: return false
        return panelPresenter.getCurrentEditor() != null
    }
}
