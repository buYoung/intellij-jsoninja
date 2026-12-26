package com.livteam.jsoninja.ui.dialog.convertType

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.model.typeConversion.TypeAnalysisResult
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.services.typeConversion.TypeDeclarationAnalyzerService
import com.livteam.jsoninja.services.typeConversion.TypeToJsonGenerationOptions
import com.livteam.jsoninja.services.typeConversion.TypeToJsonGenerationService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.dialog.convertType.model.TypeToJsonDialogConfig
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import com.livteam.jsoninja.utils.ConvertResultUtils
import kotlinx.coroutines.cancel

class TypeToJsonDialogPresenter(
    private val project: Project,
    initialInputText: String,
    initialLanguageOverride: SupportedLanguage? = null,
    private val onLanguageChanged: (SupportedLanguage) -> Unit,
) {
    companion object {
        private const val NON_BLANK_SENTINEL = "x"
        private const val MAX_CACHED_SOURCE_CHARS = 256 * 1024
    }

    private data class PreviewAnalysis(
        val input: ConvertPreviewInput,
        val language: SupportedLanguage,
        val result: TypeAnalysisResult,
    )

    private var lastAnalysis: PreviewAnalysis? = null
    private val analyzer = project.service<TypeDeclarationAnalyzerService>()

    private val settingsAdapter = TypeToJsonDialogSettingsAdapter(JsoninjaSettingsState.getInstance(project))
    private val generationService = project.getService(TypeToJsonGenerationService::class.java)
    private val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
    private val view = TypeToJsonDialogView(project)
    private val previewExecutor = ConvertPreviewExecutor(coroutineScope, view.component)
    private var isDetectedLanguage = initialLanguageOverride != null
    private var currentConfig = settingsAdapter.load().let { loaded ->
        if (initialLanguageOverride != null) loaded.copy(language = initialLanguageOverride) else loaded
    }
    private var previewState: ConvertPreviewState<TypeToJsonDialogConfig> = ConvertPreviewState.Invalid()
    private var onPreviewStateChanged: (() -> Unit)? = null
    private var isApplyingState = false

    init {
        applyConfig()
        view.setInputText(initialInputText)
        bindView()
        schedulePreview()
    }

    val component
        get() = view.component

    fun getPreferredFocusedComponent() = view.getPreferredFocusedComponent()

    fun updateLanguage(language: SupportedLanguage) {
        if (currentConfig.language == language) return
        isDetectedLanguage = false
        currentConfig = currentConfig.copy(language = language)
        applyConfig()
        settingsAdapter.save(currentConfig)
        schedulePreview()
    }

    fun validate(): ValidationInfo? {
        return TypeToJsonDialogValidator.validate(
            sourceCode = if (view.inputDocument.immutableCharSequence.isBlank()) "" else NON_BLANK_SENTINEL,
            outputCount = view.collectConfig().outputCount,
            inputValidationComponent = view.getInputValidationComponent(),
            outputCountValidationComponent = view.getOutputCountValidationComponent(),
        ) ?: (previewState as? ConvertPreviewState.Invalid)?.message?.let {
            ValidationInfo(it, view.getInputValidationComponent())
        }
    }

    fun getCurrentPreviewText(): String {
        val ready = previewState as? ConvertPreviewState.Ready<*> ?: return ""
        return if (ready.input.isCurrent(view.inputDocument) &&
            ready.config == view.collectConfig()
        ) {
            ready.text
        } else {
            ""
        }
    }

    fun setOnPreviewStateChanged(callback: () -> Unit) {
        onPreviewStateChanged = callback
    }

    fun getOutputFileExtension(): String =
        if (currentConfig.propertyGenerationMode == SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL_COMMENTED) "json5" else "json"

    fun copyPreview() {
        val text = getCurrentPreviewText()
        if (text.isNotBlank()) {
            ConvertResultUtils.copyToClipboard(text, project)
        }
    }

    fun dispose() {
        updatePreviewState(ConvertPreviewState.Invalid())
        lastAnalysis = null
        previewExecutor.dispose()
        coroutineScope.cancel()
        view.dispose()
    }

    private fun bindView() {
        view.setOnStateChanged {
            if (isApplyingState) {
                return@setOnStateChanged
            }
            val previous = currentConfig
            val updated = view.collectConfig()
            val languageChanged = previous.language != updated.language
            if (languageChanged) isDetectedLanguage = false
            currentConfig = updated
            if (previous != currentConfig) {
                settingsAdapter.save(currentConfig, saveLanguage = !isDetectedLanguage)
            }
            if (languageChanged) onLanguageChanged(updated.language)
            schedulePreview()
        }
        view.setOnCopyRequested { copyPreview() }
    }

    private fun applyConfig() {
        isApplyingState = true
        try {
            view.applyConfig(currentConfig)
        } finally {
            isApplyingState = false
        }
    }

    private fun schedulePreview() {
        previewExecutor.cancel()
        lastAnalysis = lastAnalysis?.takeIf {
            it.language == currentConfig.language && it.input.isCurrent(view.inputDocument)
        }
        view.showEmptyPreview()
        updatePreviewState(ConvertPreviewState.Pending)
        if (view.inputDocument.textLength == 0) {
            updatePreviewState(ConvertPreviewState.Invalid())
            return
        }
        val validationInfo = TypeToJsonDialogValidator.validate(
            sourceCode = NON_BLANK_SENTINEL,
            outputCount = currentConfig.outputCount,
            inputValidationComponent = view.getInputValidationComponent(),
            outputCountValidationComponent = view.getOutputCountValidationComponent(),
        )
        if (validationInfo != null) {
            updatePreviewState(ConvertPreviewState.Invalid(validationInfo.message))
            view.showErrorPreview(validationInfo.message)
            return
        }

        val input = ConvertPreviewInput(view.inputDocument)
        val previewConfig = currentConfig
        val cached = lastAnalysis
        previewExecutor.submitDocumentPreview(
            delayMs = if (cached == null) 500 else 0,
            input = input,
            isCurrent = { input.isCurrent(view.inputDocument) && previewConfig == view.collectConfig() },
            onBlank = {
                view.showEmptyPreview()
                updatePreviewState(ConvertPreviewState.Invalid())
            },
            onLoading = view::showLoadingPreview,
            computePreview = { inputText, checkCancellation ->
                val analysis = cached?.result ?: analyzer.analyzeSource(inputText, previewConfig.language, checkCancellation)
                val result = generationService.generateFromAnalysis(
                    analysisResult = analysis,
                    language = previewConfig.language,
                    options = TypeToJsonGenerationOptions(
                        propertyGenerationMode = previewConfig.propertyGenerationMode,
                        includesNullableFieldWithNullValue = previewConfig.includesNullableFieldWithNullValue,
                        usesRealisticSampleData = previewConfig.usesRealisticSampleData,
                        outputCount = previewConfig.outputCount,
                        formatState = previewConfig.formatState,
                    ),
                    checkCancellation = checkCancellation,
                )
                analysis to result
            },
            onSuccess = { (analysis, result) ->
                if (view.inputDocument.textLength <= MAX_CACHED_SOURCE_CHARS) {
                    lastAnalysis = PreviewAnalysis(input, previewConfig.language, analysis)
                }
                val warnings = if (previewConfig.language.showsAnalysisWarnings) result.diagnostics
                    .filter { it.severity == com.livteam.jsoninja.model.typeConversion.TypeAnalysisSeverity.WARNING }
                    .map { it.message }.distinct() else emptyList()
                view.showSuccessPreview(result.jsonText, getOutputFileExtension(), warnings)
                updatePreviewState(ConvertPreviewState.Ready(input, previewConfig, result.jsonText))
            },
            onError = { error ->
                val message = error.message ?: error.javaClass.simpleName
                view.showErrorPreview(message)
                updatePreviewState(ConvertPreviewState.Invalid(message))
            },
        )
    }

    private fun updatePreviewState(state: ConvertPreviewState<TypeToJsonDialogConfig>) {
        previewState = state
        onPreviewStateChanged?.invoke()
    }
}
