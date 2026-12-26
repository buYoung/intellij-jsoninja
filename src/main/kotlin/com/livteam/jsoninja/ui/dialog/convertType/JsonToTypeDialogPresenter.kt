package com.livteam.jsoninja.ui.dialog.convertType

import com.fasterxml.jackson.core.JsonProcessingException
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.typeConversion.JsonToTypeConversionOptions
import com.livteam.jsoninja.services.typeConversion.JsonToTypeConversionService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.dialog.convertType.model.JsonToTypeDialogConfig
import com.livteam.jsoninja.utils.ConvertResultUtils
import kotlinx.coroutines.cancel

class JsonToTypeDialogPresenter(
    private val project: Project,
    initialInputText: String,
    initialLanguageOverride: SupportedLanguage? = null,
    private val onLanguageChanged: (SupportedLanguage) -> Unit,
) {
    companion object {
        private const val NON_BLANK_SENTINEL = "x"
    }

    private val settingsAdapter = JsonToTypeDialogSettingsAdapter(JsoninjaSettingsState.getInstance(project))
    private val objectMapper = service<JsonObjectMapperService>().objectMapper
    private val validator = JsonToTypeDialogValidator(objectMapper)
    private val conversionService = project.getService(JsonToTypeConversionService::class.java)
    private val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
    private val view = JsonToTypeDialogView(project)
    private val previewExecutor = ConvertPreviewExecutor(coroutineScope, view.component)
    private var isDetectedLanguage = initialLanguageOverride != null
    private var currentConfig = settingsAdapter.load().let { loaded ->
        if (initialLanguageOverride != null) settingsAdapter.applyLanguageDefaults(loaded, initialLanguageOverride) else loaded
    }
    private var previewState: ConvertPreviewState<JsonToTypeDialogConfig> = ConvertPreviewState.Invalid()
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
        currentConfig = settingsAdapter.applyLanguageDefaults(currentConfig, language)
        applyConfig()
        settingsAdapter.save(currentConfig)
        schedulePreview()
    }

    fun validate(): ValidationInfo? {
        return validator.validateFields(
            jsonText = if (view.inputDocument.immutableCharSequence.isBlank()) "" else NON_BLANK_SENTINEL,
            rootTypeName = view.collectConfig().rootTypeName,
            inputValidationComponent = view.getInputValidationComponent(),
            rootTypeNameValidationComponent = view.getRootTypeNameValidationComponent(),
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

    fun getOutputFileExtension(): String = currentConfig.language.fileExtension

    fun copyPreview() {
        val text = getCurrentPreviewText()
        if (text.isNotBlank()) {
            ConvertResultUtils.copyToClipboard(text, project)
        }
    }

    fun dispose() {
        updatePreviewState(ConvertPreviewState.Invalid())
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
            if (languageChanged || previous.namingConvention != updated.namingConvention ||
                previous.annotationStyle != updated.annotationStyle
            ) {
                isDetectedLanguage = false
            }
            currentConfig = if (languageChanged) settingsAdapter.applyLanguageDefaults(previous, updated.language) else updated
            if (currentConfig != updated) applyConfig()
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
        view.showEmptyPreview()
        updatePreviewState(ConvertPreviewState.Pending)
        if (view.inputDocument.textLength == 0) {
            updatePreviewState(ConvertPreviewState.Invalid())
            return
        }
        val validationInfo = validator.validateFields(
            jsonText = NON_BLANK_SENTINEL,
            rootTypeName = currentConfig.rootTypeName,
            inputValidationComponent = view.getInputValidationComponent(),
            rootTypeNameValidationComponent = view.getRootTypeNameValidationComponent(),
        )
        if (validationInfo != null) {
            updatePreviewState(ConvertPreviewState.Invalid(validationInfo.message))
            view.showErrorPreview(validationInfo.message)
            return
        }

        val input = ConvertPreviewInput(view.inputDocument)
        val previewConfig = currentConfig
        previewExecutor.submitDocumentPreview(
            delayMs = 300,
            input = input,
            isCurrent = { input.isCurrent(view.inputDocument) && previewConfig == view.collectConfig() },
            onBlank = {
                view.showEmptyPreview()
                updatePreviewState(ConvertPreviewState.Invalid())
            },
            onLoading = view::showLoadingPreview,
            computePreview = { inputText, checkCancellation ->
                checkCancellation()
                try {
                    conversionService.convert(
                        jsonText = inputText,
                        language = previewConfig.language,
                        options = JsonToTypeConversionOptions(
                            rootTypeName = previewConfig.rootTypeName,
                            namingConvention = previewConfig.namingConvention,
                            annotationStyle = previewConfig.annotationStyle,
                            allowsNullableFields = previewConfig.allowsNullableFields,
                            usesExperimentalGoUnionTypes = previewConfig.usesExperimentalGoUnionTypes,
                        ),
                    )
                } catch (jsonException: JsonProcessingException) {
                    throw IllegalArgumentException(
                        LocalizationBundle.message(
                            "validation.json.to.type.invalid.json",
                            jsonException.message ?: jsonException.javaClass.simpleName,
                        ),
                        jsonException,
                    )
                }
            },
            onSuccess = { previewText ->
                view.showSuccessPreview(previewText, previewConfig.language.fileExtension)
                updatePreviewState(ConvertPreviewState.Ready(input, previewConfig, previewText))
            },
            onError = { error ->
                val message = error.message ?: error.javaClass.simpleName
                view.showErrorPreview(message)
                updatePreviewState(ConvertPreviewState.Invalid(message))
            },
        )
    }

    private fun updatePreviewState(state: ConvertPreviewState<JsonToTypeDialogConfig>) {
        previewState = state
        onPreviewStateChanged?.invoke()
    }
}
