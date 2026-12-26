package com.livteam.jsoninja.services

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonLocation
import com.fasterxml.jackson.core.JsonProcessingException
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.diff.util.Side
import com.intellij.json.JsonFileType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.BasicUndoableAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VirtualFile
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.actions.RenameJsonDiffTitlesAction
import com.livteam.jsoninja.actions.RestoreJsonDiffSortAction
import com.livteam.jsoninja.actions.SelectJsonDiffSortModeAction
import com.livteam.jsoninja.actions.SortJsonDiffKeysOnceAction
import com.livteam.jsoninja.actions.SwapJsonDiffSidesAction
import com.livteam.jsoninja.actions.SwitchJsonDiffDisplayModeAction
import com.livteam.jsoninja.actions.ToggleJsonDiffArrayOrderAction
import com.livteam.jsoninja.actions.ToggleJsonDiffAutoSortAction
import com.livteam.jsoninja.diff.JsonDiffKeys
import com.livteam.jsoninja.diff.JsonDiffSession
import com.livteam.jsoninja.model.JsonDiffAlignmentOptions
import com.livteam.jsoninja.model.JsonDiffAlignmentStatus
import com.livteam.jsoninja.model.JsonDiffDisplayMode
import com.livteam.jsoninja.model.JsonDiffSortMode
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.diff.JsonDiffTitlesDialog
import com.livteam.jsoninja.ui.diff.JsonDiffVirtualFile
import com.livteam.jsoninja.ui.diff.JsonDiffWindowDialog
import com.livteam.jsoninja.ui.dialog.LargeFileWarningDialog
import com.livteam.jsoninja.utils.utf8SizeBytes
import java.awt.Component
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

@Service(Service.Level.PROJECT)
class JsonDiffService(private val project: Project) : Disposable {

    private val LOG = logger<JsonDiffService>()
    private val formatterService by lazy { project.service<JsonFormatterService>() }
    private val objectMapperService by lazy { service<JsonObjectMapperService>() }
    private val alignmentService by lazy { project.service<JsonDiffAlignmentService>() }
    private val coroutineScopeService by lazy { project.service<JsoninjaCoroutineScopeService>() }

    private data class ActiveDiffContext(
        var displayMode: JsonDiffDisplayMode,
        val session: JsonDiffSession,
        var editorTabFile: JsonDiffVirtualFile? = null,
        var windowDialog: JsonDiffWindowDialog? = null
    )

    /**
     * 같은 시점에 읽은 양쪽 텍스트와 Document stamp
     */
    private data class DiffPairCapture(
        val leftText: String,
        val rightText: String,
        val leftStamp: Long,
        val rightStamp: Long
    )

    private var activeDiffContext: ActiveDiffContext? = null

    private var openSequence = 0L
    private var openJob: Job? = null

    private fun cancelPendingOpen() {
        openSequence++
        openJob?.cancel()
        openJob = null
    }

    fun openDiff(
        displayMode: JsonDiffDisplayMode,
        currentJson: String?,
        defaultSortKeys: Boolean,
        isSourceCurrent: () -> Boolean = { true },
        onInvalidJson: (() -> Unit)? = null
    ) {
        if (project.isDisposed) return
        cancelPendingOpen()
        activeDiffContext?.let { releaseIfClosed(it) }
        val context = activeDiffContext
        if (context != null && currentJson.isNullOrBlank() && onInvalidJson == null) {
            openCurrentHost(context)
            return
        }

        val sequence = openSequence
        val session = context?.session
        val generation = session?.currentGeneration
        val leftStamp = session?.leftDocument?.modificationStamp
        val rightStamp = session?.rightDocument?.modificationStamp
        val leftJson = currentJson ?: "{}"
        val sortKeys = if (session != null) usesSortedInput(session) else defaultSortKeys
        fun isCurrent(): Boolean = !project.isDisposed && sequence == openSequence &&
            activeDiffContext === context && isSourceCurrent() &&
            (context == null || (hasOpenHost(context) && !context.session.isClosed &&
                context.session.currentGeneration == generation &&
                context.session.leftDocument.modificationStamp == leftStamp &&
                context.session.rightDocument.modificationStamp == rightStamp))

        openJob = coroutineScopeService.launch {
            val size = utf8SizeBytes(leftJson)
            val confirmed = withContext(Dispatchers.EDT) {
                isCurrent() && LargeFileWarningDialog.showWarningIfNeeded(project, size) && isCurrent()
            }
            if (!confirmed) return@launch
            if (onInvalidJson != null && !formatterService.isValidJson(leftJson)) {
                withContext(Dispatchers.EDT) { if (isCurrent()) onInvalidJson() }
                return@launch
            }

            val rightJson = if (session != null && sortKeys) readAction { session.rightDocument.text } else "{}"
            val (leftText, rightText) = withContext(Dispatchers.Default) {
                if (sortKeys && (alignmentService.hasDuplicateKeys(leftJson) || alignmentService.hasDuplicateKeys(rightJson))) {
                    leftJson to rightJson
                } else {
                    val preparedLeft = formatterService.formatJson(leftJson, JsonFormatState.PRETTIFY, sortKeys)
                    val preparedRight = if (session == null) prepareDiffText(rightJson, sortKeys) else rightJson
                    preparedLeft to preparedRight
                }
            }
            withContext(Dispatchers.EDT) {
                if (!isCurrent()) return@withContext
                val target = if (context == null) {
                    val newSession = JsonDiffSession(
                        createDiffDocument(leftText), createDiffDocument(rightText), defaultSortKeys, isPreparedInput = true
                    )
                    ActiveDiffContext(displayMode, newSession).also { activeDiffContext = it }
                } else {
                    replaceLeftInput(context.session, leftText)
                    if (getCurrentDisplayMode(context) != displayMode) {
                        closeOpenHosts(context)
                        context.displayMode = displayMode
                    }
                    context
                }
                openCurrentHost(target)
            }
        }
    }

