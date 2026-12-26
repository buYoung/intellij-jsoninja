package com.livteam.jsoninja.ui.component.model

import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.text.StringUtil
import com.livteam.jsoninja.model.JsonQueryType

class JsonQueryUiState {
    var originalJson: String? = null
        private set
    private var appliedResult: CharSequence? = null
    private var hasEarlierFilterEdits = false

    internal class Request(
        private val document: Document,
        val expression: String,
        val type: JsonQueryType,
        val source: CharSequence,
    ) {
        private val modificationStamp = document.modificationStamp

        fun matches(current: Document, expression: String, type: JsonQueryType): Boolean =
            current === document && current.modificationStamp == modificationStamp &&
                this.expression == expression && this.type == type
    }

    internal fun capture(document: Document, expression: String, type: JsonQueryType, searchDisplayed: Boolean): Request {
        val original = originalJson
        val source = if (!searchDisplayed && original != null) original else document.immutableCharSequence
        return Request(document, expression, type, source)
    }

    internal fun resultApplied(source: String, previousDisplay: CharSequence, displayed: CharSequence) {
        hasEarlierFilterEdits = hasEditedFilterResult(previousDisplay)
        // Even a search in the displayed result must restore the first, unfiltered document.
        if (originalJson == null) originalJson = source
        appliedResult = displayed
    }

    internal fun hasEditedFilterResult(current: CharSequence): Boolean {
        val applied = appliedResult ?: return false
        return hasEarlierFilterEdits || !StringUtil.equals(applied, current)
    }

    internal fun clear() {
        originalJson = null
        appliedResult = null
        hasEarlierFilterEdits = false
    }
}
