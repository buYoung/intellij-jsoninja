package com.livteam.jsoninja.ui.dialog.convertType

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.OptionAction
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBOptionButton
import com.intellij.ui.components.JBPanel
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.ui.component.main.JsoninjaPanelView
import com.livteam.jsoninja.utils.ConvertResultUtils
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent

class ConvertTypeDialog(
    private val project: Project,
    seedResolution: ConvertTypeSeedResolution,
    private val panel: JsoninjaPanelView?,
    private val target: ConvertResultUtils.EditorTarget?,
    private val sourceFileExtension: String? = null,
) : DialogWrapper(project) {
    private enum class ConvertDestination {
        INSERT_TO_EDITOR,
        OPEN_IN_NEW_TAB,
        COPY_TO_CLIPBOARD,
    }

    private val presenter = ConvertTypeDialogPresenter(
        project = project,
        seedResolution = seedResolution,
    )
    private var primaryDestination: ConvertDestination = ConvertDestination.COPY_TO_CLIPBOARD
    private var secondaryDestinations: List<ConvertDestination> = emptyList()

    init {
        title = LocalizationBundle.message("dialog.type.conversion.title")
        // DialogWrapper calls createDefaultActions before this class's project and presenter exist.
        updateDestinations()
        myOKAction = ConvertSplitOkAction()
        init()
        presenter.setOnPreviewStateChanged {
            refreshDestinationActions()
        }
    }

    override fun createCenterPanel(): JComponent {
        return JBPanel<JBPanel<*>>(BorderLayout()).apply {
            add(presenter.component, BorderLayout.CENTER)
            preferredSize = Dimension(
                maxOf(JBUI.scale(1120), minimumSize.width),
                maxOf(JBUI.scale(680), minimumSize.height),
            )
        }
    }

    override fun getDimensionServiceKey(): String = "com.livteam.jsoninja.dialog.ConvertTypeDialog"

    override fun getPreferredFocusedComponent(): JComponent = presenter.getPreferredFocusedComponent()

    override fun doValidate(): ValidationInfo? {
        return presenter.validateCurrentTab() ?: if (!presenter.hasCurrentPreview()) {
            ValidationInfo(LocalizationBundle.message("common.convert.generating"), presenter.component)
        } else {
            null
        }
    }

    override fun doOKAction() {
        performDestination(primaryDestination)
    }

    override fun dispose() {
        presenter.dispose()
        super.dispose()
    }

    private inner class ConvertSplitOkAction : OkAction(), OptionAction {
        init {
            putValue(Action.NAME, getDestinationLabel(primaryDestination))
        }

        override fun getOptions(): Array<Action> = buildSecondaryOptionActions(presenter.hasCurrentPreview())
    }

    private fun refreshDestinationActions() {
        val hasPreview = presenter.hasCurrentPreview()
        updateDestinations()
        myOKAction.putValue(Action.NAME, getDestinationLabel(primaryDestination))
        isOKActionEnabled = hasPreview
        (getButton(myOKAction) as? JBOptionButton)?.options = buildSecondaryOptionActions(hasPreview)
    }

    private fun updateDestinations() {
        val ordered = resolveDestinationOrder()
        primaryDestination = ordered.first()
        secondaryDestinations = ordered.drop(1)
    }

    private fun resolveDestinationOrder(): List<ConvertDestination> {
        val canInsertToEditor = canInsertToEditor()
        val canOpenInNewTab = panel?.let { !it.isDisposed } ?: ConvertResultUtils.hasToolWindow(project)
        val available = buildList {
            if (canInsertToEditor) {
                add(ConvertDestination.INSERT_TO_EDITOR)
            }
            if (canOpenInNewTab) {
                add(ConvertDestination.OPEN_IN_NEW_TAB)
            }
            add(ConvertDestination.COPY_TO_CLIPBOARD)
        }

        val outputExtension = presenter.getCurrentOutputFileExtension()
        val isCompatibleEditor = canInsertToEditor && isCompatibleFileExtension(sourceFileExtension, outputExtension)
        val preferredPrimary = when {
            panel != null && canOpenInNewTab -> ConvertDestination.OPEN_IN_NEW_TAB
            isCompatibleEditor -> ConvertDestination.INSERT_TO_EDITOR
            canOpenInNewTab && outputExtension == "json5" -> ConvertDestination.OPEN_IN_NEW_TAB
            else -> ConvertDestination.COPY_TO_CLIPBOARD
        }

        return listOf(preferredPrimary) + available.filter { it != preferredPrimary }
    }

    private fun buildSecondaryOptionActions(isEnabled: Boolean): Array<Action> {
        return secondaryDestinations.map { destination ->
            object : AbstractAction(getDestinationLabel(destination)) {
                init {
                    this.isEnabled = isEnabled
                }

                override fun actionPerformed(e: ActionEvent?) {
                    performDestination(destination)
                }
            }
        }.toTypedArray()
    }

    private fun performDestination(destination: ConvertDestination) {
        val validationInfo = doValidate()
        if (validationInfo != null) {
            setErrorInfoAll(listOf(validationInfo))
            return
        }
        val isConsumed = presenter.consumeCurrentPreview { previewText, fileExtension ->
            when (destination) {
                ConvertDestination.INSERT_TO_EDITOR ->
                    target != null && canInsertToEditor() && ConvertResultUtils.insertToEditor(previewText, project, target)
                ConvertDestination.OPEN_IN_NEW_TAB -> {
                    if (panel != null) {
                        !panel.isDisposed && ConvertResultUtils.insertToNewTab(previewText, panel.presenter, fileExtension)
                    } else {
                        ConvertResultUtils.insertToNewTabInToolWindow(previewText, project, fileExtension)
                    }
                }
                ConvertDestination.COPY_TO_CLIPBOARD ->
                    ConvertResultUtils.copyToClipboard(previewText, project)
            }
        }
        if (isConsumed) {
            close(OK_EXIT_CODE)
        } else {
            refreshDestinationActions()
            val message = if (destination == ConvertDestination.COPY_TO_CLIPBOARD) {
                LocalizationBundle.message("notification.convert.copy.failed")
            } else {
                LocalizationBundle.message("notification.convert.insert.failed")
            }
            setErrorInfoAll(listOf(ValidationInfo(message).withOKEnabled()))
        }
    }

    private fun canInsertToEditor(): Boolean = target != null && target.canInsert() &&
        (panel == null || (!panel.isDisposed && panel.presenter.getCurrentEditor()?.editor?.editor === target.editor))

    private fun getDestinationLabel(destination: ConvertDestination): String {
        val key = when (destination) {
            ConvertDestination.INSERT_TO_EDITOR -> "common.convert.insert"
            ConvertDestination.OPEN_IN_NEW_TAB -> "common.convert.insert.new.tab"
            ConvertDestination.COPY_TO_CLIPBOARD -> "common.convert.copy"
        }
        return LocalizationBundle.message(key)
    }
}

internal fun isCompatibleFileExtension(targetExt: String?, outputExt: String): Boolean {
    val normalizedTarget = targetExt?.lowercase(Locale.ROOT) ?: return false
    val normalizedOutput = outputExt.lowercase(Locale.ROOT)
    if (normalizedTarget == normalizedOutput) return true
    return when (normalizedOutput) {
        "json" -> normalizedTarget == "json5"
        "kt" -> normalizedTarget == "kts"
        "ts" -> normalizedTarget in setOf("tsx", "mts", "cts")
        "js" -> normalizedTarget in setOf("jsx", "mjs", "cjs")
        "c" -> normalizedTarget == "h"
        "cpp" -> normalizedTarget in setOf("cc", "cxx", "hpp", "hh", "hxx")
        "py" -> normalizedTarget == "pyi"
        "scala" -> normalizedTarget == "sc"
        else -> false
    }
}
