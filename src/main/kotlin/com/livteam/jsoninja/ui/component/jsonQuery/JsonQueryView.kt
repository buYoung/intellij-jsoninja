package com.livteam.jsoninja.ui.component.jsonQuery

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.HelpTooltip
import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ComponentValidator
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.ui.component.editor.JsonTreeSearch
import com.livteam.jsoninja.ui.onboarding.OnboardingTutorialTargetIds
import java.awt.Cursor
import java.awt.event.KeyAdapter
import java.net.URI
import java.util.function.Supplier
import javax.swing.JComponent
import javax.swing.JButton
import javax.swing.event.DocumentEvent

class JsonQueryView(parentDisposable: Disposable) {
    companion object {
        private const val QUERY_HISTORY_PROPERTY = "com.livteam.jsoninja.query.history"
        private const val OUTLINE_PROPERTY = "JComponent.outline"
        private const val OUTLINE_ERROR = "error"
    }

    private var onQueryChangedCallback: (() -> Unit)? = null
    private var onFieldClearedCallback: (() -> Unit)? = null
    private var onQueryTypeSelectedCallback: ((JsonQueryType) -> Unit)? = null
    private var isUpdatingQueryType = false

    private val queryField = object : SearchTextField(true, QUERY_HISTORY_PROPERTY) {
        // SearchTextField normally adds even unexecuted drafts on focus loss or opening history.
        override fun addCurrentTextToHistory() = Unit

        fun recordSuccess() = super.addCurrentTextToHistory()

        override fun onFieldCleared() {
            super.onFieldCleared()
            onFieldClearedCallback?.invoke()
        }
    }
    private val findOption = LocalizationBundle.message("tree.find")
    private var treeSearch: JsonTreeSearch? = null
    private var currentEngine = JsonQueryType.JAYWAY_JSONPATH
    private val queryEngineComboBox = ComboBox<Any>(JsonQueryType.entries.toTypedArray<Any>())
    private val helpButton = JButton(AllIcons.General.ContextHelp)
    private val panel = JsonQueryHeader(queryEngineComboBox)
    private val validator: ComponentValidator
    private var currentHelpTooltip: HelpTooltip? = null

