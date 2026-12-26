package com.livteam.jsoninja.ui.dialog.convertType

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.wm.IdeFocusManager
import com.livteam.jsoninja.model.SupportedLanguage
import javax.swing.SwingUtilities

class ConvertTypeDialogPresenter(
    private val project: Project,
    seedResolution: ConvertTypeSeedResolution,
) {
    private var isSynchronizingLanguage = false
    private var onPreviewStateChanged: (() -> Unit)? = null
    private val jsonToTypePresenter = JsonToTypeDialogPresenter(
        project = project,
        initialInputText = seedResolution.jsonInputText,
        initialLanguageOverride = seedResolution.detectedSourceLanguage,
    ) { syncLanguage(it, sourceTabIndex = 0) }
    private val typeToJsonPresenter = TypeToJsonDialogPresenter(
        project = project,
        initialInputText = seedResolution.typeInputText,
        initialLanguageOverride = seedResolution.detectedSourceLanguage,
    ) { syncLanguage(it, sourceTabIndex = 1) }
    private val view = ConvertTypeDialogView(
        jsonToTypeComponent = jsonToTypePresenter.component,
        typeToJsonComponent = typeToJsonPresenter.component,
        project = project,
    )

    init {
        view.setSelectedTabIndex(seedResolution.selectedTabIndex)
        jsonToTypePresenter.setOnPreviewStateChanged { onPreviewStateChanged?.invoke() }
        typeToJsonPresenter.setOnPreviewStateChanged { onPreviewStateChanged?.invoke() }
        view.setOnTabChanged {
            onPreviewStateChanged?.invoke()
            val target = getPreferredFocusedComponent()
            SwingUtilities.invokeLater {
                if (!project.isDisposed && target.isShowing) {
                    IdeFocusManager.getInstance(project).requestFocus(target, true)
                }
            }
        }
    }

    val component
        get() = view.component

    fun getPreferredFocusedComponent() = when (view.getSelectedTabIndex()) {
        0 -> jsonToTypePresenter.getPreferredFocusedComponent()
        else -> typeToJsonPresenter.getPreferredFocusedComponent()
    }

    fun validateCurrentTab(): ValidationInfo? {
        return when (view.getSelectedTabIndex()) {
            0 -> jsonToTypePresenter.validate()
            else -> typeToJsonPresenter.validate()
        }
    }

    fun getCurrentPreviewText(): String {
        return when (view.getSelectedTabIndex()) {
            0 -> jsonToTypePresenter.getCurrentPreviewText()
            else -> typeToJsonPresenter.getCurrentPreviewText()
        }
    }

    fun hasCurrentPreview(): Boolean = getCurrentPreviewText().isNotBlank()

    fun consumeCurrentPreview(consumer: (String, String) -> Boolean): Boolean {
        val text = getCurrentPreviewText()
        if (text.isBlank()) return false
        return consumer(text, getCurrentOutputFileExtension())
    }

    fun setOnPreviewStateChanged(callback: () -> Unit) {
        onPreviewStateChanged = callback
        callback()
    }

    fun getCurrentOutputFileExtension(): String {
        return when (view.getSelectedTabIndex()) {
            0 -> jsonToTypePresenter.getOutputFileExtension()
            else -> typeToJsonPresenter.getOutputFileExtension()
        }
    }

    fun copyCurrentPreview() {
        when (view.getSelectedTabIndex()) {
            0 -> jsonToTypePresenter.copyPreview()
            else -> typeToJsonPresenter.copyPreview()
        }
    }

    fun dispose() {
        onPreviewStateChanged = null
        jsonToTypePresenter.dispose()
        typeToJsonPresenter.dispose()
    }

    private fun syncLanguage(
        language: SupportedLanguage,
        sourceTabIndex: Int,
    ) {
        if (isSynchronizingLanguage) {
            return
        }

        isSynchronizingLanguage = true
        try {
            if (sourceTabIndex == 0) {
                typeToJsonPresenter.updateLanguage(language)
            } else {
                jsonToTypePresenter.updateLanguage(language)
            }
        } finally {
            isSynchronizingLanguage = false
        }
    }
}
