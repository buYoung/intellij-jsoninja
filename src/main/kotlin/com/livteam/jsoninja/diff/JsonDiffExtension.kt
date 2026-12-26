package com.livteam.jsoninja.diff

import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.EditorDiffViewer
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.util.Side
import com.intellij.json.JsonFileType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.livteam.jsoninja.services.JsonDiffService
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 자동 JSON 포맷팅을 제공하는 JSON diff viewer extension.
 *
 * 이 extension은 diff viewer에서 JSON content를 감지하고 다음 성능 최적화를 포함한
 * 자동 포맷팅을 적용합니다:
 * - 조기 종료를 통한 빠른 JSON content 감지
 * - memory leak 방지를 위한 document별 감지 결과 cache
 * - 과도한 처리를 방지하는 debounced 포맷팅
 * - 재진입 update 보호
 *
 * 정렬 선택은 viewer 생성 시점 값이 아니라 request의 [JsonDiffSession]에서 매번 읽습니다.
 *
 * Threading: document 변경은 EDT의 WriteCommandAction에서 수행합니다.
 * 무거운 JSON parsing은 background coroutine으로 이동됩니다.
 */
class JsonDiffExtension : DiffExtension() {

    private object Constants {
        const val DEBOUNCE_DELAY = 300L // milliseconds
        const val SMALL_EDIT_THRESHOLD = 3 // characters
        val CHANGE_GUARD_KEY = JsonDiffKeys.JSON_DIFF_CHANGE_GUARD
    }

    private data class EditorContentSnapshot(
        val fileName: String,
        val isJsonFileType: Boolean,
        val isBlank: Boolean,
        val startsWithJsonDelimiter: Boolean,
        val textToValidate: String?,
        val textLength: Int
    )

    companion object {
        private val LOG = Logger.getInstance(JsonDiffExtension::class.java)
    }

    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        // EditorDiffViewer(text diff)에만 적용
        if (viewer !is EditorDiffViewer) {
            LOG.debug("Skipping non-EditorDiffViewer: ${viewer.javaClass.simpleName}")
            return
        }

        if (request.getUserData(JsonDiffKeys.JSON_DIFF_REQUEST_MARKER) != true) {
            return
        }

        val editors = viewer.editors
        if (editors.size != 2) {
            LOG.debug("Skipping diff with ${editors.size} editors (expected 2)")
            return
        }

        // project와 service들 가져오기
        val project = context.project
        if (project == null) {
            LOG.debug("No project available in DiffContext, skipping JSON diff extension")
            return
        }

        val session = resolveSession(request, editors, JsoninjaSettingsState.getInstance(project))
        if (session.isClosed) return
        val isViewerDisposed = AtomicBoolean(false)
        Disposer.register(viewer) { isViewerDisposed.set(true) }

        // Managed sessions were confirmed and prepared before opening the host, including invalid/blank input.
        if (session.isPreparedInput) {
            installSessionAutoFormatter(project, session, editors, viewer, isViewerDisposed)
            return
        }
        if (!project.service<JsonDiffService>().confirmLargeInput(session)) return
        if (project.isDisposed || isViewerDisposed.get() || editors.any { it.isDisposed }) return

