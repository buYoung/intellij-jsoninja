package com.livteam.jsoninja.ui.onboarding

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.livteam.jsoninja.LocalizationBundle
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.Image
import java.awt.RenderingHints
import java.awt.Toolkit
import java.net.URL
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

class OnboardingTutorialDialogView(
    parentDisposable: Disposable,
    onCancelRequested: () -> Unit,
    onPrevRequested: () -> Unit,
    onNextRequested: () -> Unit
) {
    private val stepCounterLabel = JBLabel().apply {
        foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        font = JBFont.small()
    }

    private val stepTitleLabel = JBLabel().apply {
        font = JBFont.h4().asBold()
    }

    private val stepBodyArea = createTextArea().apply {
        margin = JBUI.insets(10, 0)
    }

    private val detailTitleLabel = JBLabel(LocalizationBundle.message("onboarding.tutorial.detail.title")).apply {
        font = JBFont.small().asBold()
    }

    private val detailArea = createTextArea().apply {
        margin = JBUI.insets(6, 0)
    }

    private val beforeTitleLabel = JBLabel(LocalizationBundle.message("onboarding.tutorial.before")).apply {
        font = JBFont.small().asBold()
    }

    private val beforeArea = createExampleTextArea()

    private val afterTitleLabel = JBLabel(LocalizationBundle.message("onboarding.tutorial.after")).apply {
        font = JBFont.small().asBold()
    }

    private val afterArea = createExampleTextArea()

    private val beforeCard = createBeforeAfterCard(beforeTitleLabel, beforeArea)
    private val afterCard = createBeforeAfterCard(afterTitleLabel, afterArea)

    private val beforeAfterPanel = JPanel(GridLayout(1, 2, JBUI.scale(12), 0)).apply {
        isOpaque = false
        add(beforeCard)
        add(afterCard)
    }

    private val showDetails = JBCheckBox(LocalizationBundle.message("onboarding.tutorial.detail.title")).apply {
        horizontalAlignment = SwingConstants.CENTER
        addActionListener { updateContent() }
    }

    private var heroIcon: Icon? = null
    private var animationUrl: URL? = null
    private var animation: Image? = null

    private val heroImagePanel = object : JPanel() {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val image = animation
            if (image != null) {
                val sourceWidth = image.getWidth(this)
                val sourceHeight = image.getHeight(this)
                if (sourceWidth <= 0 || sourceHeight <= 0) return
                val scale = minOf(
                    width.toDouble() / sourceWidth.toDouble(),
                    height.toDouble() / sourceHeight.toDouble()
                )
                val drawWidth = maxOf(1, (sourceWidth * scale).toInt())
                val drawHeight = maxOf(1, (sourceHeight * scale).toInt())
                val offsetX = (width - drawWidth) / 2
                val offsetY = (height - drawHeight) / 2
                g.drawImage(image, offsetX, offsetY, drawWidth, drawHeight, this)
                return
            }

            val icon = heroIcon ?: return
            val sourceWidth = icon.iconWidth
            val sourceHeight = icon.iconHeight
            if (sourceWidth <= 0 || sourceHeight <= 0) {
                icon.paintIcon(this, g, 0, 0)
                return
            }
            val scale = minOf(
                width.toDouble() / sourceWidth.toDouble(),
                height.toDouble() / sourceHeight.toDouble()
            )
            val drawWidth = maxOf(1, (sourceWidth * scale).toInt())
            val drawHeight = maxOf(1, (sourceHeight * scale).toInt())
            val offsetX = (width - drawWidth) / 2
            val offsetY = (height - drawHeight) / 2
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.translate(offsetX.toDouble(), offsetY.toDouble())
            g2.scale(
                drawWidth.toDouble() / sourceWidth.toDouble(),
                drawHeight.toDouble() / sourceHeight.toDouble()
            )
            icon.paintIcon(this, g2, 0, 0)
            g2.dispose()
        }
    }.apply {
        isOpaque = false
        preferredSize = JBUI.size(HERO_IMAGE_WIDTH, HERO_IMAGE_HEIGHT)
        minimumSize = preferredSize
        maximumSize = preferredSize
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val heroImageCard = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = createHeroCardBorder()
        alignmentX = Component.CENTER_ALIGNMENT
        preferredSize = JBUI.size(HERO_IMAGE_WIDTH + 12, HERO_IMAGE_HEIGHT + 12)
        minimumSize = preferredSize
        maximumSize = preferredSize
        add(heroImagePanel, BorderLayout.CENTER)
    }

    private val heroTitleLabel = JBLabel().apply {
        horizontalAlignment = SwingConstants.CENTER
        font = JBFont.h2().asBold()
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val heroDescriptionArea = createHeroDescriptionPane()

    private val heroImageSpacer = Box.createVerticalStrut(JBUI.scale(16))

    private val heroPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        add(heroImageCard)
        add(heroImageSpacer)
        add(heroTitleLabel)
        add(Box.createVerticalStrut(JBUI.scale(8)))
        add(heroDescriptionArea)
    }

    private val detailPanel = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
        isOpaque = false
        detailTitleLabel.labelFor = detailArea
        add(detailTitleLabel, BorderLayout.NORTH)
        add(detailArea, BorderLayout.CENTER)
    }

    private val contentPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        add(stepBodyArea)
        add(detailPanel)
        add(beforeAfterPanel)
        add(heroPanel)
    }

    private val skipButton = JButton(LocalizationBundle.message("onboarding.tutorial.close")).apply {
        addActionListener { onCancelRequested() }
    }

    private val prevButton = JButton(LocalizationBundle.message("onboarding.tutorial.prev")).apply {
        addActionListener { onPrevRequested() }
    }

    private val nextButton = JButton(LocalizationBundle.message("onboarding.tutorial.next")).apply {
        putClientProperty("JButton.buttonType", "default")
        addActionListener { onNextRequested() }
    }

    private lateinit var centerPanel: JPanel

    init {
        Disposer.register(parentDisposable) { releaseAnimation() }
        val connection = ApplicationManager.getApplication().messageBus.connect(parentDisposable)
        connection.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { applyTheme() })
        connection.subscribe(LafManagerListener.TOPIC, LafManagerListener { applyTheme() })
    }

    fun createCenterPanel(): JComponent {
        centerPanel = JPanel(BorderLayout(0, JBUI.scale(12))).apply {
            border = JBUI.Borders.empty(20, 24, 10, 24)
            preferredSize = JBUI.size(DIALOG_WIDTH, BASE_DIALOG_HEIGHT)

            val header = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(stepTitleLabel, BorderLayout.WEST)
                add(showDetails, BorderLayout.CENTER)
                add(stepCounterLabel, BorderLayout.EAST)
            }

            add(header, BorderLayout.NORTH)
            add(contentPanel, BorderLayout.CENTER)
        }

        return centerPanel
    }

    fun createSouthPanel(): JComponent {
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(0, 24, 16, 24)

            val leftPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(skipButton)
            }

            val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(prevButton)
                add(nextButton)
            }

            add(leftPanel, BorderLayout.WEST)
            add(rightPanel, BorderLayout.EAST)
        }
    }

    fun getPreferredFocusedComponent(): JComponent {
        return nextButton
    }

    fun renderStep(
        stepNumber: Int,
        stepCounterText: String,
        stepTitleText: String,
        stepBodyText: String,
        stepDetailText: String?,
        beforeText: String?,
        afterText: String?,
        imagePath: String?,
        imageCaptionText: String?,
        hasPrev: Boolean,
        isLastStep: Boolean
    ) {
        stepCounterLabel.text = stepCounterText
        stepTitleLabel.text = stepTitleText

        stepBodyArea.text = stepBodyText
        stepBodyArea.caretPosition = 0

        detailArea.text = stepDetailText.orEmpty()
        detailArea.caretPosition = 0

        beforeArea.text = beforeText.orEmpty()
        beforeArea.caretPosition = 0
        afterArea.text = afterText.orEmpty()
        afterArea.caretPosition = 0

        setHeroImage(imagePath)
        heroImagePanel.accessibleContext.accessibleName = imageCaptionText ?: stepTitleText
        heroImagePanel.accessibleContext.accessibleDescription = stepBodyText
        heroImagePanel.repaint()
        heroTitleLabel.text = if (stepNumber == STEP1_NUMBER) {
            LocalizationBundle.message("onboarding.tutorial.step1.hero.title")
        } else {
            stepTitleText
        }
        heroDescriptionArea.text = stepBodyText
        setCenteredParagraph(heroDescriptionArea)
        heroDescriptionArea.caretPosition = 0

        prevButton.isEnabled = hasPrev
        nextButton.text = LocalizationBundle.message(
            if (isLastStep) "onboarding.tutorial.done" else "onboarding.tutorial.next"
        )
        nextButton.isEnabled = true
        SwingUtilities.getRootPane(nextButton)?.defaultButton = nextButton

        updateContent()
    }

    fun focusNextButtonIfEnabled() {
        if (!nextButton.isEnabled) return
        SwingUtilities.invokeLater {
            if (!nextButton.isShowing || !nextButton.isEnabled) return@invokeLater
            nextButton.requestFocusInWindow()
        }
    }

    private fun applyTheme() {
        val contextHelpForeground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        stepCounterLabel.foreground = contextHelpForeground
        heroDescriptionArea.foreground = contextHelpForeground
        heroImageCard.border = createHeroCardBorder()
        beforeCard.border = createBeforeAfterCardBorder()
        afterCard.border = createBeforeAfterCardBorder()

        if (::centerPanel.isInitialized) {
            centerPanel.revalidate()
            centerPanel.repaint()
        }
    }

    private fun updateContent() {
        if (!::centerPanel.isInitialized) return
        val hasDetail = detailArea.text.isNotBlank()
        val hasBeforeAfter = beforeArea.text.isNotBlank() && afterArea.text.isNotBlank()
        val hasImage = animationUrl != null || heroIcon != null
        showDetails.isVisible = hasImage && (hasDetail || hasBeforeAfter)
        val showImage = hasImage && !(showDetails.isVisible && showDetails.isSelected)
        if (!showImage) {
            releaseAnimation()
        } else if (animation == null) {
            // createImage starts decoding on demand, without ImageIcon's synchronous wait on the EDT.
            animation = animationUrl?.let { Toolkit.getDefaultToolkit().createImage(it) }
        }
        heroPanel.isVisible = showImage
        stepBodyArea.isVisible = !showImage
        detailPanel.isVisible = !showImage && hasDetail
        beforeAfterPanel.isVisible = !showImage && hasBeforeAfter

        val targetHeight = if (showImage) {
            HERO_DIALOG_HEIGHT
        } else {
            var calculatedHeight = BASE_DIALOG_HEIGHT
            if (hasDetail) calculatedHeight += DETAIL_SECTION_HEIGHT
            if (hasBeforeAfter) calculatedHeight += BEFORE_AFTER_SECTION_HEIGHT
            calculatedHeight
        }

        centerPanel.preferredSize = JBUI.size(DIALOG_WIDTH, targetHeight)
        centerPanel.revalidate()
        centerPanel.repaint()

        SwingUtilities.getWindowAncestor(centerPanel)?.pack()
    }

    private fun createHeroCardBorder() = JBUI.Borders.compound(
        JBUI.Borders.customLine(JBColor.border(), 1),
        JBUI.Borders.empty(6)
    )

    private fun createBeforeAfterCardBorder() = JBUI.Borders.compound(
        JBUI.Borders.customLine(JBColor.border(), 1),
        JBUI.Borders.empty(8)
    )

    private fun createBeforeAfterCard(titleLabel: JBLabel, textArea: JBTextArea): JPanel {
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            isOpaque = false
            border = createBeforeAfterCardBorder()
            titleLabel.labelFor = textArea
            add(titleLabel, BorderLayout.NORTH)
            add(textArea, BorderLayout.CENTER)
        }
    }

    private fun createTextArea(): JBTextArea {
        return JBTextArea().apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty()
            font = JBFont.regular()
            // A wrapped area can report a line per character before the dialog assigns its width.
            minimumSize = Dimension(0, 0)
            alignmentX = Component.CENTER_ALIGNMENT
        }
    }

    private fun createHeroDescriptionPane(): JTextPane {
        val scaledWidth = JBUI.scale(HERO_DESCRIPTION_WIDTH)
        return JTextPane().apply {
            isEditable = false
            isOpaque = false
            border = JBUI.Borders.empty()
            font = JBFont.regular()
            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
            alignmentX = Component.CENTER_ALIGNMENT
            isFocusable = false
            margin = JBUI.insets(0)
            minimumSize = Dimension(scaledWidth, 0)
            maximumSize = Dimension(scaledWidth, Int.MAX_VALUE)
            preferredSize = Dimension(scaledWidth, 0)
        }
    }

    private fun setCenteredParagraph(textPane: JTextPane) {
        val attributes = SimpleAttributeSet()
        StyleConstants.setAlignment(attributes, StyleConstants.ALIGN_CENTER)
        val document = textPane.styledDocument
        document.setParagraphAttributes(0, document.length, attributes, false)
    }

    private fun createExampleTextArea(): JBTextArea {
        return createTextArea().apply {
            margin = JBUI.insets(6, 0)
        }
    }

    private fun setHeroImage(path: String?) {
        val isGif = path?.endsWith(".gif", ignoreCase = true) == true
        val url = if (isGif) javaClass.getResource(path) else null
        if (animationUrl != url) releaseAnimation()
        animationUrl = url
        heroIcon = if (path.isNullOrBlank() || isGif) null else IconLoader.findIcon(path, javaClass)
    }

    private fun releaseAnimation() {
        animation?.flush()
        animation = null
    }

    companion object {
        private const val DIALOG_WIDTH = 560
        private const val BASE_DIALOG_HEIGHT = 210
        private const val HERO_DIALOG_HEIGHT = 540
        private const val STEP1_NUMBER = 1
        private const val DETAIL_SECTION_HEIGHT = 70
        private const val BEFORE_AFTER_SECTION_HEIGHT = 170
        private const val HERO_IMAGE_WIDTH = 498
        private const val HERO_IMAGE_HEIGHT = 332
        private const val HERO_DESCRIPTION_WIDTH = 460
    }
}
