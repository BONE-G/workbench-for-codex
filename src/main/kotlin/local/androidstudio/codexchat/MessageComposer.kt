package local.androidstudio.codexchat

import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.Cursor
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal class MessageComposer : JBTextArea(3, 24) {
    private val tab = KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0)
    private var prediction: Job? = null
    var placeholder = ""
        set(value) {
            field = value
            if (!hint.isVisible) emptyText.text = value
        }

    // 建议只在输入框上方绘制，不能被复制、撤销、排队或随 Enter 发出去。
    private val hint = object : JTextArea() {
        override fun contains(x: Int, y: Int) = false
    }.apply {
        isOpaque = false
        isEditable = false
        isFocusable = false
        isVisible = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        foreground = JBColor(0x737684, 0x9C9EAB)
        useWorkbenchFont()
    }
    private val accept = chatButton("Tab").apply {
        name = "acceptNextMessage"
        isVisible = false
        isFocusable = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        foreground = JBColor(0x67588D, 0xC2B3E8)
        useWorkbenchFont(WorkbenchFontStyle.SMALL)
        isBorderPainted = true
        border = JBUI.Borders.compound(RoundedLineBorder(JBColor(0xB3ABC9, 0x625977), JBUI.scale(6)), JBUI.Borders.empty(1, 6))
        addActionListener { acceptSuggestion() }
    }

    init {
        add(hint)
        add(accept)
        actionMap.put("acceptNextMessage", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = acceptSuggestion()
        })
        document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = dismissSuggestion()
            override fun removeUpdate(e: DocumentEvent) = dismissSuggestion()
            override fun changedUpdate(e: DocumentEvent) = dismissSuggestion()
        })
    }

    override fun doLayout() {
        super.doLayout()
        if (!hint.isVisible) return
        val size = accept.preferredSize
        val metrics = hint.getFontMetrics(hint.font)
        val gap = JBUI.scale(8)
        val available = width - insets.left - insets.right - size.width - gap - 1
        val textWidth = minOf(available, metrics.stringWidth(hint.text) + JBUI.scale(3)).coerceAtLeast(1)
        val buttonHeight = maxOf(JBUI.scale(19), accept.getFontMetrics(accept.font).height + JBUI.scale(2))
        hint.setBounds(insets.left + 1, insets.top, textWidth, (height - insets.top - insets.bottom).coerceAtLeast(1))
        accept.setBounds(hint.x + textWidth + gap, insets.top + (metrics.height - buttonHeight) / 2,
            size.width, buttonHeight)
    }

    fun offerSuggestion(scope: CoroutineScope, mode: PredictionMode, exchange: CompletedExchange,
                        predict: suspend () -> String?) {
        dismissSuggestion()
        if (mode == PredictionMode.OFF || document.length != 0) return
        prediction = scope.launch {
            val text = (if (mode == PredictionMode.MODEL) predict() else null) ?: exchange.localSuggestion()
            if (!isActive || text.isNullOrBlank() || document.length != 0) return@launch
            emptyText.text = ""
            hint.text = text
            hint.isVisible = true
            accept.toolTipText = ui("按 Tab 采纳，按 Esc 忽略")
            accept.accessibleContext.accessibleName = accept.toolTipText
            accept.isVisible = true
            inputMap.put(tab, "acceptNextMessage")
            toolTipText = "Tab · $text"
            revalidate()
            repaint()
        }
    }

    fun dismissSuggestion() {
        prediction?.cancel()
        prediction = null
        if (!hint.isVisible) return
        inputMap.remove(tab)
        hint.isVisible = false
        hint.text = ""
        accept.isVisible = false
        toolTipText = null
        emptyText.text = placeholder
        repaint()
    }

    private fun acceptSuggestion() {
        if (!hint.isVisible || document.length != 0) return
        val message = hint.text
        dismissSuggestion()
        replaceSelection(message)
        requestFocusInWindow()
    }
}
