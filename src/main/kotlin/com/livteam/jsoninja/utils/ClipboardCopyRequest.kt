package com.livteam.jsoninja.utils

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job

/** Tree and editor copies compete for the same clipboard across all tabs and projects. */
internal class ClipboardCopyRequest {
    private companion object {
        val sequence = AtomicLong()
    }

    private val id = sequence.incrementAndGet()
    private val lifetime = Disposer.newDisposable("JSONinja clipboard request")
    val isCurrent: Boolean get() = sequence.get() == id

    init {
        CopyPasteManager.getInstance().addContentChangedListener({ _, _ ->
            sequence.compareAndSet(id, id + 1)
        }, lifetime)
    }

    fun track(job: Job) {
        job.invokeOnCompletion { Disposer.dispose(lifetime) }
    }
}
