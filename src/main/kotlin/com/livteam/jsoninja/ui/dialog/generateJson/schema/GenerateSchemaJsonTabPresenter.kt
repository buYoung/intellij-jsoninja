package com.livteam.jsoninja.ui.dialog.generateJson.schema

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.text.StringUtil
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonHttpConnection
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.services.schema.JsonSchemaDataGenerationService
import com.livteam.jsoninja.services.schema.JsonSchemaGenerationException
import com.livteam.jsoninja.services.schema.SchemaStoreCatalogService
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationConfig
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationMode
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode
import com.livteam.jsoninja.utils.JsonHelperUtils
import java.io.IOException
import javax.swing.JComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GenerateSchemaJsonTabPresenter(
    private val project: Project,
    initialDraft: SchemaDraft? = null,
) {
    private val LOG = logger<GenerateSchemaJsonTabPresenter>()
    private val initialConfig = initialDraft?.config ?: JsonGenerationConfig(
        generationMode = JsonGenerationMode.SCHEMA,
        schemaText = LocalizationBundle.message("dialog.generate.json.schema.placeholder"),
    )
    private val view = GenerateSchemaJsonTabView(project, initialConfig, initialDraft?.urlInput ?: SchemaUrlInput())
    private val schemaStoreCatalogService = service<SchemaStoreCatalogService>()
    private val schemaDataGenerationService = project.getService(JsonSchemaDataGenerationService::class.java)
    private val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()

    @Volatile
    private var isDisposed = false

    private var schemaStoreCatalogItems: List<SchemaStoreCatalogItem> = emptyList()
    private var schemaStoreCatalogState = SchemaStoreCatalogState.LOADING
    private var hasStartedCatalogLoad = false
    private var schemaStoreFilterJob: Job? = null
    private var schemaLoadJob: Job? = null
    private var schemaLoadSequence = 0L
    private var isLoadingFromUrl = false
    private var schemaRetrievalUri: String? = initialConfig.schemaRetrievalUri

    init {
        view.setOnSchemaUrlInputChanged {
            cancelSchemaLoad()
            view.clearUrlError()
            if (!hasStartedCatalogLoad || schemaStoreCatalogState == SchemaStoreCatalogState.FAILED) {
                ensureSchemaStoreCatalogLoaded()
            }
            filterSchemaStoreCatalogItemsByInput()
        }
        view.setOnLoadSchemaFromUrlRequested { handleLoadOrCancelSchemaFromUrl() }
        view.setOnLoadSchemaFromFileRequested { loadSchemaFromFile() }
        view.setOnLoadSchemaFromTabRequested {
            loadSchemaFromCurrentTab(JsonHelperUtils.getCurrentJsonFromToolWindow(project))
        }
        view.setOnSchemaEdited { isReplacement ->
            cancelSchemaLoad()
            view.clearUrlError()
            if (isReplacement) schemaRetrievalUri = null
            if (isReplacement || view.schemaUrlInput.isSelectionPending) clearSchemaUrlInput()
        }
    }

    fun getComponent(): JComponent {
        return view.component
    }

    fun setOnOptionsChanged(callback: () -> Unit) = view.setOnOptionsChanged(callback)

    fun setActive(isActive: Boolean) {
        view.setActive(isActive)
        if (isActive) {
            ensureSchemaStoreCatalogLoaded()
        }
    }

    fun registerValidators(parentDisposable: Disposable) = view.registerValidators(parentDisposable)

    fun getPreferredFocusedComponent(): JComponent = view.getSchemaInputComponent()

    fun getSummary(): String {
        val outputCount = view.getSchemaOutputCountText().toIntOrNull()
        if (outputCount == null || outputCount !in 1..100) {
            return LocalizationBundle.message("dialog.generate.json.summary.invalid")
        }
        val outputFormat = if (view.isJson5Selected()) "JSON5" else "JSON"
        return if (outputCount == 1) {
            LocalizationBundle.message("dialog.generate.json.summary.schema.single", outputFormat)
        } else {
            LocalizationBundle.message("dialog.generate.json.summary.schema.multiple", outputCount, outputFormat)
        }
    }

    fun validate(): ValidationInfo? {
        val schemaOutputCount = view.getSchemaOutputCountText().toIntOrNull()
        if (schemaOutputCount == null || schemaOutputCount !in 1..100) {
            return ValidationInfo(
                LocalizationBundle.message("dialog.generate.json.validation.integer.range", 1, 100),
                view.getSchemaOutputCountField()
            )
        }

        if (schemaLoadJob?.isActive == true) {
            return ValidationInfo(LocalizationBundle.message("dialog.generate.json.schema.url.loading"), view.getSchemaInputComponent())
        }
        if (view.schemaUrlInput.isSelectionPending) {
            val warningMessage = LocalizationBundle.message("validation.error.schema.store.load.required")
            return ValidationInfo(warningMessage, view.getSchemaUrlInputComponent())
        }

        val schemaText = view.getSchemaText()
        if (schemaText.isBlank()) {
            return ValidationInfo(
                LocalizationBundle.message("validation.error.schema.required"),
                view.getSchemaInputComponent()
            )
        }

        if (schemaDataGenerationService == null) {
            return ValidationInfo(
                LocalizationBundle.message("validation.error.schema.service.unavailable"),
                view.getSchemaInputComponent()
            )
        }

        return try {
            schemaDataGenerationService.validateSchemaText(schemaText)
            null
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (cancellationException: ProcessCanceledException) {
            throw cancellationException
        } catch (generationException: JsonSchemaGenerationException) {
            resolveErrorOffset(schemaText, generationException.jsonPointer, generationException.cause)
                ?.let(view::navigateToOffset)
            val pointerSuffix = generationException.jsonPointer
                ?.takeIf { it.isNotBlank() && it != "#" }
                ?.let { " ($it)" }
                .orEmpty()
            ValidationInfo(
                (generationException.message ?: LocalizationBundle.message("validation.error.schema.invalid")) + pointerSuffix,
                view.getSchemaInputComponent()
            )
        } catch (exception: Exception) {
            ValidationInfo(
                LocalizationBundle.message("validation.error.schema.invalid"),
                view.getSchemaInputComponent()
            )
        }
    }

    fun getDraft(): SchemaDraft = SchemaDraft(getConfig(), view.schemaUrlInput)

    fun getConfig(): JsonGenerationConfig {
        val schemaPropertyGenerationMode = view.getSchemaPropertyGenerationMode()
        val isCommentedMode = schemaPropertyGenerationMode == SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL_COMMENTED
        return JsonGenerationConfig(
            generationMode = JsonGenerationMode.SCHEMA,
            isJson5 = view.isJson5Selected() || isCommentedMode,
            schemaText = view.getSchemaText(),
            schemaOutputCount = view.getSchemaOutputCountText().toIntOrNull()?.coerceIn(1, 100)
                ?: initialConfig.schemaOutputCount,
            schemaPropertyGenerationMode = schemaPropertyGenerationMode,
            schemaRetrievalUri = schemaRetrievalUri
        )
    }

    fun dispose() {
        isDisposed = true
        schemaStoreFilterJob?.cancel()
        cancelSchemaLoad()
        coroutineScope.cancel()
        view.dispose()
    }

    private fun ensureSchemaStoreCatalogLoaded() {
        if (isDisposed) return
        if (schemaStoreCatalogState == SchemaStoreCatalogState.READY && schemaStoreCatalogItems.isNotEmpty()) {
            return
        }
        schemaStoreCatalogService.getCachedCatalogOrNull()?.let { cachedItems ->
            hasStartedCatalogLoad = true
            schemaStoreCatalogItems = cachedItems
            schemaStoreCatalogState = SchemaStoreCatalogState.READY
            filterSchemaStoreCatalogItemsByInput()
            return
        }
        if (hasStartedCatalogLoad && schemaStoreCatalogState == SchemaStoreCatalogState.LOADING) {
            return
        }
        loadSchemaStoreCatalog()
    }

    private fun loadSchemaStoreCatalog() {
        hasStartedCatalogLoad = true
        schemaStoreCatalogState = SchemaStoreCatalogState.LOADING
        view.updateSchemaUrlSuggestions(
            schemaUrlSuggestionItems = listOf(
                SchemaUrlComboBoxItem.StatusEntry(
                    LocalizationBundle.message("dialog.generate.json.schema.store.loading")
                )
            ),
            editorText = view.getSchemaUrlEditorText(),
            showPopupWhenAvailable = false
        )

        coroutineScope.launch {
            if (isDisposed) return@launch
            try {
                val parsedSchemaStoreCatalogItems = schemaStoreCatalogService.getCatalog()

                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (isDisposed || project.isDisposed) return@withContext
                    schemaStoreCatalogItems = parsedSchemaStoreCatalogItems
                    schemaStoreCatalogState = SchemaStoreCatalogState.READY
                    filterSchemaStoreCatalogItemsByInput()
                }
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            } catch (cancellationException: ProcessCanceledException) {
                throw cancellationException
            } catch (exception: Exception) {
                LOG.warn("Failed to load SchemaStore catalog.", exception)
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (isDisposed || project.isDisposed) return@withContext
                    schemaStoreCatalogItems = emptyList()
                    schemaStoreCatalogState = SchemaStoreCatalogState.FAILED
                    view.updateSchemaUrlSuggestions(
                        schemaUrlSuggestionItems = listOf(
                            SchemaUrlComboBoxItem.StatusEntry(
                                LocalizationBundle.message("dialog.generate.json.schema.store.unavailable")
                            )
                        ),
                        editorText = view.getSchemaUrlEditorText(),
                        showPopupWhenAvailable = false
                    )
                }
            }
        }
    }

    private fun filterSchemaStoreCatalogItemsByInput() {
        if (schemaStoreCatalogState != SchemaStoreCatalogState.READY || isDisposed) {
            return
        }

        val editorText = view.getSchemaUrlEditorText()
        val catalogItems = schemaStoreCatalogItems
        schemaStoreFilterJob?.cancel()
        schemaStoreFilterJob = coroutineScope.launch {
            delay(SCHEMA_STORE_FILTER_DEBOUNCE_MS)

            // 무거운 필터링(토큰 분해 + Levenshtein + 정렬)은 Default에서 계산하고, EDT에는 UI 반영만 남긴다.
            val filteredSchemaStoreCatalogItems = withContext(Dispatchers.Default) {
                filterSchemaStoreCatalogItems(catalogItems, editorText)
            }

            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (isDisposed || project.isDisposed) return@withContext
                if (schemaStoreCatalogState != SchemaStoreCatalogState.READY) return@withContext
                if (view.getSchemaUrlEditorText() != editorText) return@withContext

                if (filteredSchemaStoreCatalogItems.isEmpty()) {
                    view.updateSchemaUrlSuggestions(
                        schemaUrlSuggestionItems = listOf(
                            SchemaUrlComboBoxItem.StatusEntry(
                                LocalizationBundle.message("dialog.generate.json.schema.store.no.match")
                            )
                        ),
                        editorText = editorText,
                        showPopupWhenAvailable = true
                    )
                    return@withContext
                }

                view.updateSchemaUrlSuggestions(
                    schemaUrlSuggestionItems = filteredSchemaStoreCatalogItems.map { schemaStoreCatalogItem ->
                        SchemaUrlComboBoxItem.CatalogEntry(schemaStoreCatalogItem)
                    },
                    editorText = editorText,
                    showPopupWhenAvailable = true
                )
            }
        }
    }

    private suspend fun filterSchemaStoreCatalogItems(
        catalogItems: List<SchemaStoreCatalogItem>,
        editorText: String
    ): List<SchemaStoreCatalogItem> {
        val normalizedFilterKeyword = editorText.trim().lowercase()
        return if (normalizedFilterKeyword.isBlank()) {
            catalogItems
        } else {
            catalogItems
                .mapNotNull { schemaStoreCatalogItem ->
                    currentCoroutineContext().ensureActive()
                    calculateSearchScore(schemaStoreCatalogItem, normalizedFilterKeyword)?.let { searchScore ->
                        schemaStoreCatalogItem to searchScore
                    }
                }
                .sortedWith(
                    compareByDescending<Pair<SchemaStoreCatalogItem, Int>> { it.second }
                        .thenBy { it.first.name.length }
                        .thenBy { it.first.name.lowercase() }
                )
                .map { it.first }
        }
    }

    private fun calculateSearchScore(
        schemaStoreCatalogItem: SchemaStoreCatalogItem,
        searchKeyword: String
    ): Int? {
        val normalizedName = schemaStoreCatalogItem.name.lowercase()
        val normalizedUrl = schemaStoreCatalogItem.url.lowercase()

        var bestSearchScore = 0

        if (normalizedName == searchKeyword) {
            bestSearchScore = maxOf(bestSearchScore, 10_000)
        }

        if (normalizedUrl == searchKeyword) {
            bestSearchScore = maxOf(bestSearchScore, 9_500)
        }

        if (normalizedName.startsWith(searchKeyword)) {
            bestSearchScore = maxOf(bestSearchScore, 9_000)
        }

        if (normalizedUrl.startsWith(searchKeyword)) {
            bestSearchScore = maxOf(bestSearchScore, 8_500)
        }

        val nameContainsPosition = normalizedName.indexOf(searchKeyword)
        if (nameContainsPosition >= 0) {
            bestSearchScore = maxOf(bestSearchScore, 8_000 - nameContainsPosition.coerceAtMost(500))
        }

        val urlContainsPosition = normalizedUrl.indexOf(searchKeyword)
        if (urlContainsPosition >= 0) {
            bestSearchScore = maxOf(bestSearchScore, 7_500 - urlContainsPosition.coerceAtMost(500))
        }

        val fuzzyNameSearchScore = calculateBestTokenSimilarityScore(
            text = normalizedName,
            searchKeyword = searchKeyword,
            baseScore = 6_000
        )
        if (fuzzyNameSearchScore > 0) {
            bestSearchScore = maxOf(bestSearchScore, fuzzyNameSearchScore)
        }

        val fuzzyUrlSearchScore = calculateBestTokenSimilarityScore(
            text = normalizedUrl,
            searchKeyword = searchKeyword,
            baseScore = 5_500
        )
        if (fuzzyUrlSearchScore > 0) {
            bestSearchScore = maxOf(bestSearchScore, fuzzyUrlSearchScore)
        }

        return bestSearchScore.takeIf { it > 0 }
    }

    private fun calculateBestTokenSimilarityScore(
        text: String,
        searchKeyword: String,
        baseScore: Int
    ): Int {
        if (searchKeyword.length < MINIMUM_SEARCH_LENGTH_FOR_FUZZY_MATCHING) {
            return 0
        }

        val searchTokens = extractSearchTokens(text)
        if (searchTokens.isEmpty()) {
            return 0
        }

        var bestSimilaritySearchScore = 0
        searchTokens.forEach { searchToken ->
            val maximumLength = maxOf(searchToken.length, searchKeyword.length)
            if (minOf(searchToken.length, searchKeyword.length) < maximumLength * MINIMUM_TOKEN_SIMILARITY) {
                return@forEach
            }

            val editDistance = calculateLevenshteinDistance(searchToken, searchKeyword)
            val similarityRatio = 1.0 - (editDistance.toDouble() / maximumLength.toDouble())
            if (similarityRatio >= MINIMUM_TOKEN_SIMILARITY) {
                val similaritySearchScore = baseScore + (similarityRatio * 1_000).toInt()
                bestSimilaritySearchScore = maxOf(bestSimilaritySearchScore, similaritySearchScore)
            }
        }

        return bestSimilaritySearchScore
    }

    private fun extractSearchTokens(text: String): List<String> {
        return text.split(SEARCH_TOKEN_SEPARATOR_REGEX)
            .map { rawToken -> rawToken.trim() }
            .filter { token -> token.isNotBlank() }
    }

    private fun calculateLevenshteinDistance(firstText: String, secondText: String): Int {
        if (firstText == secondText) {
            return 0
        }
        if (firstText.isEmpty()) {
            return secondText.length
        }
        if (secondText.isEmpty()) {
            return firstText.length
        }

        var previousDistanceRow = IntArray(secondText.length + 1) { index -> index }
        var currentDistanceRow = IntArray(secondText.length + 1)

        for (firstTextIndex in 1..firstText.length) {
            currentDistanceRow[0] = firstTextIndex
            for (secondTextIndex in 1..secondText.length) {
                val substitutionCost = if (firstText[firstTextIndex - 1] == secondText[secondTextIndex - 1]) 0 else 1
                currentDistanceRow[secondTextIndex] = minOf(
                    currentDistanceRow[secondTextIndex - 1] + 1,
                    previousDistanceRow[secondTextIndex] + 1,
                    previousDistanceRow[secondTextIndex - 1] + substitutionCost
                )
            }

            val nextPreviousDistanceRow = previousDistanceRow
            previousDistanceRow = currentDistanceRow
            currentDistanceRow = nextPreviousDistanceRow
        }

        return previousDistanceRow[secondText.length]
    }

    private fun clearSchemaUrlInput() {
        if (view.schemaUrlInput.text.isEmpty()) return
        view.clearSchemaUrlInput()
        filterSchemaStoreCatalogItemsByInput()
    }

    private fun cancelSchemaLoad() {
        schemaLoadSequence++
        schemaLoadJob?.cancel()
        schemaLoadJob = null
        if (isLoadingFromUrl && !isDisposed) view.setUrlLoading(false)
        isLoadingFromUrl = false
    }

    private fun handleLoadOrCancelSchemaFromUrl() {
        if (isLoadingFromUrl) {
            cancelSchemaLoad()
            return
        }
        view.clearUrlError()
        val schemaUrl = view.schemaUrlInput.url
        if (schemaUrl.isBlank()) {
            showSchemaUrlError(LocalizationBundle.message("dialog.generate.json.schema.url.empty"))
            return
        }
        if (!schemaUrl.startsWith("http://", true) && !schemaUrl.startsWith("https://", true)) {
            showSchemaUrlError(LocalizationBundle.message("dialog.generate.json.schema.url.invalid"))
            return
        }

        loadSchemaSource(fromUrl = true) {
            val context = currentCoroutineContext()
            val response = JsonHttpConnection.fetchSchema(schemaUrl) { context.ensureActive() }
            if (response.text.isBlank()) {
                throw IOException(LocalizationBundle.message("dialog.generate.json.schema.url.fetch.empty"))
            }
            SchemaSource(response.text, response.finalUrl)
        }
    }

    private fun loadSchemaFromFile() {
        cancelSchemaLoad()
        view.clearUrlError()
        val chooserSequence = schemaLoadSequence
        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withFileFilter { file -> file.extension.equals("json", ignoreCase = true) }

        FileChooser.chooseFile(descriptor, project, null) { virtualFile ->
            if (!isCurrentLoad(chooserSequence)) return@chooseFile
            loadSchemaSource(fromUrl = false) {
                val fileUri = try {
                    virtualFile.toNioPath().toUri().toString()
                } catch (_: UnsupportedOperationException) {
                    virtualFile.url
                }
                val bytes = virtualFile.contentsToByteArray()
                currentCoroutineContext().ensureActive()
                SchemaSource(String(bytes, virtualFile.charset), fileUri)
            }
        }
    }

    internal fun loadSchemaFromCurrentTab(currentJson: String?) {
        cancelSchemaLoad()
        view.clearUrlError()
        if (currentJson.isNullOrBlank()) {
            showSchemaUrlError(LocalizationBundle.message("dialog.generate.json.schema.load.tab.empty"))
            return
        }
        applySchemaSource(SchemaSource(currentJson, null), fromUrl = false)
    }

    internal data class SchemaSource(val text: String, val retrievalUri: String?)

    internal fun loadSchemaSource(fromUrl: Boolean, readSource: suspend () -> SchemaSource) {
        cancelSchemaLoad()
        val sequence = schemaLoadSequence
        isLoadingFromUrl = fromUrl
        if (fromUrl) view.setUrlLoading(true)
        val modality = ModalityState.stateForComponent(view.component)
        schemaLoadJob = coroutineScope.launch(Dispatchers.EDT + modality.asContextElement()) {
            try {
                val source = withContext(Dispatchers.IO) {
                    val loaded = readSource()
                    currentCoroutineContext().ensureActive()
                    loaded.copy(text = StringUtil.convertLineSeparators(loaded.text))
                }
                if (isCurrentLoad(sequence)) applySchemaSource(source, fromUrl)
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            } catch (cancellationException: ProcessCanceledException) {
                throw cancellationException
            } catch (exception: Exception) {
                if (isCurrentLoad(sequence)) {
                    showSchemaUrlError(exception.message ?: LocalizationBundle.message("dialog.generate.json.schema.url.fetch.failed"))
                }
            } finally {
                if (isCurrentLoad(sequence)) {
                    schemaLoadJob = null
                    isLoadingFromUrl = false
                    if (fromUrl) view.setUrlLoading(false)
                }
            }
        }
    }

    private fun isCurrentLoad(sequence: Long): Boolean =
        !isDisposed && !project.isDisposed && sequence == schemaLoadSequence

    private fun applySchemaSource(source: SchemaSource, fromUrl: Boolean) {
        WriteCommandAction.runWriteCommandAction(project) {
            view.setSchemaEditorText(source.text, fromUrl)
            schemaRetrievalUri = source.retrievalUri
        }
        if (!fromUrl) clearSchemaUrlInput()
        view.clearUrlError()
    }

    private fun resolveErrorOffset(schemaText: String, jsonPointer: String?, cause: Throwable?): Int? {
        val processingException = cause as? JsonProcessingException
        val location = processingException?.location
        if (location != null) {
            if (location.charOffset >= 0) {
                return location.charOffset.toInt()
            }
            if (location.lineNr > 0) {
                return lineColumnToOffset(schemaText, location.lineNr, location.columnNr.coerceAtLeast(1))
            }
        }
        return findJsonPointerOffset(schemaText, jsonPointer)
    }

    private fun findJsonPointerOffset(schemaText: String, jsonPointer: String?): Int? {
        val normalized = jsonPointer?.trim()?.removePrefix("#") ?: return null
        if (normalized.isEmpty() || normalized == "/") return 0
        if (!normalized.startsWith("/")) return null

        val targetSegments = normalized.substring(1).split("/").map { segment ->
            segment.replace("~1", "/").replace("~0", "~")
        }
        val mapper = service<JsonObjectMapperService>().standardObjectMapper
        return try {
            mapper.factory.createParser(schemaText).use { parser ->
                val containerTypes = ArrayDeque<Boolean>() // true = object, false = array
                val pathSegments = ArrayDeque<String>()
                val arrayIndices = ArrayDeque<Int>()
                var pendingFieldName: String? = null

                while (true) {
                    val token = parser.nextToken() ?: break
                    when (token) {
                        JsonToken.FIELD_NAME -> {
                            pendingFieldName = parser.currentName()
                            val candidatePath = pathSegments.toList() + pendingFieldName
                            if (candidatePath == targetSegments) {
                                return@use parser.currentTokenLocation().charOffset.toInt().coerceAtLeast(0)
                            }
                        }

                        JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                            val pushed = enterValue(containerTypes, pathSegments, arrayIndices, pendingFieldName)
                            pendingFieldName = null
                            if (pathSegments.toList() == targetSegments) {
                                return@use parser.currentTokenLocation().charOffset.toInt().coerceAtLeast(0)
                            }
                            val isObject = token == JsonToken.START_OBJECT
                            containerTypes.addLast(isObject)
                            if (!isObject) {
                                arrayIndices.addLast(0)
                            }
                            if (!pushed && containerTypes.size == 1 && targetSegments.isEmpty()) {
                                return@use parser.currentTokenLocation().charOffset.toInt().coerceAtLeast(0)
                            }
                        }

                        JsonToken.END_OBJECT, JsonToken.END_ARRAY -> {
                            if (containerTypes.isNotEmpty()) {
                                val wasObject = containerTypes.removeLast()
                                if (!wasObject && arrayIndices.isNotEmpty()) {
                                    arrayIndices.removeLast()
                                }
                            }
                            if (pathSegments.isNotEmpty()) {
                                pathSegments.removeLast()
                            }
                        }

                        else -> {
                            val pushed = enterValue(containerTypes, pathSegments, arrayIndices, pendingFieldName)
                            pendingFieldName = null
                            if (pathSegments.toList() == targetSegments) {
                                return@use parser.currentTokenLocation().charOffset.toInt().coerceAtLeast(0)
                            }
                            if (pushed && pathSegments.isNotEmpty()) {
                                pathSegments.removeLast()
                            }
                        }
                    }
                }
                null
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun enterValue(
        containerTypes: ArrayDeque<Boolean>,
        pathSegments: ArrayDeque<String>,
        arrayIndices: ArrayDeque<Int>,
        pendingFieldName: String?,
    ): Boolean {
        val parentIsObject = containerTypes.lastOrNull() ?: return false
        return if (parentIsObject) {
            if (pendingFieldName != null) {
                pathSegments.addLast(pendingFieldName)
                true
            } else {
                false
            }
        } else {
            val nextIndex = arrayIndices.removeLast()
            arrayIndices.addLast(nextIndex + 1)
            pathSegments.addLast(nextIndex.toString())
            true
        }
    }

    private fun lineColumnToOffset(text: String, lineNumber: Int, columnNumber: Int): Int {
        var currentLine = 1
        var index = 0
        while (index < text.length && currentLine < lineNumber) {
            if (text[index] == '\n') currentLine++
            index++
        }
        return (index + (columnNumber - 1)).coerceIn(0, text.length)
    }

    private fun showSchemaUrlError(errorMessage: String) {
        view.showUrlError(errorMessage)
    }

    companion object {
        private val SEARCH_TOKEN_SEPARATOR_REGEX = Regex("[^a-z0-9]+")
        private const val MINIMUM_SEARCH_LENGTH_FOR_FUZZY_MATCHING = 3
        private const val MINIMUM_TOKEN_SIMILARITY = 0.6
        private const val SCHEMA_STORE_FILTER_DEBOUNCE_MS = 250L
    }
}