        val formatterService = project.service<JsonFormatterService>()
        val detectionCacheService = project.service<JsonDiffDetectionCacheService>()
        val projectName = project.name
        val detectionJob = project.service<JsoninjaCoroutineScopeService>().launch {
            if (project.isDisposed || isViewerDisposed.get()) return@launch

            val startTime = System.currentTimeMillis()
            val jsonContentResults = withContext(Dispatchers.Default) {
                editors.map { editor ->
                    isJsonContent(editor, formatterService, detectionCacheService, projectName)
                }
            }
            val detectionTime = System.currentTimeMillis() - startTime

            withContext(Dispatchers.EDT) {
                if (project.isDisposed || isViewerDisposed.get() || editors.any { it.isDisposed }) return@withContext

                if (LOG.isDebugEnabled) {
                    LOG.debug("JSON detection completed in ${detectionTime}ms for project '$projectName'")
                }

                val isJsonDiff = jsonContentResults.all { it }
                if (!isJsonDiff) {
                    LOG.debug("Not all editors contain JSON content, skipping JSON diff extension")
                    return@withContext
                }

                // 양쪽 document를 한 쌍으로 따라가는 listener 설치
                installSessionAutoFormatter(project, session, editors, viewer, isViewerDisposed)

                LOG.debug("JSON diff extension activated for project '$projectName' with ${editors.size} editors")
            }
        }
        Disposer.register(viewer) { detectionJob.cancel() }
    }

    /**
     * 빠르고 다단계 접근 방식을 사용하여 editor content가 JSON인지 판단합니다.
     * 최종 검증은 항상 요구사항대로 JsonFormatterService.isValidJson을 통해 진행됩니다.
     *
     * @param editor 확인할 editor
     * @param formatterService JSON 검증을 위한 service
     * @param detectionCacheService document별 감지 결과 cache service
     * @param projectName logging context를 위한 project 이름
     * @return content가 JSON으로 감지되면 true
     */
    private suspend fun isJsonContent(
        editor: Editor,
        formatterService: JsonFormatterService,
        detectionCacheService: JsonDiffDetectionCacheService,
        projectName: String
    ): Boolean {
        val document = editor.document
        val state = detectionCacheService.getDocumentState(document)

        // cached 감지 결과 먼저 확인
        if (state.detectionResult != JsonDiffDetectionCacheService.JsonDetectionResult.UNKNOWN) {
            LOG.debug("Using cached JSON detection result: ${state.detectionResult}")
            return state.detectionResult == JsonDiffDetectionCacheService.JsonDetectionResult.YES
        }

        var fileName = "<unknown>"
        var textLength = 0
        try {
            val snapshot = readAction {
                val virtualFile = editor.virtualFile
                val fileType = virtualFile?.fileType
                val fileExtension = virtualFile?.extension
                val isJson5 = fileType?.name?.equals("JSON5", ignoreCase = true) == true ||
                    fileType?.defaultExtension == "json5" ||
                    fileExtension?.equals("json5", ignoreCase = true) == true
                val isJsonFileType = fileType == JsonFileType.INSTANCE || isJson5
                val docLength = document.textLength
                if (isJsonFileType) {
                    EditorContentSnapshot(
                        fileName = virtualFile?.name ?: "<unknown>",
                        isJsonFileType = true,
                        isBlank = false,
                        startsWithJsonDelimiter = true,
                        textToValidate = null,
                        textLength = docLength
                    )
                } else {
                    val chars = document.immutableCharSequence
                    val firstNonWhitespaceIndex = findFirstNonWhitespaceIndex(chars)
                    val isBlank = firstNonWhitespaceIndex < 0
                    val startsWithDelimiter = !isBlank &&
                        (chars[firstNonWhitespaceIndex] == '{' || chars[firstNonWhitespaceIndex] == '[')
                    EditorContentSnapshot(
                        fileName = virtualFile?.name ?: "<unknown>",
                        isJsonFileType = false,
                        isBlank = isBlank,
                        startsWithJsonDelimiter = startsWithDelimiter,
                        textToValidate = if (startsWithDelimiter) chars.toString() else null,
                        textLength = docLength
                    )
                }
            }
            fileName = snapshot.fileName
            textLength = snapshot.textLength

            // 1단계: 빠른 경로 - 파일 타입 확인 (document.text 복사 없음)
            if (snapshot.isJsonFileType) {
                LOG.debug("File '$fileName' detected as JSON via file type")
                state.detectionResult = JsonDiffDetectionCacheService.JsonDetectionResult.YES
                return true
            }

            if (snapshot.isBlank) {
                LOG.debug("File '$fileName' is blank, not JSON")
                state.detectionResult = JsonDiffDetectionCacheService.JsonDetectionResult.NO
                return false
            }

            val textToValidate = snapshot.textToValidate
            if (!snapshot.startsWithJsonDelimiter || textToValidate == null) {
                LOG.debug("File '$fileName' does not start with JSON delimiters")
                state.detectionResult = JsonDiffDetectionCacheService.JsonDetectionResult.NO
                return false
            }

            // JsonFormatterService를 통한 필수 검증
            val isValid = formatterService.isValidJson(textToValidate)
            state.detectionResult = if (isValid) {
                JsonDiffDetectionCacheService.JsonDetectionResult.YES
            } else {
                JsonDiffDetectionCacheService.JsonDetectionResult.NO
            }

            if (LOG.isDebugEnabled) {
                LOG.debug("File '$fileName' JSON validation result: $isValid (project: '$projectName')")
            }

            return isValid

        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (cancellationException: ProcessCanceledException) {
            throw cancellationException
        } catch (e: OutOfMemoryError) {
            LOG.error("OutOfMemoryError during JSON detection for file '$fileName' ($textLength chars)", e)
            state.detectionResult = JsonDiffDetectionCacheService.JsonDetectionResult.NO
            return false
        } catch (e: Exception) {
            LOG.warn("Error during JSON detection for file '$fileName'", e)
            state.detectionResult = JsonDiffDetectionCacheService.JsonDetectionResult.NO
            return false
        }
    }

    /**
     * request에 담긴 세션을 사용합니다. 세션 없이 표시된 JSONinja request는 기존 Boolean 설정으로 임시 세션을 만듭니다.
     */
    private fun resolveSession(
        request: DiffRequest,
        editors: List<Editor>,
        settings: JsoninjaSettingsState
    ): JsonDiffSession {
        val leftDocument = editors[0].document
        val rightDocument = editors[1].document
        val requestSession = request.getUserData(JsonDiffKeys.JSON_DIFF_SESSION)
        if (requestSession != null &&
            requestSession.leftDocument === leftDocument &&
            requestSession.rightDocument === rightDocument
        ) {
            return requestSession
        }

        val shouldAutoSort = request.getUserData(JsonDiffKeys.JSON_DIFF_SORT_KEYS) ?: settings.diffSortKeys
        return JsonDiffSession(leftDocument, rightDocument, shouldAutoSort)
    }

    /**
     * 양쪽 document 변경을 하나의 debounced 작업으로 모아 세션의 현재 정렬 정책을 적용합니다.
     * 한쪽 편집이 다른 쪽 정렬 결과를 바꿀 수 있으므로 쪽별 독립 listener를 두지 않습니다.
     *
     * @param project project context
     * @param session 현재 정렬 선택과 작업 세대를 가진 비교 세션
     * @param editors 왼쪽/오른쪽 diff editor
     * @param viewer disposal 등록을 위한 diff viewer
     */
    private fun installSessionAutoFormatter(
        project: Project,
        session: JsonDiffSession,
        editors: List<Editor>,
        viewer: FrameDiffTool.DiffViewer,
        isViewerDisposed: AtomicBoolean
    ) {
        val diffService = project.service<JsonDiffService>()
        val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()
        val pendingSides = EnumSet.noneOf(Side::class.java)
        val pendingValidationSides = EnumSet.noneOf(Side::class.java)
        var debounceJob: Job? = null
        var formattingJob: Job? = null
        val isHostActive = { !project.isDisposed && !session.isClosed && !isViewerDisposed.get() && editors.none { it.isDisposed } }

        // EDT에서만 호출된다.
        fun launchFormatting() {
            if (!isHostActive() || (pendingSides.isEmpty() && pendingValidationSides.isEmpty())) return
            val changedSides = EnumSet.copyOf(pendingSides)
            val validationSides = EnumSet.copyOf(pendingValidationSides)
            formattingJob?.cancel()
            formattingJob = coroutineScope.launch {
                diffService.formatAndValidateAutomatically(session, changedSides, validationSides, isHostActive) {
                    // Both stamps must still match. An intervening edit cancels this job and retries the union.
                    pendingSides.removeAll(changedSides)
                    pendingValidationSides.removeAll(validationSides)
                }
            }
        }

        fun scheduleFormatting() {
            val modalityState = ModalityState.stateForComponent(viewer.component)
            debounceJob?.cancel()
            debounceJob = coroutineScope.launch {
                delay(Constants.DEBOUNCE_DELAY)
                withContext(Dispatchers.EDT + modalityState.asContextElement()) {
                    if (!isHostActive()) return@withContext
                    launchFormatting()
                }
            }
        }

        fun installDocumentListener(document: Document, side: Side) {
            val fileName = editors[side.index].virtualFile?.name ?: "<${side.name.lowercase()}>"
            val documentListener = object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    // 이 변경이 JSONinja 정렬/복원/스왑 쓰기에서 발생한 경우 스킵
                    if (document.getUserData(Constants.CHANGE_GUARD_KEY) == true) {
                        LOG.debug("Skipping self-update for '$fileName'")
                        return
                    }

                    formattingJob?.cancel()
                    session.onDocumentEdited(side)
                    pendingValidationSides.add(side)
                    val undoManager = UndoManager.getInstance(project)
                    if (undoManager.isUndoInProgress || undoManager.isRedoInProgress) {
                        pendingSides.clear()
                        scheduleFormatting()
                        return
                    }

                    // 소규모 공백 전용 편집 스킵 (immutable CharSequence 직접 확인)
                    val editSize = maxOf(event.newLength, event.oldLength)
                    val isSmallWhitespaceEdit = editSize <= Constants.SMALL_EDIT_THRESHOLD &&
                        isAllWhitespace(event.oldFragment) && isAllWhitespace(event.newFragment)
                    if (!isSmallWhitespaceEdit) {
                        pendingSides.add(side)
                    } else {
                        LOG.debug("Skipping small whitespace edit ($editSize chars) for '$fileName'")
                    }

                    // 대기 중인 포맷팅 취소 후 debounce로 새로운 포맷팅/유효성 검사 예약
                    scheduleFormatting()
                }
            }
            document.addDocumentListener(documentListener, viewer)
        }

        installDocumentListener(session.leftDocument, Side.LEFT)
        installDocumentListener(session.rightDocument, Side.RIGHT)

        // 옵션 변경, 수동 정렬, 복원, 입력 교체는 대기 중인 이전 정책 작업을 버린다.
        session.addPendingWorkListener(viewer) {
            debounceJob?.cancel()
            debounceJob = null
            pendingSides.clear()
            formattingJob?.cancel()
            if (isHostActive() && pendingValidationSides.isNotEmpty()) scheduleFormatting()
        }

        // viewer가 dispose될 때 대기 작업 정리
        Disposer.register(viewer) {
            debounceJob?.cancel()
            debounceJob = null
            coroutineScope.cancel()
            LOG.debug("Disposed JSON diff extension")
        }

        // content가 있으면 초기 포맷팅 및 양쪽 유효성 검사 수행 (document.text 복사 없이 immutableCharSequence 확인)
        pendingValidationSides.add(Side.LEFT)
        pendingValidationSides.add(Side.RIGHT)
        if (session.takeInitialFormatting()) {
            if (findFirstNonWhitespaceIndex(session.leftDocument.immutableCharSequence) >= 0) pendingSides.add(Side.LEFT)
            if (findFirstNonWhitespaceIndex(session.rightDocument.immutableCharSequence) >= 0) pendingSides.add(Side.RIGHT)
        }
        launchFormatting()
    }

    private fun findFirstNonWhitespaceIndex(text: CharSequence): Int {
        for (index in 0 until text.length) {
            if (!text[index].isWhitespace()) return index
        }
        return -1
    }

    private fun isAllWhitespace(text: CharSequence): Boolean {
        for (index in 0 until text.length) {
            if (!text[index].isWhitespace()) return false
        }
        return true
    }
}

@Service(Service.Level.PROJECT)
internal class JsonDiffDetectionCacheService : Disposable {
    data class DocumentState(
        var detectionResult: JsonDetectionResult = JsonDetectionResult.UNKNOWN
    )

    enum class JsonDetectionResult {
        YES, NO, UNKNOWN
    }

    private val documentStates = Collections.synchronizedMap(WeakHashMap<Document, DocumentState>())

    fun getDocumentState(document: Document): DocumentState {
        return documentStates.computeIfAbsent(document) { DocumentState() }
    }

    override fun dispose() {
        documentStates.clear()
    }
}
