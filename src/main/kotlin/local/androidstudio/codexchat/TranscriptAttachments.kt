package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.nio.file.Path
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class TranscriptAttachments(private val project: Project) : JPanel(BorderLayout()) {
    private val disclosure = chatButton().apply {
        name = "sentAttachmentsToggle"
        horizontalAlignment = JButton.LEADING
        foreground = UIUtil.getContextHelpForeground()
    }
    private val list = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(0, 6, 2, 0)
    }
    private var attachments = emptyList<Attachment>()
    private var expanded = false

    init {
        isOpaque = false
        isVisible = false
        list.isVisible = false
        add(disclosure, BorderLayout.NORTH)
        add(list, BorderLayout.CENTER)
        disclosure.addActionListener {
            expanded = !expanded
            refreshDisclosure()
        }
    }

    fun update(items: List<Attachment>, languageChanged: Boolean = false) {
        if (items == attachments && !languageChanged) return
        attachments = items
        list.removeAll()
        for (attachment in attachments) {
            val icon = when {
                attachment.image -> AllIcons.FileTypes.Image
                attachment.audio -> AllIcons.Actions.ListFiles
                attachment.skill -> AllIcons.Actions.GroupBy
                else -> AllIcons.Actions.ListFiles
            }
            val label = if (attachment.lines == null) attachment.label else ui("{0} · {1} 行", attachment.label, attachment.lines)
            val row = object : JPanel(BorderLayout()) {
                override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
            }.apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
            }
            if (attachment.path.isNotBlank()) {
                row.add(chatButton(label, icon, attachment.path).apply {
                    horizontalAlignment = JButton.LEADING
                    addActionListener { openWorkbenchAttachment(project, attachment) }
                }, BorderLayout.CENTER)
            } else {
                row.add(JBLabel(label, icon, JBLabel.LEADING).apply {
                    useWorkbenchFont()
                    border = JBUI.Borders.empty(3, 7)
                    putClientProperty("html.disable", true)
                }, BorderLayout.CENTER)
            }
            list.add(row)
        }
        isVisible = attachments.isNotEmpty()
        refreshDisclosure()
    }

    private fun refreshDisclosure() {
        disclosure.text = ui("附件 {0}", attachments.size)
        disclosure.icon = if (expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        disclosure.toolTipText = if (expanded) ui("收起附件") else ui("展开附件")
        list.isVisible = expanded
        revalidate()
        repaint()
    }

}

internal fun openWorkbenchAttachment(project: Project, attachment: Attachment) {
    val path = runCatching {
        val stored = Path.of(attachment.path)
        val workspace = project.basePath?.let(Path::of)?.normalize()
        if (stored.isAbsolute) stored else workspace?.resolve(stored)?.normalize()?.takeIf { it.startsWith(workspace) }
    }.getOrNull()
    val file = attachment.file?.takeIf { it.isValid }
        ?: path?.let { LocalFileSystem.getInstance().refreshAndFindFileByPath(it.toString().replace('\\', '/')) }
    if (file == null) {
        Messages.showInfoMessage(project, attachment.path, ui("附件已移除或尚未刷新"))
        return
    }
    val line = attachment.lines?.substringBefore('–')?.substringBefore('-')?.toIntOrNull()
    openWorkbenchFile(project, file, line)
}

internal fun openWorkbenchFile(project: Project, file: VirtualFile, line: Int?, column: Int = 1) {
    // ZIP 已保存在本地，直接定位文件。没有可用编辑器时也要给用户可见的结果。
    if (file.isDirectory) {
        ProjectView.getInstance(project).select(null, file, true)
    } else if (file.extension.equals("zip", ignoreCase = true)) {
        RevealFileAction.openFile(file.toNioPath())
    } else if (line != null && !file.fileType.isBinary) {
        OpenFileDescriptor(project, file, (line - 1).coerceAtLeast(0), column - 1).navigate(true)
    } else if (FileEditorManager.getInstance(project).openFile(file, true).isEmpty()) {
        RevealFileAction.openFile(file.toNioPath())
    }
}