    init {
        queryField.name = OnboardingTutorialTargetIds.QUERY_FIELD

        validator = ComponentValidator(parentDisposable).installOn(queryField.textEditor)
        queryField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                clearValidationError()
                onQueryChangedCallback?.invoke()
            }
        })

        queryEngineComboBox.renderer = textListCellRenderer<Any?> { queryType ->
            when (queryType) {
                JsonQueryType.JAYWAY_JSONPATH -> LocalizationBundle.message("query.engine.jsonpath")
                JsonQueryType.JMESPATH -> LocalizationBundle.message("query.engine.jmespath")
                JsonQueryType.JACKSON_JQ -> LocalizationBundle.message("query.engine.jq")
                else -> queryType?.toString().orEmpty()
            }
        }
        val engineTooltip = LocalizationBundle.message("query.engine.tooltip")
        queryEngineComboBox.toolTipText = engineTooltip
        queryEngineComboBox.accessibleContext.accessibleName = engineTooltip
        queryEngineComboBox.addActionListener {
            if (isUpdatingQueryType) return@addActionListener
            val selected = queryEngineComboBox.selectedItem
            if (selected == findOption) {
                showTreeFind()
                treeSearch?.field?.textEditor?.requestFocusInWindow()
            } else if (selected is JsonQueryType) {
                showQuery()
                onQueryTypeSelectedCallback?.invoke(selected)
            }
        }

        helpButton.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        helpButton.border = JBUI.Borders.empty()
        helpButton.preferredSize = JBUI.size(26, 26)
        helpButton.isContentAreaFilled = false
        helpButton.isFocusable = true
        helpButton.addActionListener {
            val type = queryEngineComboBox.selectedItem as? JsonQueryType ?: return@addActionListener
            BrowserUtil.browse(getHelpContent(type).third)
        }

        panel.setInput(queryField, helpButton)
    }

    internal fun setToolbar(toolbar: JComponent) = panel.setToolbar(toolbar)

    internal fun setTreeSearch(search: JsonTreeSearch?) {
        if (treeSearch === search) return
        if (search == null) {
            showQuery()
            updateSelector {
                queryEngineComboBox.removeItem(findOption)
                queryEngineComboBox.selectedItem = currentEngine
            }
            treeSearch = null
        } else {
            treeSearch = search
            updateSelector { queryEngineComboBox.insertItemAt(findOption, 0) }
            showTreeFind()
        }
    }

    internal fun showTreeFind() {
        val search = treeSearch ?: return
        onQueryChangedCallback?.invoke()
        clearValidationError()
        updateSelector { queryEngineComboBox.selectedItem = findOption }
        panel.setInput(search.field, search.navigation)
        search.setActive(true)
    }

    private fun showQuery() {
        treeSearch?.setActive(false)
        panel.setInput(queryField, helpButton)
    }

    private inline fun updateSelector(update: () -> Unit) {
        isUpdatingQueryType = true
        try {
            update()
        } finally {
            isUpdatingQueryType = false
        }
    }

    val component: JComponent
        get() = panel

    var query: String
        get() = queryField.text.trim()
        set(value) {
            queryField.text = value
        }

    fun addKeyListener(listener: KeyAdapter) {
        queryField.textEditor.addKeyListener(listener)
    }

    fun setOnFieldClearedCallback(callback: () -> Unit) {
        onFieldClearedCallback = callback
    }

    fun setOnQueryTypeSelectedCallback(callback: (JsonQueryType) -> Unit) {
        onQueryTypeSelectedCallback = callback
    }

    fun setOnQueryChangedCallback(callback: () -> Unit) {
        onQueryChangedCallback = callback
    }

    fun recordSuccessfulQuery(expression: String) {
        if (query == expression) queryField.recordSuccess()
    }

    fun setFiltered(filtered: Boolean) {
        val hint = if (filtered) LocalizationBundle.message("query.filtered.search.hint") else null
        queryField.textEditor.toolTipText = hint
        queryField.textEditor.accessibleContext.accessibleDescription = hint
    }

    fun focusQueryField() {
        queryField.textEditor.requestFocusInWindow()
    }

    fun showValidationError(message: String) {
        queryField.textEditor.putClientProperty(OUTLINE_PROPERTY, OUTLINE_ERROR)
        validator.updateInfo(ValidationInfo(message, queryField.textEditor))
    }

    fun clearValidationError() {
        queryField.textEditor.putClientProperty(OUTLINE_PROPERTY, null)
        validator.updateInfo(null)
    }

    fun updatePlaceholder(queryType: JsonQueryType) {
        currentEngine = queryType
        if (queryEngineComboBox.selectedItem != findOption) {
            updateSelector { queryEngineComboBox.selectedItem = queryType }
        }
        val key = when (queryType) {
            JsonQueryType.JAYWAY_JSONPATH -> "query.example.jsonpath"
            JsonQueryType.JMESPATH -> "query.example.jmespath"
            JsonQueryType.JACKSON_JQ -> "query.example.jq"
        }
        queryField.textEditor.emptyText.text = LocalizationBundle.message(key)
        clearValidationError()
        updateHelpTooltip(queryType)
    }

    fun dispose() {
        clearValidationError()
        HelpTooltip.dispose(helpButton)
        currentHelpTooltip = null
    }

    private fun updateHelpTooltip(queryType: JsonQueryType) {
        HelpTooltip.dispose(helpButton)

        val (title, description, link) = getHelpContent(queryType)
        queryField.textEditor.accessibleContext.accessibleName = title
        helpButton.accessibleContext.accessibleName = title

        currentHelpTooltip = createHelpTooltip(title, description)
            .setBrowserLink(
                LocalizationBundle.message("queryHelp.learnMore"),
                URI(link).toURL()
            )

        currentHelpTooltip?.installOn(helpButton)
    }

    private fun createHelpTooltip(title: String, description: String): HelpTooltip {
        val helpTooltip = HelpTooltip()
        applyHelpTooltipTitle(helpTooltip, title)
        applyHelpTooltipDescription(helpTooltip, description)
        return helpTooltip
    }

    private fun applyHelpTooltipTitle(helpTooltip: HelpTooltip, title: String) {
        val htmlTitleSupplier = Supplier { HtmlChunk.text(title) }
        if (invokeHelpTooltipMethod(helpTooltip, "setTitleSupplier", Supplier::class.java, htmlTitleSupplier)) {
            return
        }

        invokeHelpTooltipMethod(helpTooltip, "setTitle", Supplier::class.java, Supplier { title })
    }

    private fun applyHelpTooltipDescription(helpTooltip: HelpTooltip, description: String) {
        if (invokeHelpTooltipMethod(helpTooltip, "setDescription", HtmlChunk::class.java, HtmlChunk.raw(description))) {
            return
        }

        invokeHelpTooltipMethod(helpTooltip, "setDescription", String::class.java, description)
    }

    private fun invokeHelpTooltipMethod(
        helpTooltip: HelpTooltip,
        methodName: String,
        parameterType: Class<*>,
        argument: Any,
    ): Boolean {
        return runCatching {
            HelpTooltip::class.java.getMethod(methodName, parameterType).invoke(helpTooltip, argument)
        }.isSuccess
    }

    private fun getHelpContent(queryType: JsonQueryType): Triple<String, String, String> {
        val titleKey = when (queryType) {
            JsonQueryType.JAYWAY_JSONPATH -> "queryHelp.jsonpath.title"
            JsonQueryType.JMESPATH -> "queryHelp.jmespath.title"
            JsonQueryType.JACKSON_JQ -> "queryHelp.jq.title"
        }
        val descKey = when (queryType) {
            JsonQueryType.JAYWAY_JSONPATH -> "queryHelp.jsonpath.description"
            JsonQueryType.JMESPATH -> "queryHelp.jmespath.description"
            JsonQueryType.JACKSON_JQ -> "queryHelp.jq.description"
        }
        val link = when (queryType) {
            JsonQueryType.JAYWAY_JSONPATH -> "https://github.com/json-path/JsonPath#readme"
            JsonQueryType.JMESPATH -> "https://jmespath.org/tutorial.html"
            JsonQueryType.JACKSON_JQ -> "https://jqlang.github.io/jq/manual/"
        }
        return Triple(
            LocalizationBundle.message(titleKey),
            LocalizationBundle.message(descKey),
            link
        )
    }
}
