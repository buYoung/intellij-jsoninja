package com.livteam.jsoninja.ui.dialog.generateJson.schema

import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationConfig

data class SchemaDraft(val config: JsonGenerationConfig, val urlInput: SchemaUrlInput)

data class SchemaUrlInput(
    val text: String = "",
    val selection: SchemaStoreCatalogItem? = null,
    val isSelectionPending: Boolean = false,
) {
    val url: String get() = selection?.url ?: text.trim()
}

data class SchemaStoreCatalogItem(
    val name: String,
    val url: String
)

enum class SchemaStoreCatalogState {
    LOADING,
    READY,
    FAILED
}

sealed class SchemaUrlComboBoxItem(open val displayText: String) {
    class CatalogEntry(val schemaStoreCatalogItem: SchemaStoreCatalogItem) : SchemaUrlComboBoxItem(
        schemaStoreCatalogItem.name
    )

    class StatusEntry(override val displayText: String) : SchemaUrlComboBoxItem(displayText)

    override fun toString(): String = displayText
}
