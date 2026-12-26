package com.livteam.jsoninja.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vfs.VirtualFile
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.icons.JsoninjaIcons
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.ui.dialog.LargeFileWarningDialog
import com.livteam.jsoninja.utils.utf8SizeBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * JSON 파일을 열어 새 탭에 로드하는 액션 클래스입니다.
 */
class OpenJsonFileAction : DumbAwareAction(
    LocalizationBundle.messagePointer("openJsonFile"),
    LocalizationBundle.messagePointer("openJsonFileDescription"),
    JsoninjaIcons.OpenJsonFileIconV3
) {
    companion object {
        private val LOG = logger<OpenJsonFileAction>()
        private const val NOTIFICATION_GROUP_ID = "JSONinja"
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val panel = JsonHelperActionUtils.getPanel(e) ?: return
        if (project.isDisposed || panel.isDisposed) return

        val descriptor = FileChooserDescriptor(
            true,  // files
            false, // directories
            false, // jars
            false, // jars directory
            false, // archives
            true   // multiple files
        ).withFileFilter {
            val name = it.name.lowercase()
            name.endsWith(".json") ||
                name.endsWith(".json5")
        }

        FileChooser.chooseFiles(descriptor, project, null) { virtualFiles ->
            fun isClosed() = project.isDisposed || panel.isDisposed
            if (isClosed() || virtualFiles.isEmpty()) return@chooseFiles

            val sources = virtualFiles.filter { it.isValid }.map { JsonFileSource.capture(it) }
            if (sources.isEmpty()) return@chooseFiles
            project.service<JsoninjaCoroutineScopeService>().launch {
                val totalBytes = withContext(Dispatchers.Default) { sources.sumOf { it.sizeBytes() } }
                val approved = withContext(Dispatchers.EDT) {
                    !isClosed() && LargeFileWarningDialog.showWarningIfNeeded(
                        project = project,
                        fileSizeBytes = totalBytes,
                        fileName = sources.singleOrNull()?.file?.name,
                        messageKey = if (sources.size == 1) {
                            "openJsonFile.large.warning.message"
                        } else {
                            "openJsonFile.large.selection.warning.message"
                        },
                    )
                }
                if (!approved) return@launch

                for (source in sources) {
                    if (isClosed()) return@launch
                    val virtualFile = source.file
                    val loadResult = withContext(Dispatchers.IO) {
                        try {
                            Result.success(source.loadText())
                        } catch (cancellationException: CancellationException) {
                            throw cancellationException
                        } catch (cancellationException: ProcessCanceledException) {
                            throw cancellationException
                        } catch (exception: Exception) {
                            LOG.warn("Failed to read JSON file: ${virtualFile.presentableUrl}", exception)
                            Result.failure(exception)
                        }
                    }

                    withContext(Dispatchers.EDT) {
                        if (isClosed() || !virtualFile.isValid) return@withContext
                        loadResult.onSuccess { content ->
                            panel.presenter.getTabsPresenter().addFileCopyTab(virtualFile, source.latestText(content))
                        }.onFailure { exception ->
                            NotificationGroupManager.getInstance()
                                .getNotificationGroup(NOTIFICATION_GROUP_ID)
                                ?.createNotification(
                                    LocalizationBundle.message("openJsonFile"),
                                    LocalizationBundle.message(
                                        "openJsonFile.error.read.failed",
                                        virtualFile.name,
                                        exception.message ?: exception.javaClass.simpleName,
                                    ),
                                    NotificationType.ERROR,
                                )
                                ?.notify(project)
                        }
                    }
                }
            }
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.isDisposed == false && JsonHelperActionUtils.getPanel(e)?.isDisposed == false
        e.presentation.icon = JsoninjaIcons.getOpenJsonFileIcon(e.project)
    }

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.BGT
    }
}

internal class JsonFileSource private constructor(
    val file: VirtualFile,
    private val snapshot: CharSequence?,
    private val documentStamp: Long?,
    private val fileSize: Long,
) {
    companion object {
        fun capture(file: VirtualFile): JsonFileSource {
            val document = cachedDocument(file)
            return JsonFileSource(file, document?.immutableCharSequence, document?.modificationStamp, file.length)
        }

        private fun cachedDocument(file: VirtualFile) = FileDocumentManager.getInstance().run {
            getCachedDocument(file)?.takeUnless { isPartialPreviewOfALargeFile(it) }
        }
    }

    fun sizeBytes(): Long = snapshot?.let(::utf8SizeBytes) ?: fileSize

    fun loadText(): String = snapshot?.toString() ?: String(file.contentsToByteArray(), file.charset)

    // Recheck on the EDT: the IDE document may have been opened or edited while reading other files.
    fun latestText(loaded: String): String {
        val current = cachedDocument(file) ?: return loaded
        return if (current.modificationStamp == documentStamp) loaded else current.text
    }
}
