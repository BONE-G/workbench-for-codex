package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class TerminalActivityCard : JPanel(BorderLayout()) {
    private val heading = chatButton().apply {
        name = "terminalActivityToggle"
        horizontalAlignment = JButton.LEADING
        foreground = UIUtil.getContextHelpForeground()
    }
    private val details = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(0, 12, 3, 0)
        isVisible = false
    }
    private val commandRows = LinkedHashMap<String, ToolOutputCard>()
    private var commands = emptyList<ChatEntry>()

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        add(heading, BorderLayout.NORTH)
        add(details, BorderLayout.CENTER)
        heading.addActionListener {
            details.isVisible = !details.isVisible
            if (details.isVisible) {
                updateRows()
                if (commands.size == 1) commandRows.values.firstOrNull()?.showOutput()
            }
            updateHeading()
            revalidate()
            repaint()
        }
    }

    fun update(entries: List<ChatEntry>, languageChanged: Boolean = false): Boolean {
        if (entries == commands && !languageChanged) return false
        val before = heading.text
        commands = entries.toList()
        updateHeading()
        val detailsChanged = if (details.isVisible || languageChanged && commandRows.isNotEmpty()) updateRows(languageChanged) else false
        return before != heading.text || detailsChanged
    }

    private fun updateHeading() {
        heading.icon = if (details.isVisible) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        val activity = if (commands.size == 1) ui("终端 · {0}", shortCommand(commands.first().title))
            else ui("终端命令 · {0} 条", commands.size)
        val running = if (commands.any { !it.done }) ui(" · 运行中") else ""
        val label = "$activity$running"
        if (heading.text != label) heading.text = label
        heading.toolTipText = if (details.isVisible) ui("收起终端命令") else ui("展开终端命令")
    }

    private fun updateRows(languageChanged: Boolean = false): Boolean {
        var changed = false
        val retained = commands.mapTo(HashSet()) { it.id }
        for (id in commandRows.keys - retained) {
            commandRows.remove(id)?.let(details::remove)
            changed = true
        }
        for (entry in commands) {
            val row = commandRows.getOrPut(entry.id) {
                ToolOutputCard().also(details::add)
            }
            if (row.update(entry, languageChanged)) changed = true
        }
        return changed
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
}

internal class ToolOutputCard : JPanel(BorderLayout()) {
    private val heading = chatButton().apply {
        name = "toolDetails"
        horizontalAlignment = JButton.LEADING
    }
    private val copyOutput = chatButton(icon = AllIcons.Actions.Copy, hint = ui("复制命令和输出")).apply {
        isVisible = false
        addActionListener { output?.text?.let(::copyWorkbenchText) }
    }
    private var entry: ChatEntry? = null
    private var output: JBTextArea? = null
    private var scroll: JBScrollPane? = null

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(heading, BorderLayout.CENTER)
            add(copyOutput, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        heading.addActionListener {
            val existing = scroll
            if (existing?.isVisible == true) {
                existing.isVisible = false
                updateHeading()
                revalidate()
                repaint()
            } else showOutput()
        }
    }

    fun showOutput() {
        val current = entry ?: return
        if (current.text.isBlank() && current.kind != "command") return
        if (scroll == null) {
            val text = JBTextArea(8, 32).apply {
                isEditable = false
                font = Font(Font.MONOSPACED, Font.PLAIN, workbenchFont().size)
                border = JBUI.Borders.empty(6, 8)
                accessibleContext.accessibleName = ui("工具输出")
            }
            output = text
            scroll = JBScrollPane(text).apply {
                border = JBUI.Borders.empty(0, 8, 4, 4)
                this@ToolOutputCard.add(this, BorderLayout.CENTER)
            }
        }
        scroll?.isVisible = true
        updateOutput(current)
        updateHeading()
        revalidate()
        repaint()
    }

    fun update(next: ChatEntry, languageChanged: Boolean = false): Boolean {
        if (entry == next && !languageChanged) return false
        val previous = heading.text
        entry = next
        if (languageChanged) {
            copyOutput.toolTipText = ui("复制命令和输出")
            copyOutput.accessibleContext.accessibleName = copyOutput.toolTipText
            output?.accessibleContext?.accessibleName = ui("工具输出")
        }
        val visible = scroll?.isVisible == true
        if (visible) updateOutput(next)
        updateHeading()
        return visible || previous != heading.text
    }

    private fun updateHeading() {
        val current = entry ?: return
        val canOpen = current.kind == "command" || current.text.isNotBlank()
        val opened = scroll?.isVisible == true
        heading.icon = if (opened) AllIcons.General.ArrowDown else if (canOpen) AllIcons.General.ArrowRight else null
        val title = if (current.kind == "command") shortCommand(current.title) else current.title.lineSequence().firstOrNull().orEmpty()
        heading.text = title + if (current.done) "" else ui(" · 运行中")
        heading.toolTipText = when {
            !canOpen -> current.title
            opened -> ui("收起输出")
            current.kind == "command" -> ui("查看完整命令和输出")
            else -> ui("查看输出")
        }
        copyOutput.isVisible = opened && current.done
    }

    private fun updateOutput(current: ChatEntry) {
        val area = output ?: return
        val text = if (current.kind == "command" && current.title.isNotBlank()) "${current.title}\n\n${current.text}" else current.text
        val previous = area.text
        if (previous == text) return
        if (previous.isNotEmpty() && text.startsWith(previous)) area.append(text.substring(previous.length))
        else {
            area.text = text
            area.caretPosition = 0
        }
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
}

private val shellPrefix = Regex(
    """(?i)^\s*(?:"[^"\r\n]*(?:powershell|pwsh|cmd)(?:\.exe)?"|[^\s"]*(?:powershell|pwsh|cmd)(?:\.exe)?)\s+(?:.*?\s+)?(?:-command|-c|/c)\s+""",
)

internal fun shortCommand(command: String): String {
    val firstLine = command.trimStart().take(512).lineSequence().firstOrNull().orEmpty()
    val unwrapped = firstLine.replaceFirst(shellPrefix, "").trimStart(' ', '"', '\'')
    val text = unwrapped.trimEnd(' ', '"', '\'').ifBlank { ui("终端命令") }
    return if (text.length > 90) text.take(87) + "…" else text
}
