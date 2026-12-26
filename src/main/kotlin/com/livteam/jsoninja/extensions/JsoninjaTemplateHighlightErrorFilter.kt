package com.livteam.jsoninja.extensions

import com.fasterxml.jackson.core.json.JsonReadFeature
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoFilter
import com.intellij.json.JsonLanguage
import com.intellij.json.json5.Json5Language
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.TemplatePlaceholderSupport
import com.livteam.jsoninja.ui.component.editor.JsonDocumentFactory
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException

class JsoninjaTemplateHighlightErrorFilter : HighlightInfoFilter {
    override fun accept(highlightInfo: HighlightInfo, file: PsiFile?): Boolean {
        if (file == null || highlightInfo.severity != HighlightSeverity.ERROR) return true
        val isJson5 = file.language == Json5Language.INSTANCE
        if (!isJson5 && file.language != JsonLanguage.INSTANCE) return true

        val project = file.project
        if (project.isDisposed) return true
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
        if (document?.getUserData(JsonDocumentFactory.JSONINJA_EDITOR_KEY) != true &&
            file.getUserData(JsonDocumentFactory.JSONINJA_PSI_FILE_KEY) != true
        ) return true

        val ranges = if (document != null) {
            project.service<TemplateHighlightErrorCacheService>().getOrCompute(document, isJson5) {
                placeholderRanges(document.immutableCharSequence, isJson5)
            }
        } else {
            placeholderRanges(file.text, isJson5)
        }
        val start = highlightInfo.startOffset
        val index = ranges.binarySearch { range ->
            when {
                start < range.startOffset -> 1
                start >= range.endOffset -> -1
                else -> 0
            }
        }
        // A diagnostic spanning a placeholder and surrounding syntax is not a template-only error.
        return index < 0 || highlightInfo.endOffset > ranges[index].endOffset
    }

    private fun placeholderRanges(text: CharSequence, isJson5: Boolean): List<TextRange> {
        if (!TemplatePlaceholderSupport.containsPlaceholderOpen(text)) return emptyList()
        val result = TemplatePlaceholderSupport.extractAndReplaceValuePlaceholders(text.toString())
        if (!result.isSuccessful || result.mappings.isEmpty()) return emptyList()

        val valid = try {
            val mapper = service<JsonObjectMapperService>()
            if (isJson5) {
                mapper.isValidJsonTokenStream(result.replacedText)
            } else {
                mapper.standardJsonFactory.createParser(result.replacedText).use { parser ->
                    parser.disable(JsonReadFeature.ALLOW_TRAILING_COMMA.mappedFeature())
                    parser.nextToken() != null && parser.skipChildren().nextToken() == null
                }
            }
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (cancellationException: ProcessCanceledException) {
            throw cancellationException
        } catch (_: Exception) {
            false
        }
        if (!valid) return emptyList()
        return result.mappings.map { TextRange(it.originalStartIndex, it.originalEndIndex) }
    }
}

@Service(Service.Level.PROJECT)
internal class TemplateHighlightErrorCacheService : Disposable {
    private data class CachedRanges(val modificationStamp: Long, val isJson5: Boolean, val ranges: List<TextRange>)

    private val suppressionCache = Collections.synchronizedMap(WeakHashMap<Document, CachedRanges>())

    fun getOrCompute(document: Document, isJson5: Boolean, compute: () -> List<TextRange>): List<TextRange> {
        val stamp = document.modificationStamp
        val cached = suppressionCache[document]
        if (cached != null && cached.modificationStamp == stamp && cached.isJson5 == isJson5) return cached.ranges

        val ranges = compute()
        suppressionCache[document] = CachedRanges(stamp, isJson5, ranges)
        return ranges
    }

    override fun dispose() {
        suppressionCache.clear()
    }
}
