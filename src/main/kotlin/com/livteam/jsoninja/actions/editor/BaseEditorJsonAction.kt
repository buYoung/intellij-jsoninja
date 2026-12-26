package com.livteam.jsoninja.actions.editor

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbAwareAction
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonFormatterService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

abstract class BaseEditorJsonAction : DumbAwareAction() {

    protected open val requiresJsonValidation: Boolean = true
    protected open val unescapeBeforeTransform: Boolean = false

    abstract fun transformJson(service: JsonFormatterService, input: String): String

    abstract fun getCommandName(): String

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        if (project.isDisposed || !editor.canTransform()) return
        val document = editor.document
        val service = project.getService(JsonFormatterService::class.java)
        val jobService = project.service<EditorJsonActionJobService>()

        val selectionModel = editor.selectionModel
        val hasSelection = selectionModel.hasSelection()
        val inputText = if (hasSelection) {
            selectionModel.selectedText ?: return
        } else {
            document.text
        }

        if (inputText.isBlank()) return

        val documentModificationStamp = document.modificationStamp
        val selectionStart = selectionModel.selectionStart
        val selectionEnd = selectionModel.selectionEnd

        lateinit var processingJob: Job
        processingJob = project.service<JsoninjaCoroutineScopeService>().launch(start = CoroutineStart.LAZY) {
            try {
                val result = withContext(Dispatchers.Default) {
                    val textToProcess = if (unescapeBeforeTransform) service.fullyUnescapeJson(inputText) else inputText
                    if (requiresJsonValidation && !service.isValidJson(textToProcess)) {
                        return@withContext EditorActionResult.InvalidJson
                    }

                    try {
                        // Formatting owns decoding and must retain the initial input for its failure fallback.
                        EditorActionResult.Success(transformJson(service, inputText))
                    } catch (cancellationException: CancellationException) {
                        throw cancellationException
                    } catch (cancellationException: ProcessCanceledException) {
                        throw cancellationException
                    } catch (_: Exception) {
                        EditorActionResult.InvalidJson
                    }
                }

                withContext(Dispatchers.EDT) {
                    if (project.isDisposed || !editor.canTransform()) return@withContext
                    if (!jobService.isCurrentJob(document, processingJob)) return@withContext
                    if (document.modificationStamp != documentModificationStamp) return@withContext
                    if (hasSelection != selectionModel.hasSelection() ||
                        (hasSelection && (selectionStart != selectionModel.selectionStart ||
                            selectionEnd != selectionModel.selectionEnd))
                    ) return@withContext

                    when (result) {
                        EditorActionResult.InvalidJson -> {
                            val invalidMessageKey = if (hasSelection) {
                                "editor.action.error.invalid.json"
                            } else {
                                "editor.action.error.invalid.json.document"
                            }
                            showErrorHint(editor, LocalizationBundle.message(invalidMessageKey))
                        }

                        is EditorActionResult.Success -> {
                            if (result.text == inputText) return@withContext
                            WriteCommandAction.runWriteCommandAction(project, getCommandName(), null, {
                                if (!editor.canTransform() || document.modificationStamp != documentModificationStamp) {
                                    return@runWriteCommandAction
                                }
                                if (hasSelection) {
                                    document.replaceString(selectionStart, selectionEnd, result.text)
                                } else {
                                    document.setText(result.text)
                                }
                            })
                        }
                    }
                }
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            }
        }
        jobService.replaceJob(document, processingJob)
        processingJob.start()
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && !project.isDisposed && editor?.canTransform() == true
    }

    private fun Editor.canTransform(): Boolean = !isDisposed && !isViewer && document.isWritable

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.BGT
    }

    private fun showErrorHint(editor: Editor, message: String) {
        HintManager.getInstance().showErrorHint(editor, "JSONinja: $message")
    }

    private sealed interface EditorActionResult {
        data object InvalidJson : EditorActionResult
        data class Success(val text: String) : EditorActionResult
    }
}

@Service(Service.Level.PROJECT)
internal class EditorJsonActionJobService : Disposable {
    private val documentProcessingJobs: MutableMap<Document, Job> =
        Collections.synchronizedMap(WeakHashMap())

    fun replaceJob(document: Document, job: Job) {
        synchronized(documentProcessingJobs) {
            documentProcessingJobs.remove(document)?.cancel()
            documentProcessingJobs[document] = job
        }
    }

    fun isCurrentJob(document: Document, job: Job): Boolean {
        return synchronized(documentProcessingJobs) {
            documentProcessingJobs[document] === job
        }
    }

    override fun dispose() {
        synchronized(documentProcessingJobs) {
            documentProcessingJobs.values.forEach { it.cancel() }
            documentProcessingJobs.clear()
        }
    }
}
