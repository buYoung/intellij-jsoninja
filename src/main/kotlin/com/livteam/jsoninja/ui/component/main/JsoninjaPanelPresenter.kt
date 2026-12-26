package com.livteam.jsoninja.ui.component.main

import com.fasterxml.jackson.core.JsonProcessingException
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.editor.Document
import java.util.WeakHashMap
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.ui.component.tab.JsonTabContextFactory
import com.livteam.jsoninja.ui.component.tab.JsonTabsPresenter
import com.livteam.jsoninja.ui.component.tab.JsonTabsView
import com.intellij.openapi.wm.ToolWindowManager
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsonHelperService
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.ui.component.editor.JsonEditorView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class JsoninjaPanelPresenter(
    private val project: Project,
    parentDisposable: Disposable,
    tabsView: JsonTabsView
) {
    private val tabsPresenter = JsonTabsPresenter(project, parentDisposable, tabsView)
    private val formatterService = project.getService(JsonFormatterService::class.java)
    private val helperService = project.getService(JsonHelperService::class.java)
    private val coroutineScope: CoroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
    private val textProcessingJobs = WeakHashMap<Document, Job>()
    private val generationRequests = WeakHashMap<Document, Any>()

    class GenerationTarget internal constructor(
        internal val editor: JsonEditorView,
        internal val document: Document,
        internal val modificationStamp: Long,
        internal val request: Any,
    )

    init {
        Disposer.register(parentDisposable) {
            textProcessingJobs.clear()
            coroutineScope.cancel()
            generationRequests.clear()
        }

        tabsPresenter.setOnLastJsonTabClosedListener {
            ToolWindowManager.getInstance(project).getToolWindow("JSONinja")?.hide()
        }
    }

    fun initialize() {
        tabsPresenter.setupInitialTabs()
    }

    fun getCurrentEditor(): JsonEditorView? = tabsPresenter.getCurrentEditor()

    fun getTabsPresenter(): JsonTabsPresenter = tabsPresenter

    fun getProject(): Project = project

    fun addNewTab(
        content: String = "",
        fileExtension: String? = null,
        title: String? = null,
        tooltip: String? = null,
    ) {
        tabsPresenter.addNewTabFromPlusTab(
            content = content,
            fileExtension = fileExtension,
            title = title,
            tooltip = tooltip,
        )
    }

    fun setJsonFormatState(state: JsonFormatState) {
        helperService.setJsonFormatState(state)
    }

    fun getJsonFormatState(): JsonFormatState = helperService.getJsonFormatState()

    fun formatJson(formatState: JsonFormatState? = null) {
        val state = formatState ?: getJsonFormatState()
        processCurrentEditorTextAsync(requiresJsonValidation = true) { jsonText ->
            formatterService.formatJson(jsonText, state)
        }
    }

    fun escapeJson() {
        processCurrentEditorTextAsync { jsonText -> formatterService.escapeJson(jsonText) }
    }

    fun unescapeJson() {
        processCurrentEditorTextAsync { jsonText -> formatterService.unescapeJson(jsonText) }
    }

    fun setRandomJsonData(data: String, skipFormatting: Boolean = false) {
        val target = captureGenerationTarget() ?: return
        setRandomJsonData(data, target, skipFormatting)
    }

    fun captureGenerationTarget(): GenerationTarget? {
        val editor = getCurrentEditor() ?: return null
        val document = editor.editor.document
        val request = Any()
        generationRequests[document] = request
        return GenerationTarget(editor, document, document.modificationStamp, request)
    }

    fun isGenerationTargetCurrent(target: GenerationTarget): Boolean =
        !project.isDisposed && tabsPresenter.hasEditor(target.editor) &&
            generationRequests[target.document] === target.request &&
            target.editor.editor.document === target.document &&
            target.document.modificationStamp == target.modificationStamp

    fun setRandomJsonData(data: String, target: GenerationTarget, skipFormatting: Boolean = false): Boolean {
        if (!isGenerationTargetCurrent(target)) return false

        val processedJson = if (skipFormatting) {
            data
        } else {
            formatterService.formatJson(data, getJsonFormatState())
        }

        if (!isGenerationTargetCurrent(target)) return false
        generationRequests.remove(target.document)
        textProcessingJobs.remove(target.document)?.cancel()
        target.editor.setText(processedJson)
        JsonTabContextFactory.clearFilterAfterGeneration(target.editor)
        return true
    }

    private fun processCurrentEditorTextAsync(
        requiresJsonValidation: Boolean = false,
        processor: (String) -> String,
    ) {
        val currentEditor = getCurrentEditor() ?: return
        val document = currentEditor.editor.document
        val documentModificationStamp = document.modificationStamp
        val snapshot = document.immutableCharSequence
        textProcessingJobs.remove(document)?.cancel()
        if (snapshot.isEmpty()) return

        textProcessingJobs[document] = coroutineScope.launch(Dispatchers.EDT) {
            try {
                val outcome = withContext(Dispatchers.Default) {
                    val jsonText = snapshot.toString()
                    if (jsonText.isBlank()) return@withContext null
                    val processedJson = processor(jsonText)
                    val invalidJsonMessage = if (requiresJsonValidation && processedJson == jsonText) {
                        resolveInvalidJsonMessage(jsonText)
                    } else {
                        null
                    }
                    TextProcessOutcome(processedJson.takeIf { it != jsonText }, invalidJsonMessage)
                } ?: return@launch

                if (project.isDisposed || !tabsPresenter.hasEditor(currentEditor)) return@launch
                if (currentEditor.editor.document !== document || document.modificationStamp != documentModificationStamp) {
                    return@launch
                }
                if (outcome.invalidJsonMessage != null) {
                    currentEditor.showErrorHint(outcome.invalidJsonMessage)
                } else {
                    outcome.processedJson?.let(currentEditor::setText)
                }
            } finally {
                textProcessingJobs.remove(document, coroutineContext.job)
            }
        }
    }

    private fun resolveInvalidJsonMessage(jsonText: String): String? {
        if (formatterService.isValidJson(jsonText)) {
            return null
        }

        val unescapedJson = formatterService.fullyUnescapeJson(jsonText)
        if (unescapedJson != jsonText && formatterService.isValidJson(unescapedJson)) {
            return null
        }

        val parseLocation = try {
            service<JsonObjectMapperService>().readTreeFast(jsonText)
            null
        } catch (exception: JsonProcessingException) {
            exception.location
        } catch (_: Exception) {
            null
        }

        return if (parseLocation != null && parseLocation.lineNr > 0 && parseLocation.columnNr > 0) {
            LocalizationBundle.message(
                "editor.action.error.invalid.json.with.location",
                parseLocation.lineNr,
                parseLocation.columnNr,
            )
        } else {
            LocalizationBundle.message("editor.action.error.invalid.json.document")
        }
    }

    private data class TextProcessOutcome(
        val processedJson: String?,
        val invalidJsonMessage: String?,
    )
}
