package com.livteam.jsoninja.diff

import com.intellij.diff.DiffEditorTitleCustomizer
import com.intellij.diff.util.Side
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.JsonDiffAlignmentOptions
import com.livteam.jsoninja.model.JsonDiffSortMode
import java.awt.Component
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlinx.coroutines.Job

/**
 * 하나의 JSON Diff 비교 세션.
 * editor tab/window host가 다시 만들어져도 같은 Document 쌍과 정렬 선택, 작업 세대, 정렬 되돌리기 스냅샷,
 * 양쪽 이름을 유지합니다. 이 값들은 현재 비교에만 속하며 설정에 저장하지 않습니다.
 *
 * Threading: 상태 변경은 EDT에서 수행하고, background 작업은 volatile 값과 generation으로 오래된 결과를 거부합니다.
 */
class JsonDiffSession(
    val leftDocument: Document,
    val rightDocument: Document,
    shouldAutoSort: Boolean,
    internal val isPreparedInput: Boolean = false
) {
    /**
     * 수동 정렬 직전 텍스트와 정렬 직후 Document stamp
     */
    data class RestoreSnapshot(
        val leftText: String,
        val rightText: String,
        val sortedLeftStamp: Long,
        val sortedRightStamp: Long
    )

    data class SideValidationState(
        val isValid: Boolean = true,
        val errorMessage: String? = null
    )

    private data class ArrayOrderSnapshot(val rightText: String, val alignedStamp: Long)

    internal var manualSortJob: Job? = null
    private var arrayOrderSnapshot: ArrayOrderSnapshot? = null
    private var needsInitialFormatting = !isPreparedInput
    private val generation = AtomicLong()
    private val pendingWorkListeners = CopyOnWriteArrayList<() -> Unit>()

    // viewer가 다시 만들어질 때마다 새 라벨이 생기므로 닫힌 viewer의 라벨은 GC가 정리하도록 약하게 보관한다.
    private val titleLabels: MutableMap<JBLabel, Side> = Collections.synchronizedMap(WeakHashMap())
    private val statusIconLabels: MutableMap<JBLabel, Side> = Collections.synchronizedMap(WeakHashMap())

    @Volatile
    private var leftValidationState: SideValidationState = SideValidationState()

    @Volatile
    private var rightValidationState: SideValidationState = SideValidationState()

    @Volatile
    private var restoreSnapshot: RestoreSnapshot? = null

    @Volatile
    var isClosed: Boolean = false
        private set

    @Volatile
    var sortMode: JsonDiffSortMode = JsonDiffSortMode.KEY_ASCENDING
        private set

    @Volatile
    var shouldAutoSort: Boolean = shouldAutoSort
        private set

    @Volatile
    var shouldIgnoreArrayOrder: Boolean = false
        private set

    @Volatile
    private var customLeftTitle: String? = null

    @Volatile
    private var customRightTitle: String? = null

    val alignmentOptions: JsonDiffAlignmentOptions
        get() = JsonDiffAlignmentOptions(sortMode, shouldIgnoreArrayOrder)

    val currentGeneration: Long
        get() = generation.get()

    fun isCurrent(expectedGeneration: Long): Boolean {
        return !isClosed && generation.get() == expectedGeneration
    }

    internal fun takeInitialFormatting(): Boolean {
        val shouldFormat = needsInitialFormatting
        needsInitialFormatting = false
        return shouldFormat
    }

    fun changeSortMode(newSortMode: JsonDiffSortMode) {
        sortMode = newSortMode
        invalidatePendingWork()
    }

    fun changeAutoSort(isEnabled: Boolean) {
        shouldAutoSort = isEnabled
        invalidatePendingWork()
    }

    fun changeIgnoreArrayOrder(isEnabled: Boolean) {
        shouldIgnoreArrayOrder = isEnabled
        invalidatePendingWork()
    }

    /**
     * 대기 중이거나 계산 중인 정렬 결과를 무효화하고 새 generation을 반환합니다.
     */
    fun invalidatePendingWork(): Long {
        needsInitialFormatting = false
        val nextGeneration = generation.incrementAndGet()
        manualSortJob?.cancel()
        manualSortJob = null
        pendingWorkListeners.forEach { it() }
        return nextGeneration
    }

    fun addPendingWorkListener(parentDisposable: Disposable, listener: () -> Unit) {
        pendingWorkListeners.add(listener)
        Disposer.register(parentDisposable) { pendingWorkListeners.remove(listener) }
    }

    internal fun onDocumentEdited(side: Side) {
        manualSortJob?.cancel()
        clearRestoreSnapshot()
        if (side == Side.RIGHT) arrayOrderSnapshot = null
    }

    // 배열 정합은 오른쪽만 재배열한다. 왼쪽만 편집한 경우에도 오른쪽 원래 순서는 유지한다.
    internal fun originalArrayOrder(): String? = arrayOrderSnapshot
        ?.takeIf { !isClosed && rightDocument.modificationStamp == it.alignedStamp }
        ?.rightText

    internal fun rememberArrayOrder(rightText: String?) {
        arrayOrderSnapshot = rightText?.let { ArrayOrderSnapshot(it, rightDocument.modificationStamp) }
    }

    fun replaceRestoreSnapshot(snapshot: RestoreSnapshot) {
        restoreSnapshot = snapshot
    }

    fun clearRestoreSnapshot() {
        restoreSnapshot = null
    }

    /**
     * 정렬 이후 어느 쪽도 바뀌지 않았을 때만 스냅샷을 반환합니다.
     */
    fun getRestorableSnapshot(): RestoreSnapshot? {
        val snapshot = restoreSnapshot ?: return null
        if (isClosed) return null
        if (leftDocument.modificationStamp != snapshot.sortedLeftStamp) return null
        if (rightDocument.modificationStamp != snapshot.sortedRightStamp) return null
        return snapshot
    }

    fun getCustomTitle(side: Side): String? {
        return if (side == Side.LEFT) customLeftTitle else customRightTitle
    }

    fun getDefaultTitle(side: Side): String {
        val messageKey = if (side == Side.LEFT) "dialog.json.diff.left" else "dialog.json.diff.right"
        return LocalizationBundle.message(messageKey)
    }

    fun getTitle(side: Side): String {
        return getCustomTitle(side) ?: getDefaultTitle(side)
    }

    /**
     * 양쪽 이름을 함께 바꾸고 표시 중인 제목을 갱신합니다.
     * 앞뒤 공백을 제거한 빈 이름은 기본 이름으로 돌아갑니다. Document와 정렬 상태는 바꾸지 않습니다.
     */
    fun changeTitles(leftTitle: String?, rightTitle: String?) {
        customLeftTitle = leftTitle?.trim()?.takeIf { it.isNotEmpty() }
        customRightTitle = rightTitle?.trim()?.takeIf { it.isNotEmpty() }
        refreshTitleLabels()
    }

    fun swapTitles() {
        val previousLeftTitle = customLeftTitle
        customLeftTitle = customRightTitle
        customRightTitle = previousLeftTitle
        refreshTitleLabels()
    }

    fun getValidationState(side: Side): SideValidationState {
        return if (side == Side.LEFT) leftValidationState else rightValidationState
    }

    fun updateValidationState(side: Side, isValid: Boolean, errorMessage: String?) {
        val nextState = SideValidationState(isValid = isValid, errorMessage = errorMessage)
        val previousState = if (side == Side.LEFT) {
            val prev = leftValidationState
            leftValidationState = nextState
            prev
        } else {
            val prev = rightValidationState
            rightValidationState = nextState
            prev
        }
        if (previousState == nextState) return

        val visibleStatusLabels = synchronized(statusIconLabels) {
            statusIconLabels.entries.filter { it.value == side }.map { it.key }
        }
        visibleStatusLabels.forEach { label ->
            applyValidationState(label, nextState)
            label.parent?.revalidate()
            label.parent?.repaint()
        }
    }

    fun swapValidationStates() {
        val previousLeft = leftValidationState
        val previousRight = rightValidationState
        updateValidationState(Side.LEFT, previousRight.isValid, previousRight.errorMessage)
        updateValidationState(Side.RIGHT, previousLeft.isValid, previousLeft.errorMessage)
    }

    /**
     * diff viewer가 제목을 만들 때 현재 이름을 사용하고, 이후 이름 변경과 실시간 JSON 유효성 경고를 같은 헤더에 반영합니다.
     */
    fun createTitleCustomizers(
        onTitleDoubleClicked: ((Side, Component) -> Unit)? = null
    ): List<DiffEditorTitleCustomizer> {
        return listOf(Side.LEFT, Side.RIGHT).map { side ->
            DiffEditorTitleCustomizer { createTitleHeader(side, onTitleDoubleClicked) }
        }
    }

    private fun refreshTitleLabels() {
        val visibleLabels = synchronized(titleLabels) { titleLabels.entries.map { it.key to it.value } }
        visibleLabels.forEach { (label, side) -> label.text = getTitle(side) }
    }

    private fun createTitleHeader(
        side: Side,
        onTitleDoubleClicked: ((Side, Component) -> Unit)?
    ): JComponent {
        val titleLabel = JBLabel(getTitle(side))
        if (onTitleDoubleClicked != null) {
            titleLabel.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            titleLabel.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                        onTitleDoubleClicked(side, titleLabel)
                    }
                }
            })
        } else {
            titleLabel.setCopyable(true)
        }
        titleLabels[titleLabel] = side

        val statusIconLabel = JBLabel(AllIcons.General.Warning).apply {
            border = JBUI.Borders.emptyLeft(4)
        }
        applyValidationState(statusIconLabel, getValidationState(side))
        statusIconLabels[statusIconLabel] = side

        return JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            add(titleLabel)
            add(statusIconLabel)
        }
    }

    private fun applyValidationState(label: JBLabel, state: SideValidationState) {
        label.isVisible = !state.isValid
        label.toolTipText = if (state.isValid) {
            null
        } else {
            val reason = state.errorMessage?.takeIf { it.isNotBlank() }
                ?: LocalizationBundle.message("action.diff.sort.unavailable")
            LocalizationBundle.message("action.diff.invalid.json.tooltip", reason)
        }
    }

    fun close() {
        isClosed = true
        arrayOrderSnapshot = null
        restoreSnapshot = null
        invalidatePendingWork()
    }
}
