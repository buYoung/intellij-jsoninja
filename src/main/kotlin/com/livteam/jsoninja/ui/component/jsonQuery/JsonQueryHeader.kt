package com.livteam.jsoninja.ui.component.jsonQuery

import com.intellij.util.ui.JBUI
import java.awt.ContainerOrderFocusTraversalPolicy
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JComponent
import javax.swing.JPanel

/** Keep the same focused input when the tool window crosses the one/two-row boundary. */
internal class JsonQueryHeader(private val selector: JComponent) : JPanel(null) {
    private lateinit var input: JComponent
    private lateinit var actions: JComponent
    private var toolbar: JComponent? = null

    init {
        isFocusTraversalPolicyProvider = true
        focusTraversalPolicy = ContainerOrderFocusTraversalPolicy()
        add(selector)
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                // BorderLayout sizes the outer header before this row receives its new width.
                revalidate()
            }
        })
    }

    fun setToolbar(component: JComponent) {
        toolbar = component
        add(component)
    }

    fun setInput(field: JComponent, controls: JComponent) {
        if (::input.isInitialized) {
            if (input === field) return
            remove(input)
            remove(actions)
        }
        input = field
        actions = controls
        add(field, 1)
        add(controls, 2)
        revalidate()
        repaint()
    }

    override fun getPreferredSize(): Dimension = arrange(false)

    override fun doLayout() {
        arrange(true)
    }

    private fun arrange(layout: Boolean): Dimension {
        val gap = JBUI.scale(4)
        val selectorSize = selector.preferredSize
        val toolbarSize = toolbar?.preferredSize ?: Dimension()
        val actionSize = if (actions.isVisible) actions.preferredSize else Dimension()
        val rowHeight = maxOf(selectorSize.height, toolbarSize.height, input.preferredSize.height, actionSize.height)
        val available = width - insets.left - insets.right
        val fixedWidth = selectorSize.width + toolbarSize.width + 3 * gap
        // Keep the field on the same row as results appear or disappear.
        val preferredWidth = fixedWidth + maxOf(actions.preferredSize.width, JBUI.scale(90)) + JBUI.scale(220)
        val wrap = available < preferredWidth
        val actionsOnTop = wrap && available >= fixedWidth + actionSize.width
        if (layout) {
            val x = insets.left
            val y = insets.top
            val selectorWidth = minOf(selectorSize.width, maxOf(JBUI.scale(82), available - toolbarSize.width - gap))
            val toolbarX = maxOf(selectorWidth + gap, available - toolbarSize.width)
            selector.setBounds(x, y, selectorWidth, rowHeight)
            toolbar?.setBounds(x + toolbarX, y, (available - toolbarX).coerceAtLeast(0), rowHeight)
            val left = if (wrap) 0 else selectorSize.width + gap
            val right = if (wrap) available else toolbarX - gap
            val fieldY = if (wrap) y + rowHeight else y
            val actionX = if (actionsOnTop) selectorWidth + gap else right - actionSize.width
            val actionY = if (actionsOnTop) y else fieldY
            actions.setBounds(x + actionX, actionY + (rowHeight - actionSize.height) / 2, actionSize.width, actionSize.height)
            val end = if (actionsOnTop || !actions.isVisible) right else actionX - gap
            input.setBounds(x + left, fieldY, (end - left).coerceAtLeast(0), rowHeight)
        }
        return Dimension(preferredWidth, (if (wrap) 2 else 1) * rowHeight + insets.top + insets.bottom)
    }
}
