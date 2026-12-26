package com.livteam.jsoninja.ui.component.jsonQuery

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsonHelperService
import com.livteam.jsoninja.services.JsonQueryService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.services.QueryOutcome
import com.livteam.jsoninja.settings.JsoninjaSettingsListener
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.component.editor.JsonTreeSearch
import com.livteam.jsoninja.ui.component.model.JsonQueryUiState
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.KeyEvent.VK_ENTER
import java.awt.event.KeyEvent.VK_ESCAPE
import javax.swing.JComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class JsonQueryPresenter(
    private val project: Project,
    private val model: JsonQueryUiState,
    private val formatterService: JsonFormatterService,
    private val helperService: JsonHelperService,
    private val currentDocument: () -> Document,
) : Disposable {
    private val view = JsonQueryView(this)
    private val jsonQueryService = project.service<JsonQueryService>()
    private val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
    private var searchJob: Job? = null
    private var queryType = JsonQueryType.fromString(JsoninjaSettingsState.getInstance(project).jsonQueryType)

    @Volatile
    private var isDisposed = false

    private var onDisplayJsonCallback: ((String) -> Unit)? = null
    private var onFilterChangedCallback: ((String?) -> Unit)? = null
    private var onFocusEditorRequested: (() -> Unit)? = null
    private val messageBusConnection = project.messageBus.connect(this)

    init {
        setupViewCallbacks()
        setupKeyListener()
        view.updatePlaceholder(queryType)
        messageBusConnection.subscribe(JsoninjaSettingsListener.TOPIC, object : JsoninjaSettingsListener {
            override fun onSettingsChanged(settings: JsoninjaSettingsState) {
                if (isDisposed || project.isDisposed) return
                val type = JsonQueryType.fromString(settings.jsonQueryType)
                if (queryType == type) return
                invalidatePendingSearch()
                queryType = type
                view.updatePlaceholder(type)
            }
        })
    }

    private fun setupViewCallbacks() {
        view.setOnQueryChangedCallback(::invalidatePendingSearch)
        view.setOnFieldClearedCallback {
            restoreOriginalJson(clearField = false)
        }
        view.setOnQueryTypeSelectedCallback { selectedType ->
            if (isDisposed || project.isDisposed) return@setOnQueryTypeSelectedCallback
            val settings = JsoninjaSettingsState.getInstance(project)
            if (settings.jsonQueryType != selectedType.name) {
                settings.jsonQueryType = selectedType.name
                ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }.forEach {
                    it.messageBus.syncPublisher(JsoninjaSettingsListener.TOPIC).onSettingsChanged(settings)
                }
            }
            view.focusQueryField()
        }
    }

    private fun setupKeyListener() {
        view.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    VK_ENTER -> {
                        e.consume()
                        val query = view.query
                        if (query.isBlank()) {
                            restoreOriginalJson(clearField = false)
                        } else {
                            performSearch(query, searchDisplayed = e.isShiftDown)
                        }
                    }
                    VK_ESCAPE -> {
                        e.consume()
                        restoreOriginalJson()
                        onFocusEditorRequested?.invoke()
                    }
                }
            }
        })
    }

    private fun performSearch(query: String, searchDisplayed: Boolean) {
        if (isDisposed || project.isDisposed) return
        invalidatePendingSearch()
        view.clearValidationError()
        val request = model.capture(currentDocument(), query, queryType, searchDisplayed)
        val formatState = helperService.getJsonFormatState()
        searchJob = coroutineScope.launch(Dispatchers.Default) {
            val source = request.source.toString()
            val evaluation = jsonQueryService.evaluate(source, request.expression, request.type) { ensureActive() }
            ensureActive()
            val outcome = if (evaluation is QueryOutcome.Success) {
                QueryOutcome.Success(formatterService.formatJson(evaluation.resultJson, formatState))
            } else evaluation

            withContext(Dispatchers.EDT) {
                ensureActive()
                if (isDisposed || project.isDisposed || !request.matches(currentDocument(), view.query, queryType)) {
                    return@withContext
                }
                when (outcome) {
                    is QueryOutcome.Success -> {
                        val display = onDisplayJsonCallback ?: return@withContext
                        val previousDisplay = currentDocument().immutableCharSequence
                        display(outcome.resultJson)
                        model.resultApplied(source, previousDisplay, currentDocument().immutableCharSequence)
                        onFilterChangedCallback?.invoke(request.expression)
                        view.setFiltered(true)
                        view.recordSuccessfulQuery(request.expression)
                    }
                    QueryOutcome.InvalidSyntax -> view.showValidationError(LocalizationBundle.message("query.error.invalid.syntax"))
                    QueryOutcome.InvalidJson -> view.showValidationError(LocalizationBundle.message("query.error.invalid.json"))
                    QueryOutcome.NoMatches -> view.showValidationError(LocalizationBundle.message("query.error.no.matches"))
                    QueryOutcome.EvaluationFailed -> view.showValidationError(LocalizationBundle.message("query.error.evaluation"))
                    QueryOutcome.OutputLimitExceeded -> view.showValidationError(LocalizationBundle.message("query.error.output.limit"))
                }
            }
        }
    }

    internal fun filteredSourceOrNull(): String? = model.originalJson

    internal fun hasEditedFilterResult(): Boolean = model.hasEditedFilterResult(currentDocument().immutableCharSequence)

    fun restoreOriginalJson(clearField: Boolean = true) {
        if (isDisposed || project.isDisposed) return
        invalidatePendingSearch()
        model.originalJson?.let { onDisplayJsonCallback?.invoke(it) }
        clearFilter(clearField)
    }

    fun applyFilteredResult() {
        if (isDisposed || project.isDisposed) return
        invalidatePendingSearch()
        clearFilter(clearField = model.originalJson != null)
    }

    private fun clearFilter(clearField: Boolean) {
        model.clear()
        view.clearValidationError()
        view.setFiltered(false)
        if (clearField && view.query.isNotEmpty()) view.query = ""
        onFilterChangedCallback?.invoke(null)
    }

    fun setOnDisplayJsonCallback(callback: (String) -> Unit) {
        onDisplayJsonCallback = callback
    }

    fun setOnFilterChangedCallback(callback: (String?) -> Unit) {
        onFilterChangedCallback = callback
    }

    fun setOnFocusEditorRequested(callback: () -> Unit) {
        onFocusEditorRequested = callback
    }

    fun onDocumentChanged() {
        invalidatePendingSearch()
        view.clearValidationError()
    }

    private fun invalidatePendingSearch() {
        searchJob?.cancel()
        searchJob = null
    }

    internal fun setToolbar(toolbar: JComponent) = view.setToolbar(toolbar)

    internal fun setTreeSearch(search: JsonTreeSearch?) = view.setTreeSearch(search)

    internal fun showTreeFind() = view.showTreeFind()

    fun getComponent(): JComponent = view.component

    override fun dispose() {
        isDisposed = true
        invalidatePendingSearch()
        coroutineScope.cancel()
        model.clear()
        view.dispose()
        messageBusConnection.disconnect()
    }
}