    /**
     * Validates and formats JSON in a single operation to improve performance
     * @param json The JSON string to validate and format
     * @param semantic Whether to use semantic comparison (sorted keys)
     * @return Pair of (isValid, formattedJson) - formattedJson is null if invalid
     */
    fun validateAndFormat(json: String, semantic: Boolean): Pair<Boolean, String?> {
        return try {
            val formatState = if (semantic) JsonFormatState.PRETTIFY_SORTED else JsonFormatState.PRETTIFY
            val formatted = formatterService.tryFormatValidJson(json, formatState, semantic)
                ?: return Pair(false, null)
            Pair(true, formatted)
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (cancellationException: ProcessCanceledException) {
            throw cancellationException
        } catch (e: Exception) {
            Pair(false, null)
        }
    }

    fun createDiffRequest(
        leftJson: String,
        rightJson: String,
        title: String? = null,
        semantic: Boolean = false
    ): SimpleDiffRequest {
        val preservePair = semantic && (alignmentService.hasDuplicateKeys(leftJson) || alignmentService.hasDuplicateKeys(rightJson))
        val leftFinal = if (preservePair) leftJson else prepareDiffText(leftJson, semantic)
        val rightFinal = if (preservePair) rightJson else prepareDiffText(rightJson, semantic)

        return createDiffRequest(
            leftDocument = createDiffDocument(leftFinal),
            rightDocument = createDiffDocument(rightFinal),
            title = title,
            semantic = semantic
        )
    }

    fun createDiffRequest(
        leftDocument: Document,
        rightDocument: Document,
        title: String? = null,
        semantic: Boolean = false
    ): SimpleDiffRequest {
        val session = JsonDiffSession(leftDocument, rightDocument, shouldAutoSort = semantic)
        return createDiffRequest(session, title)
    }

    internal fun createDiffRequest(
        session: JsonDiffSession,
        title: String? = null
    ): SimpleDiffRequest {
        val diffTitle = title ?: LocalizationBundle.message("dialog.json.diff.title")
        val leftContent = createDiffContent(session.leftDocument)
        val rightContent = createDiffContent(session.rightDocument)

        val request = SimpleDiffRequest(
            diffTitle,
            leftContent,
            rightContent,
            session.getTitle(Side.LEFT),
            session.getTitle(Side.RIGHT)
        )

        request.putUserData(JsonDiffKeys.JSON_DIFF_REQUEST_MARKER, true)
        request.putUserData(JsonDiffKeys.JSON_DIFF_SORT_KEYS, session.shouldAutoSort)
        request.putUserData(JsonDiffKeys.JSON_DIFF_SESSION, session)
        // 양쪽 이름 변경은 viewer를 다시 만들지 않고 이 라벨에 반영해 Document와 정렬 상태를 유지한다.
        request.putUserData(
            DiffUserDataKeysEx.EDITORS_TITLE_CUSTOMIZER,
            session.createTitleCustomizers { side, sourceComponent ->
                openRenameTitlesDialog(session, side, sourceComponent)
            }
        )
        request.putUserData(
            DiffUserDataKeys.CONTEXT_ACTIONS,
            listOf(
                resolveContextAction(ACTION_ID_SORT_ONCE, ::SortJsonDiffKeysOnceAction),
                resolveContextAction(ACTION_ID_SORT_MODE, ::SelectJsonDiffSortModeAction),
                resolveContextAction(ACTION_ID_AUTO_SORT, ::ToggleJsonDiffAutoSortAction),
                resolveContextAction(ACTION_ID_ARRAY_ORDER, ::ToggleJsonDiffArrayOrderAction),
                resolveContextAction(ACTION_ID_RESTORE_SORT, ::RestoreJsonDiffSortAction),
                Separator.getInstance(),
                resolveContextAction(ACTION_ID_SWAP_SIDES, ::SwapJsonDiffSidesAction),
                resolveContextAction(ACTION_ID_RENAME_TITLES, ::RenameJsonDiffTitlesAction),
                resolveContextAction(ACTION_ID_SWITCH_DISPLAY_MODE, ::SwitchJsonDiffDisplayModeAction)
            )
        )

        return request
    }

    fun openRenameTitlesDialog(
        session: JsonDiffSession,
        initialFocusedSide: Side = Side.LEFT,
        parentComponent: Component? = null
    ) {
        if (project.isDisposed || session.isClosed) return

        val dialog = JsonDiffTitlesDialog(
            project = project,
            parentComponent = parentComponent,
            initialLeftTitle = session.getCustomTitle(Side.LEFT),
            initialRightTitle = session.getCustomTitle(Side.RIGHT),
            defaultLeftTitle = session.getDefaultTitle(Side.LEFT),
            defaultRightTitle = session.getDefaultTitle(Side.RIGHT),
            initialFocusedSide = initialFocusedSide
        )
        dialog.show()
        if (!dialog.isOK || session.isClosed) return

        session.changeTitles(dialog.leftTitle, dialog.rightTitle)
    }

    fun swapSides(session: JsonDiffSession, isHostActive: () -> Boolean) {
        if (project.isDisposed || session.isClosed || !isHostActive()) return

        session.invalidatePendingWork()
        session.clearRestoreSnapshot()

        WriteCommandAction.runWriteCommandAction(project, LocalizationBundle.message("action.diff.swap.sides"), null, {
            val leftText = session.leftDocument.text
            val originalOrder = session.originalArrayOrder()
            val newLeftText = originalOrder ?: session.rightDocument.text
            // Undo는 역순으로 실행되므로 문서 복원 후의 stamp에 원래 배열 순서를 다시 연결한다.
            UndoManager.getInstance(project).undoableActionPerformed(SwapSidesAction(session, originalOrder))
            if (leftText != newLeftText) setGuardedText(session.leftDocument, newLeftText)
            if (!session.rightDocument.charsSequence.contentEquals(leftText)) setGuardedText(session.rightDocument, leftText)
            session.rememberArrayOrder(null)
            session.swapTitles()
            session.swapValidationStates()
        })
        refreshValidationStatesAsync(session, isHostActive)
    }

    private class SwapSidesAction(
        session: JsonDiffSession,
        private val originalOrder: String?
    ) : BasicUndoableAction(session.leftDocument, session.rightDocument) {
        private val target = WeakReference(session)

        override fun undo() = swapState(originalOrder)

        override fun redo() = swapState(null)

        private fun swapState(order: String?) {
            val session = target.get()?.takeUnless { it.isClosed } ?: return
            session.invalidatePendingWork()
            session.rememberArrayOrder(order.takeIf { session.shouldIgnoreArrayOrder })
            session.swapTitles()
            session.swapValidationStates()
        }
    }

    fun getDisplayMode(session: JsonDiffSession): JsonDiffDisplayMode? {
        val context = activeDiffContext ?: return null
        if (context.session !== session || session.isClosed) return null
        return getCurrentDisplayMode(context)
    }

    fun canSwitchDisplayMode(session: JsonDiffSession): Boolean {
        val context = activeDiffContext ?: return false
        return context.session === session && !session.isClosed && !project.isDisposed
    }

    fun switchDisplayMode(session: JsonDiffSession) {
        val context = activeDiffContext ?: return
        if (project.isDisposed || context.session !== session || session.isClosed) return

        val nextMode = when (getCurrentDisplayMode(context)) {
            JsonDiffDisplayMode.EDITOR_TAB -> JsonDiffDisplayMode.WINDOW
            JsonDiffDisplayMode.WINDOW -> JsonDiffDisplayMode.EDITOR_TAB
        }

        cancelPendingOpen()
        session.invalidatePendingWork()
        closeOpenHosts(context)
        context.displayMode = nextMode
        openCurrentHost(context)
    }

    /**
     * 현재 선택된 정렬 기준을 한 번 적용합니다.
     */
    fun applySortOnce(
        session: JsonDiffSession,
        isHostActive: () -> Boolean,
        onUnavailable: (Side?) -> Unit
    ) {
        startManualSort(session, isHostActive, onUnavailable)
    }

    fun changeSortMode(
        session: JsonDiffSession,
        sortMode: JsonDiffSortMode,
        isHostActive: () -> Boolean,
        onUnavailable: (Side?) -> Unit
    ) {
        startManualSort(session, isHostActive, onUnavailable) { session.changeSortMode(sortMode) }
    }

    /**
     * 켜면 현재 선택을 한 번 적용한 뒤 이후 편집을 따라가고, 끄면 원본을 복원하지 않고 이후 정렬만 멈춥니다.
     */
    fun changeAutoSort(
        session: JsonDiffSession,
        isEnabled: Boolean,
        isHostActive: () -> Boolean,
        onUnavailable: (Side?) -> Unit
    ) {
        if (isEnabled) {
            startManualSort(session, isHostActive, onUnavailable) { session.changeAutoSort(true) }
        } else if (!project.isDisposed && !session.isClosed && isHostActive()) {
            session.changeAutoSort(false)
        }
    }

    fun changeIgnoreArrayOrder(
        session: JsonDiffSession,
        isEnabled: Boolean,
        isHostActive: () -> Boolean,
        onUnavailable: (Side?) -> Unit
    ) {
        if (isEnabled) {
            startManualSort(session, isHostActive, onUnavailable) { session.changeIgnoreArrayOrder(true) }
            return
        }
        if (project.isDisposed || session.isClosed || !isHostActive()) return
        session.changeIgnoreArrayOrder(false)
        val originalOrder = session.originalArrayOrder()
        if (originalOrder != null) {
            WriteCommandAction.runWriteCommandAction(project, LocalizationBundle.message("action.diff.ignore.array.order"), null, {
                if (session.originalArrayOrder() != null) setGuardedText(session.rightDocument, originalOrder)
            })
            session.clearRestoreSnapshot()
            refreshValidationStatesAsync(session, isHostActive)
        }
        session.rememberArrayOrder(null)
    }

    fun canRestoreSort(session: JsonDiffSession): Boolean {
        return session.getRestorableSnapshot() != null
    }

    /**
     * 마지막 수동 정렬 직전 텍스트를 양쪽에 한 번에 복원합니다.
     * 정렬 이후 편집이 있었으면 복원하지 않고, 복원 쓰기는 자동 정렬을 다시 일으키지 않습니다.
     */
    fun restoreSort(session: JsonDiffSession, isHostActive: () -> Boolean): Boolean {
        if (project.isDisposed || !isHostActive()) return false
        val snapshot = session.getRestorableSnapshot() ?: return false

        session.invalidatePendingWork()
        var isRestored = false
        WriteCommandAction.runWriteCommandAction(project, LocalizationBundle.message("action.diff.sort.restore"), null, {
            if (session.getRestorableSnapshot() !== snapshot) return@runWriteCommandAction

            if (!session.leftDocument.charsSequence.contentEquals(snapshot.leftText)) {
                setGuardedText(session.leftDocument, snapshot.leftText)
            }
            if (!session.rightDocument.charsSequence.contentEquals(snapshot.rightText)) {
                setGuardedText(session.rightDocument, snapshot.rightText)
                session.rememberArrayOrder(null)
            }
            isRestored = true
        })
        session.clearRestoreSnapshot()
        if (isRestored) {
            refreshValidationStatesAsync(session, isHostActive)
        }
        return isRestored
    }

    /**
     * diff viewer의 편집 이후 세션의 자동 정렬 정책을 최신 양쪽 텍스트에 적용합니다.
     *
     * @param changedSides 마지막 적용 이후 사용자가 편집한 쪽
     */
    suspend fun formatAutomatically(
        session: JsonDiffSession,
        changedSides: Set<Side>,
        isHostActive: () -> Boolean
    ) {
        formatAndValidateAutomatically(session, changedSides, changedSides, isHostActive)
    }

    internal suspend fun formatAndValidateAutomatically(
        session: JsonDiffSession,
        changedSides: Set<Side>,
        validationSides: Set<Side>,
        isHostActive: () -> Boolean,
        onApplied: () -> Unit = {}
    ) {
        if (changedSides.isEmpty() && validationSides.isEmpty()) return

        // generation을 먼저 읽어야 이후 옵션 변경이 적용 시점에 거부된다.
        val generation = session.currentGeneration
        val shouldAutoSort = session.shouldAutoSort
        val options = session.alignmentOptions
        val capture = readAction { capturePair(session) }

        var originalArrayOrder: String? = null
        val computed = try {
            withContext(Dispatchers.Default) {
                val formattedPair = if (changedSides.isNotEmpty()) {
                    formatAutomaticPair(capture, changedSides, shouldAutoSort, options) { originalArrayOrder = it }
                } else {
                    Pair(capture.leftText, capture.rightText)
                }
                val leftValidation = if (Side.LEFT in validationSides || Side.LEFT in changedSides) {
                    validateSideJson(formattedPair.first)
                } else {
                    null
                }
                val rightValidation = if (Side.RIGHT in validationSides || Side.RIGHT in changedSides) {
                    validateSideJson(formattedPair.second)
                } else {
                    null
                }
                Triple(formattedPair, leftValidation, rightValidation)
            }
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (cancellationException: ProcessCanceledException) {
            throw cancellationException
        } catch (exception: Exception) {
            LOG.warn("Automatic JSON diff formatting failed (${exception.javaClass.simpleName})")
            return
        }

        val (formattedPair, leftValidation, rightValidation) = computed
        withContext(Dispatchers.EDT) {
            if (!canApply(session, generation, capture, isHostActive)) return@withContext
            if (changedSides.isNotEmpty()) {
                applyPair(session, capture, formattedPair.first, formattedPair.second, null, originalArrayOrder)
            }
            leftValidation?.let { session.updateValidationState(Side.LEFT, it.isValid, it.errorMessage) }
            rightValidation?.let { session.updateValidationState(Side.RIGHT, it.isValid, it.errorMessage) }
            onApplied()
        }
    }

    private fun startManualSort(
        session: JsonDiffSession,
        isHostActive: () -> Boolean,
        onUnavailable: (Side?) -> Unit,
        changeOptions: () -> Unit = { session.invalidatePendingWork() }
    ) {
        if (project.isDisposed || session.isClosed || !isHostActive()) return
        val requestGeneration = session.currentGeneration
        val leftStamp = session.leftDocument.modificationStamp
        val rightStamp = session.rightDocument.modificationStamp
        if (!confirmLargeInput(session)) return
        if (project.isDisposed || !session.isCurrent(requestGeneration) || !isHostActive() ||
            leftStamp != session.leftDocument.modificationStamp || rightStamp != session.rightDocument.modificationStamp
        ) return

        changeOptions()
        val generation = session.currentGeneration
        val options = session.alignmentOptions

        session.manualSortJob = coroutineScopeService.launch {
            val capture = readAction { capturePair(session) }
            if (!session.isCurrent(generation) || capture.leftStamp != leftStamp || capture.rightStamp != rightStamp) return@launch
            var originalArrayOrder: String? = null
            val (result, leftValidation, rightValidation) = withContext(Dispatchers.Default) {
                val alignResult = alignmentService.align(capture.leftText, capture.rightText, options) { originalArrayOrder = it }
                val leftState = validateSideJson(alignResult.leftText)
                val rightState = validateSideJson(alignResult.rightText)
                Triple(alignResult, leftState, rightState)
            }

            withContext(Dispatchers.EDT) {
                if (!canApply(session, generation, capture, isHostActive)) return@withContext

                session.updateValidationState(Side.LEFT, leftValidation.isValid, leftValidation.errorMessage)
                session.updateValidationState(Side.RIGHT, rightValidation.isValid, rightValidation.errorMessage)

                when (result.status) {
                    JsonDiffAlignmentStatus.INVALID_INPUT -> {
                        val invalidSide = resolveInvalidSide(capture, leftValidation, rightValidation)
                        onUnavailable(invalidSide)
                    }
                    JsonDiffAlignmentStatus.NO_CHANGE -> Unit
                    JsonDiffAlignmentStatus.APPLIED -> {
                        val isApplied = applyPair(
                            session = session,
                            capture = capture,
                            leftText = result.leftText,
                            rightText = result.rightText,
                            commandName = LocalizationBundle.message("action.diff.sort.keys.once"),
                            originalArrayOrder = originalArrayOrder
                        )
                        if (isApplied) {
                            session.replaceRestoreSnapshot(
                                JsonDiffSession.RestoreSnapshot(
                                    leftText = capture.leftText,
                                    rightText = capture.rightText,
                                    sortedLeftStamp = session.leftDocument.modificationStamp,
                                    sortedRightStamp = session.rightDocument.modificationStamp
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun refreshValidationStatesAsync(session: JsonDiffSession, isHostActive: () -> Boolean) {
        coroutineScopeService.launch {
            val capture = readAction { capturePair(session) }
            val (leftValidation, rightValidation) = withContext(Dispatchers.Default) {
                validateSideJson(capture.leftText) to validateSideJson(capture.rightText)
            }
            withContext(Dispatchers.EDT) {
                if (project.isDisposed || !isHostActive() || session.isClosed) return@withContext
                if (session.leftDocument.modificationStamp == capture.leftStamp) {
                    session.updateValidationState(Side.LEFT, leftValidation.isValid, leftValidation.errorMessage)
                }
                if (session.rightDocument.modificationStamp == capture.rightStamp) {
                    session.updateValidationState(Side.RIGHT, rightValidation.isValid, rightValidation.errorMessage)
                }
            }
        }
    }

    internal fun validateSideJson(text: String): JsonDiffSession.SideValidationState {
        if (text.isBlank()) {
            return JsonDiffSession.SideValidationState(isValid = true, errorMessage = null)
        }

        val replacementResult = TemplatePlaceholderSupport.extractAndReplaceValuePlaceholders(text)
        if (!replacementResult.isSuccessful) {
            return JsonDiffSession.SideValidationState(
                isValid = false,
                errorMessage = LocalizationBundle.message("dialog.json.diff.invalid.json.format")
            )
        }

        val replacedText = replacementResult.replacedText
        if (isValidWithFactory(objectMapperService.standardJsonFactory, replacedText)) {
            return JsonDiffSession.SideValidationState(isValid = true, errorMessage = null)
        }

        val json5Error = validateWithFactory(objectMapperService.objectMapper.factory, replacedText)
            ?: return JsonDiffSession.SideValidationState(isValid = true, errorMessage = null)

        if (formatterService.containsEscapeCharacters(text)) {
            val unescapedText = formatterService.fullyUnescapeJson(text)
            if (unescapedText != text && formatterService.isValidJson(unescapedText)) {
                return JsonDiffSession.SideValidationState(isValid = true, errorMessage = null)
            }
        }

        return JsonDiffSession.SideValidationState(isValid = false, errorMessage = json5Error)
    }

    private fun isValidWithFactory(factory: JsonFactory, text: String): Boolean {
        return try {
            factory.createParser(text).use { parser ->
                if (parser.nextToken() == null) return false
                parser.skipChildren()
                parser.nextToken() == null
            }
        } catch (_: JsonProcessingException) {
            false
        }
    }

    private fun validateWithFactory(factory: JsonFactory, text: String): String? {
        return try {
            factory.createParser(text).use { parser ->
                if (parser.nextToken() == null) {
                    return LocalizationBundle.message("dialog.json.diff.invalid.json.format")
                }
                parser.skipChildren()
                if (parser.nextToken() != null) {
                    return "Unexpected trailing token"
                }
                null
            }
        } catch (e: JsonProcessingException) {
            val message = e.originalMessage?.lineSequence()?.firstOrNull()?.trim()
                ?: e.message?.lineSequence()?.firstOrNull()?.trim()
                ?: LocalizationBundle.message("dialog.json.diff.invalid.json.format")
            formatParseError(message, e.location)
        }
    }

    private fun formatParseError(message: String, location: JsonLocation?): String {
        if (location == null || location.lineNr <= 0) return message
        return if (location.columnNr > 0) {
            "Line ${location.lineNr}, col ${location.columnNr}: $message"
        } else {
            "Line ${location.lineNr}: $message"
        }
    }

    private fun resolveInvalidSide(
        capture: DiffPairCapture,
        leftValidation: JsonDiffSession.SideValidationState,
        rightValidation: JsonDiffSession.SideValidationState
    ): Side {
        return when {
            !leftValidation.isValid && rightValidation.isValid -> Side.LEFT
            leftValidation.isValid && !rightValidation.isValid -> Side.RIGHT
            capture.leftText.isBlank() && capture.rightText.isNotBlank() -> Side.LEFT
            capture.rightText.isBlank() && capture.leftText.isNotBlank() -> Side.RIGHT
            else -> Side.LEFT
        }
    }

    private fun resolveContextAction(actionId: String, fallback: () -> AnAction): AnAction {
        return ActionManager.getInstance()?.getAction(actionId) ?: fallback()
    }

    /**
     * 자동 정렬 정책별 결과를 계산합니다. 짝 정렬이 불가능하면 조용히 각 쪽의 기존 포맷팅으로 돌아갑니다.
     */
    private suspend fun formatAutomaticPair(
        capture: DiffPairCapture,
        changedSides: Set<Side>,
        shouldAutoSort: Boolean,
        options: JsonDiffAlignmentOptions,
        onArrayReordered: (String) -> Unit
    ): Pair<String, String> {
        val isLeftChanged = Side.LEFT in changedSides
        val isRightChanged = Side.RIGHT in changedSides
        val usesIndependentFormatting = !shouldAutoSort ||
            (options.sortMode == JsonDiffSortMode.KEY_ASCENDING && !options.shouldIgnoreArrayOrder)

        fun formatChangedSides(sortKeys: Boolean): Pair<String, String> {
            if (shouldAutoSort && (alignmentService.hasDuplicateKeys(capture.leftText) ||
                    alignmentService.hasDuplicateKeys(capture.rightText))
            ) return capture.leftText to capture.rightText
            return Pair(
                if (isLeftChanged) formatSide(capture.leftText, sortKeys) else capture.leftText,
                if (isRightChanged) formatSide(capture.rightText, sortKeys) else capture.rightText
            )
        }

        if (usesIndependentFormatting) return formatChangedSides(shouldAutoSort)

        val result = alignmentService.align(capture.leftText, capture.rightText, options, onArrayReordered)
        if (result.status == JsonDiffAlignmentStatus.INVALID_INPUT) {
            return formatChangedSides(options.sortMode == JsonDiffSortMode.KEY_ASCENDING)
        }
        val leftText = if (isLeftChanged && options.sortMode == JsonDiffSortMode.LEFT_ORDER) {
            formatSide(capture.leftText, false)
        } else result.leftText
        return leftText to result.rightText
    }

    private fun formatSide(text: String, sortKeys: Boolean): String {
        if (text.isBlank()) return text

        val formattedText = formatterService.formatJson(text, JsonFormatState.PRETTIFY, sortKeys)
        return if (equalsTrimmed(text, formattedText)) text else formattedText
    }

    private fun equalsTrimmed(originalText: String, targetText: String): Boolean {
        var start = 0
        var end = originalText.length
        while (start < end && originalText[start] <= ' ') start++
        while (end > start && originalText[end - 1] <= ' ') end--
        val trimmedLength = end - start
        return trimmedLength == targetText.length &&
            originalText.regionMatches(start, targetText, 0, trimmedLength)
    }

    private fun capturePair(session: JsonDiffSession): DiffPairCapture {
        return DiffPairCapture(
            leftText = session.leftDocument.text,
            rightText = session.rightDocument.text,
            leftStamp = session.leftDocument.modificationStamp,
            rightStamp = session.rightDocument.modificationStamp
        )
    }

    private fun isCapturedPairCurrent(session: JsonDiffSession, capture: DiffPairCapture): Boolean {
        return session.leftDocument.modificationStamp == capture.leftStamp &&
            session.rightDocument.modificationStamp == capture.rightStamp
    }

    private fun canApply(
        session: JsonDiffSession,
        generation: Long,
        capture: DiffPairCapture,
        isHostActive: () -> Boolean
    ): Boolean {
        return !project.isDisposed &&
            isHostActive() &&
            session.isCurrent(generation) &&
            isCapturedPairCurrent(session, capture)
    }

    /**
     * 양쪽 결과를 하나의 WriteCommandAction으로 적용합니다. 자기 쓰기가 자동 정렬을 다시 일으키지 않도록 guard를 둡니다.
     */
    private fun applyPair(
        session: JsonDiffSession,
        capture: DiffPairCapture,
        leftText: String,
        rightText: String,
        commandName: String?,
        originalArrayOrder: String?
    ): Boolean {
        val leftChange = leftText.takeIf { it != capture.leftText }
        val rightChange = rightText.takeIf { it != capture.rightText }
        if (leftChange == null && rightChange == null) return false

        var isApplied = false
        WriteCommandAction.runWriteCommandAction(project, commandName, null, {
            if (!isCapturedPairCurrent(session, capture)) return@runWriteCommandAction

            leftChange?.let { setGuardedText(session.leftDocument, it) }
            if (rightChange != null) {
                val baseline = session.originalArrayOrder() ?: originalArrayOrder
                setGuardedText(session.rightDocument, rightChange)
                session.rememberArrayOrder(baseline)
            }
            isApplied = true
        })
        return isApplied
    }

    private fun setGuardedText(document: Document, text: String) {
        document.putUserData(JsonDiffKeys.JSON_DIFF_CHANGE_GUARD, true)
        try {
            document.setText(text)
        } finally {
            document.putUserData(JsonDiffKeys.JSON_DIFF_CHANGE_GUARD, false)
        }
    }

    internal fun confirmLargeInput(session: JsonDiffSession): Boolean {
        val settings = JsoninjaSettingsState.getInstance(project)
        val maxLength = maxOf(session.leftDocument.textLength, session.rightDocument.textLength)
        if (!settings.showLargeFileWarning || maxLength * 3L < settings.largeFileThresholdMB * 1024L * 1024) return true
        val largestSize = maxOf(
            utf8SizeBytes(session.leftDocument.immutableCharSequence),
            utf8SizeBytes(session.rightDocument.immutableCharSequence)
        )
        return LargeFileWarningDialog.showWarningIfNeeded(project, largestSize)
    }

    private fun usesSortedInput(session: JsonDiffSession): Boolean {
        return session.shouldAutoSort && session.sortMode == JsonDiffSortMode.KEY_ASCENDING
    }

    private fun replaceLeftInput(session: JsonDiffSession, preparedLeftJson: String) {
        if (session.leftDocument.immutableCharSequence.contentEquals(preparedLeftJson)) return
        session.invalidatePendingWork()
        session.clearRestoreSnapshot()
        WriteCommandAction.runWriteCommandAction(project) {
            setGuardedText(session.leftDocument, preparedLeftJson)
        }
        refreshValidationStatesAsync(session) { activeDiffContext?.session === session }
    }

    private fun releaseIfClosed(context: ActiveDiffContext) {
        if (activeDiffContext !== context || hasOpenHost(context)) return
        cancelPendingOpen()
        activeDiffContext = null
        context.session.close()
    }

    private fun hasOpenHost(diffContext: ActiveDiffContext): Boolean {
        return isEditorTabOpen(diffContext) || isWindowOpen(diffContext)
    }

    private fun getCurrentDisplayMode(diffContext: ActiveDiffContext): JsonDiffDisplayMode {
        return getOpenDisplayMode(diffContext) ?: diffContext.displayMode
    }

    private fun getOpenDisplayMode(diffContext: ActiveDiffContext): JsonDiffDisplayMode? {
        val isEditorTabOpen = isEditorTabOpen(diffContext)
        val isWindowOpen = isWindowOpen(diffContext)

        return when {
            isEditorTabOpen && !isWindowOpen -> JsonDiffDisplayMode.EDITOR_TAB
            isWindowOpen && !isEditorTabOpen -> JsonDiffDisplayMode.WINDOW
            isEditorTabOpen && isWindowOpen -> diffContext.displayMode
            else -> null
        }
    }

    private fun isEditorTabOpen(diffContext: ActiveDiffContext): Boolean {
        val diffFile = diffContext.editorTabFile ?: return false
        return FileEditorManager.getInstance(project).isFileOpen(diffFile)
    }

    private fun isWindowOpen(diffContext: ActiveDiffContext): Boolean {
        return diffContext.windowDialog?.isOpen() == true
    }

    private fun openCurrentHost(diffContext: ActiveDiffContext) {
        when (diffContext.displayMode) {
            JsonDiffDisplayMode.EDITOR_TAB -> openEditorTab(diffContext)
            JsonDiffDisplayMode.WINDOW -> openWindowDialog(diffContext)
        }
    }

    private fun closeOpenHosts(diffContext: ActiveDiffContext) {
        // Detach before closing: synchronous or delayed close callbacks belong to the old host.
        val file = diffContext.editorTabFile
        val windowDialog = diffContext.windowDialog
        diffContext.editorTabFile = null
        diffContext.windowDialog = null
        if (file != null) FileEditorManager.getInstance(project).closeFile(file)
        if (windowDialog != null && !windowDialog.isDisposed) {
            windowDialog.close(DialogWrapper.CANCEL_EXIT_CODE)
        }
    }

    private val tabFilesManager by lazy {
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                val context = activeDiffContext ?: return
                if (file === context.editorTabFile && !project.isDisposed && !source.isFileOpen(file)) {
                    context.editorTabFile = null
                    releaseIfClosed(context)
                }
            }
        })
        DiffEditorTabFilesManager.getInstance(project)
    }

    private fun openEditorTab(diffContext: ActiveDiffContext) {
        val diffFile = diffContext.editorTabFile ?: JsonDiffVirtualFile(
            project = project,
            diffService = this,
            session = diffContext.session
        ).also { diffContext.editorTabFile = it }

        tabFilesManager.showDiffFile(diffFile, true)
    }

    private fun openWindowDialog(diffContext: ActiveDiffContext) {
        val existingDialog = diffContext.windowDialog
        if (existingDialog != null && existingDialog.isOpen()) {
            existingDialog.showOrFocus()
            return
        }

        val dialog = JsonDiffWindowDialog(
            project = project,
            diffRequest = createDiffRequest(diffContext.session),
            onClosed = { closedDialog ->
                if (diffContext.windowDialog === closedDialog) {
                    diffContext.windowDialog = null
                    releaseIfClosed(diffContext)
                }
            }
        )

        diffContext.windowDialog = dialog
        dialog.showOrFocus()
    }

    private fun createDiffDocument(initialText: String): Document {
        return EditorFactory.getInstance().createDocument(initialText)
    }

    private fun prepareDiffText(json: String, semantic: Boolean): String {
        val (isValid, formattedJson) = validateAndFormat(json, semantic)
        return if (isValid && formattedJson != null) formattedJson else json
    }

    private fun createDiffContent(document: Document): com.intellij.diff.contents.DocumentContent {
        val json5FileType = FileTypeManager.getInstance().getFileTypeByExtension("json5")
        val fileType = if (json5FileType is UnknownFileType) JsonFileType.INSTANCE else json5FileType
        return DiffContentFactory.getInstance().create(project, document, fileType)
    }

    override fun dispose() {
        cancelPendingOpen()
        val context = activeDiffContext ?: return
        activeDiffContext = null
        context.session.close()
        val dialog = context.windowDialog
        context.windowDialog = null
        context.editorTabFile = null

        if (dialog != null && !dialog.isDisposed) {
            val closeDialog = {
                if (!dialog.isDisposed) {
                    dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                }
            }
            val application = ApplicationManager.getApplication()
            if (application == null || application.isDispatchThread) {
                closeDialog()
            } else {
                application.invokeLater(closeDialog, ModalityState.any())
            }
        }
    }

    private companion object {
        const val ACTION_ID_SORT_ONCE = "com.livteam.jsoninja.action.SortJsonDiffKeysOnceAction"
        const val ACTION_ID_SORT_MODE = "com.livteam.jsoninja.action.SelectJsonDiffSortModeAction"
        const val ACTION_ID_AUTO_SORT = "com.livteam.jsoninja.action.ToggleJsonDiffAutoSortAction"
        const val ACTION_ID_ARRAY_ORDER = "com.livteam.jsoninja.action.ToggleJsonDiffArrayOrderAction"
        const val ACTION_ID_RESTORE_SORT = "com.livteam.jsoninja.action.RestoreJsonDiffSortAction"
        const val ACTION_ID_SWAP_SIDES = "com.livteam.jsoninja.action.SwapJsonDiffSidesAction"
        const val ACTION_ID_RENAME_TITLES = "com.livteam.jsoninja.action.RenameJsonDiffTitlesAction"
        const val ACTION_ID_SWITCH_DISPLAY_MODE = "com.livteam.jsoninja.action.SwitchJsonDiffDisplayModeAction"
    }
}
