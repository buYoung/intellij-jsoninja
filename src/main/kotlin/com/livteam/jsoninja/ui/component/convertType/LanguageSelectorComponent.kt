package com.livteam.jsoninja.ui.component.convertType

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.components.JBPanel
import com.livteam.jsoninja.icons.JsoninjaIcons
import com.livteam.jsoninja.model.SupportedLanguage
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.ItemEvent
import javax.swing.DefaultListCellRenderer
import javax.swing.Icon
import javax.swing.JList

class LanguageSelectorComponent(private val project: Project? = null) : JBPanel<LanguageSelectorComponent>(BorderLayout()) {
    // TIOBE September 2026 (https://www.tiobe.com/tiobe-index/); JSDoc follows JavaScript.
    private val languageComboBox = ComboBox(arrayOf(
        SupportedLanguage.PYTHON,
        SupportedLanguage.C,
        SupportedLanguage.CPP,
        SupportedLanguage.JAVA,
        SupportedLanguage.CSHARP,
        SupportedLanguage.JSDOC,
        SupportedLanguage.RUST,
        SupportedLanguage.GO,
        SupportedLanguage.KOTLIN,
        SupportedLanguage.TYPESCRIPT,
        SupportedLanguage.SCALA,
    )).apply {
        selectedItem = SupportedLanguage.KOTLIN
    }
    private var onLanguageChanged: ((SupportedLanguage) -> Unit)? = null

    init {
        ComboboxSpeedSearch.installSpeedSearch(languageComboBox) { language ->
            language.getDisplayName()
        }
        languageComboBox.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val component = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                val language = value as? SupportedLanguage
                text = language?.getDisplayName().orEmpty()
                icon = language?.let(::loadLanguageIcon)
                return component
            }
        }
        languageComboBox.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED) {
                onLanguageChanged?.invoke(event.item as SupportedLanguage)
            }
        }
        add(languageComboBox, BorderLayout.CENTER)
    }

    fun setSelectedLanguage(language: SupportedLanguage) {
        languageComboBox.selectedItem = language
    }

    fun getSelectedLanguage(): SupportedLanguage? {
        return languageComboBox.selectedItem as? SupportedLanguage
    }

    fun setAccessibleName(name: String) {
        languageComboBox.accessibleContext.accessibleName = name
    }

    fun setOnLanguageChanged(callback: (SupportedLanguage) -> Unit) {
        onLanguageChanged = callback
    }

    private fun loadLanguageIcon(language: SupportedLanguage): Icon {
        return JsoninjaIcons.getLanguageIcon(project, language)
    }
}
