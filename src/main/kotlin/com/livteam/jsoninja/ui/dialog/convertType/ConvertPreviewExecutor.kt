package com.livteam.jsoninja.ui.dialog.convertType

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ConvertPreviewExecutor(
    private val coroutineScope: CoroutineScope,
    private val previewComponent: JComponent? = null,
) {
    private val requestSequence = AtomicInteger()
    private var previewJob: Job? = null

    internal fun <T : Any> submitDocumentPreview(
        delayMs: Int,
        input: ConvertPreviewInput,
        isCurrent: () -> Boolean,
        onBlank: () -> Unit,
        onLoading: () -> Unit,
        computePreview: (String, () -> Unit) -> T,
        onSuccess: (T) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        lateinit var snapshot: CharSequence
        submitDetailed<T?>(
            delayMs = delayMs,
            onLoading = {
                if (!isCurrent()) throw CancellationException("Conversion input changed")
                snapshot = input.snapshot()
                onLoading()
            },
            computePreview = { checkCancellation ->
                if (snapshot.isBlank()) null else computePreview(snapshot.toString(), checkCancellation)
            },
            onSuccess = { result ->
                if (isCurrent()) {
                    if (result == null) onBlank() else onSuccess(result)
                }
            },
            onError = { if (isCurrent()) onError(it) },
        )
    }

    fun submit(
        delayMs: Int,
        onLoading: () -> Unit,
        computePreview: (() -> Unit) -> String,
        onSuccess: (String) -> Unit,
        onError: (Throwable) -> Unit,
    ) = submitDetailed(delayMs, onLoading, computePreview, onSuccess, onError)

    fun <T> submitDetailed(
        delayMs: Int,
        onLoading: () -> Unit,
        computePreview: (() -> Unit) -> T,
        onSuccess: (T) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val requestId = requestSequence.incrementAndGet()
        previewJob?.cancel()
        previewJob = coroutineScope.launch {
            delay(delayMs.toLong())
            if (requestId != requestSequence.get()) {
                return@launch
            }

            val modality = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                onLoading()
                // The dialog may not have been shown yet when the initial preview was scheduled.
                previewComponent?.let { ModalityState.stateForComponent(it) } ?: ModalityState.any()
            }

            val previewResult = try {
                Result.success(
                    withContext(Dispatchers.Default) {
                        val context = currentCoroutineContext()
                        computePreview { context.ensureActive() }
                    }
                )
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            } catch (cancellationException: com.intellij.openapi.progress.ProcessCanceledException) {
                throw cancellationException
            } catch (throwable: Throwable) {
                Result.failure(throwable)
            }

            withContext(Dispatchers.EDT + modality.asContextElement()) {
                if (requestId != requestSequence.get()) {
                    return@withContext
                }
                previewResult.fold(onSuccess, onError)
            }
        }
    }

    fun cancel() {
        requestSequence.incrementAndGet()
        previewJob?.cancel()
        previewJob = null
    }

    fun dispose() {
        cancel()
    }
}
