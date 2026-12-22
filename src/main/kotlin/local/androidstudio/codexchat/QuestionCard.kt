package local.androidstudio.codexchat

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

private val questionAccent = JBColor(0x6041B1, 0xBEAAFF)

internal class QuestionCard(first: QuestionRequest, inTurn: Boolean,
    submit: (QuestionRequest, List<String>, Boolean) -> Unit) : JPanel(BorderLayout()) {
    private val surface = ChatSurface().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(10, 12)
    }
    private val header = JBLabel().apply { foreground = questionAccent; useWorkbenchFont(WorkbenchFontStyle.BOLD) }
    private val send = chatButton(primary = true)
    private val titles = mutableListOf<JBTextArea>()
    private val rows = mutableListOf<AnswerOption>()
    private val fields = mutableListOf<JBTextField>()
    private val readers = mutableListOf<() -> String>()
    private var request = first
    private var running = inTurn

    init {
        alignmentX = Component.LEFT_ALIGNMENT
        isOpaque = false
        border = JBUI.Borders.empty(6, 4)
        add(surface)
        surface.add(header)
        for ((index, question) in first.questions.withIndex()) {
            val title = if (first.questions.size == 1) question.title else "${index + 1}. ${question.title}"
            val label = JBTextArea(title).apply {
                useWorkbenchFont()
                isOpaque = false
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                border = JBUI.Borders.empty(6, 0)
            }
            titles.add(label)
            surface.add(label)
            val group = ButtonGroup()
            val field = JBTextField().apply {
                useWorkbenchFont()
                accessibleContext.accessibleName = title
                addActionListener {
                    // 输入法选字时，文档可能还包含未上屏的拼音。
                    if (send.isEnabled && inputMethodRequests.committedTextLength == document.length) {
                        send.doClick(0)
                    }
                }
            }
            fields.add(field)
            for (option in question.options) {
                val row = AnswerOption(option)
                group.add(row)
                rows.add(row)
                surface.add(row)
                row.addActionListener {
                    if (field.text.isNotEmpty()) field.text = ""
                    updateSelection()
                }
            }
            field.document.addDocumentListener(object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) {
                    group.clearSelection()
                    updateSelection()
                }
                override fun removeUpdate(e: DocumentEvent) = updateSelection()
                override fun changedUpdate(e: DocumentEvent) = Unit
            })
            surface.add(JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(4, 0)
                add(field)
            })
            readers.add { group.selection?.actionCommand ?: field.text.trim() }
        }
        surface.add(JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(5)
            add(send, BorderLayout.EAST)
        })
        surface.components.forEach { (it as javax.swing.JComponent).alignmentX = Component.LEFT_ALIGNMENT }
        send.addActionListener {
            val answers = readers.map { it() }
            if (send.isEnabled && answers.none { it.isBlank() }) submit(request, answers, running)
        }
        update(first, inTurn, true, true)
    }

    fun update(next: QuestionRequest, inTurn: Boolean, enabled: Boolean, languageChanged: Boolean): Boolean {
        val changed = languageChanged || request !== next || running != inTurn
        val editable = enabled && !next.sending
        if (!changed && fields.first().isEnabled == editable) return false
        request = next
        running = inTurn
        if (languageChanged) {
            for ((i, field) in fields.withIndex()) {
                field.emptyText.text = if (next.questions[i].options.isEmpty()) ui("输入答案") else ui("或输入其他答案")
            }
        }
        for (row in rows) row.isEnabled = editable
        for (field in fields) field.isEnabled = editable
        send.text = when {
            next.sending -> ui("正在发送答案…")
            inTurn -> ui("发送答案")
            else -> ui("回复并继续")
        }
        updateSelection()
        return changed
    }

    private fun updateSelection() {
        val count = readers.count { it().isNotBlank() }
        header.text = ui("Codex 需要你的输入") + if (readers.size > 1) "   $count/${readers.size}" else ""
        send.isEnabled = fields.first().isEnabled && count == readers.size
    }

    fun fitMessageWidth(available: Int): Boolean {
        val w = (available - insets.left - insets.right - surface.insets.left - surface.insets.right).coerceAtLeast(1)
        var resized = false
        for (title in titles) if (title.fitTextWidth(w)) resized = true
        for (row in rows) if (row.fitWidth(w)) resized = true
        if (resized) (surface.layout as BoxLayout).invalidateLayout(surface)
        return resized
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    override fun getMinimumSize() = Dimension(1, preferredSize.height)
}

// 文字只负责换行和绘制，鼠标事件由整行单选按钮接收，键盘仍使用 Swing 的单选组导航。
private class AnswerOption(option: String) : JRadioButton() {
    private val label = object : JBTextArea(option) {
        override fun contains(x: Int, y: Int) = false
    }.apply {
        isOpaque = false
        isEditable = false
        isFocusable = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        useWorkbenchFont()
    }

    init {
        layout = BorderLayout()
        border = JBUI.Borders.empty(9, 32, 9, 9)
        isOpaque = false
        isRolloverEnabled = true
        isContentAreaFilled = false
        isBorderPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        actionCommand = option
        getAccessibleContext().accessibleName = option
        add(label)
    }

    fun fitWidth(width: Int) = label.fitTextWidth((width - insets.left - insets.right).coerceAtLeast(1))

    override fun getPreferredSize() = Dimension(1, label.preferredSize.height + insets.top + insets.bottom)
    override fun getMinimumSize() = preferredSize
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun paintComponent(g: Graphics) {
        val canvas = g.create() as Graphics2D
        try {
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val highlighted = isSelected || isFocusOwner || model.isRollover
            val radius = JBUI.scale(10)
            val pad = JBUI.scale(2)
            canvas.color = if (highlighted) chatSelection else chatBackground
            canvas.fillRoundRect(1, pad, width - 2, height - 2 * pad, radius, radius)
            canvas.color = if (highlighted) questionAccent else chatOutline
            canvas.stroke = BasicStroke(if (isSelected || isFocusOwner) 2f else 1f)
            canvas.drawRoundRect(1, pad, width - 3, height - 2 * pad, radius, radius)
            val size = JBUI.scale(14)
            val x = JBUI.scale(10)
            val y = (height - size) / 2
            canvas.color = if (isSelected) questionAccent else JBColor.GRAY
            canvas.drawOval(x, y, size, size)
            if (isSelected) {
                val gap = JBUI.scale(3)
                canvas.fillOval(x + gap, y + gap, size - 2 * gap, size - 2 * gap)
            }
        } finally {
            canvas.dispose()
        }
    }
}
