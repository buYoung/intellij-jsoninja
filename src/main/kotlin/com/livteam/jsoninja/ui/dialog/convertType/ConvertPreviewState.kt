package com.livteam.jsoninja.ui.dialog.convertType

import com.intellij.openapi.editor.Document

internal class ConvertPreviewInput(private val document: Document) {
    private val stamp = document.modificationStamp

    fun isCurrent(current: Document): Boolean = document === current && document.modificationStamp == stamp

    fun snapshot(): CharSequence = document.immutableCharSequence
}

internal sealed interface ConvertPreviewState<out Config> {
    data object Pending : ConvertPreviewState<Nothing>
    data class Invalid(val message: String? = null) : ConvertPreviewState<Nothing>
    data class Ready<Config>(val input: ConvertPreviewInput, val config: Config, val text: String) : ConvertPreviewState<Config>
}
