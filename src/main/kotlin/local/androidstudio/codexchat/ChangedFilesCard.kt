package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.nio.file.Path
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class ChangedFilesCard(
    private val project: Project,
    private val scope: CoroutineScope,
    private val onReverse: (ReviewDiff) -> Unit,
    private val onReverseFile: (ReviewDiff, String) -> Unit,
) : JPanel(BorderLayout()) {
    private val heading = chatButton(icon = AllIcons.Actions.Diff).apply {
        name = "changedFilesToggle"
        horizontalAlignment = JButton.LEADING
        useWorkbenchFont(WorkbenchFontStyle.BOLD)
    }
    private val items = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
    }
    private val hint = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        useWorkbenchFont(WorkbenchFontStyle.SMALL)
        border = JBUI.Borders.empty(2, 7)
    }
    private val viewPatch = chatButton(ui("查看本轮补丁"), AllIcons.Actions.Diff).apply {
        addActionListener { currentPatch?.let { showPatch(project, it.patch) } }
    }
    private val undo = chatButton(ui("还原本轮…")).apply {
        addActionListener { currentPatch?.let(onReverse) }
    }
    private val content = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(items)
        add(hint)
        add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            add(viewPatch)
            add(undo)
        })
        components.forEach { (it as javax.swing.JComponent).alignmentX = Component.LEFT_ALIGNMENT }
    }
    private var expanded = true
    private var entry: ChatEntry? = null
    private var currentPatch: ReviewDiff? = null
    private var lastIdle = false
    private val restoreButtons = LinkedHashMap<String, JButton>()

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        border = JBUI.Borders.empty(8, 4, 7, 3)
        add(ChatSurface(JBColor(0xF4F8FE, 0x252B35)).apply {
            layout = BorderLayout()
            border = JBUI.Borders.empty(4, 6, 5, 6)
            add(heading, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        heading.addActionListener {
            expanded = !expanded
            updateDisclosure()
        }
    }

    fun update(next: ChatEntry, patch: ReviewDiff?, idle: Boolean, languageChanged: Boolean = false): Boolean {
        val canUndo = idle && patch?.canReverse == true && patch.remaining.isNotEmpty()
        if (!languageChanged && entry == next && currentPatch === patch && lastIdle == idle) return false
        lastIdle = idle
        if (languageChanged) {
            viewPatch.text = ui("查看本轮补丁")
            undo.text = ui("还原本轮…")
        }
        if (languageChanged || entry?.changedFiles != next.changedFiles) {
            items.removeAll()
            restoreButtons.clear()
            next.changedFiles.forEach { file ->
                val row = object : JPanel(BorderLayout(JBUI.scale(5), 0)) {
                    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
                }.apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                }
                val path = pathLabel(project, file.path)
                val filename = path.replace('\\', '/').substringAfterLast('/')
                val action = chatButton(filename, hint = ui("查看工作区差异 · {0}", path)).apply {
                    horizontalAlignment = JButton.LEADING
                    addActionListener {
                        isEnabled = false
                        scope.launch {
                            try {
                                showFileDiff(project, file.path, file.kind)
                            } finally {
                                isEnabled = true
                            }
                        }
                    }
                }
                row.add(action, BorderLayout.CENTER)
                val statistics = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(6))).apply {
                    isOpaque = false
                    if (file.kind == "add" || file.kind == "delete") add(JBLabel(if (file.kind == "add") ui("新增") else ui("删除")).apply {
                        foreground = if (file.kind == "add") addedColor else removedColor
                        useWorkbenchFont(WorkbenchFontStyle.SMALL)
                    })
                    file.counts?.let { counts ->
                        if (counts.added > 0) add(JBLabel("+${counts.added}").apply {
                            useWorkbenchFont()
                            foreground = addedColor
                        })
                        if (counts.removed > 0) add(JBLabel("-${counts.removed}").apply {
                            useWorkbenchFont()
                            foreground = removedColor
                        })
                    }
                }
                val restore = chatButton(icon = AllIcons.Actions.Rollback, hint = ui("恢复…")).apply {
                    addActionListener { currentPatch?.let { onReverseFile(it, file.path) } }
                }
                restoreButtons[file.path] = restore
                row.add(JPanel(BorderLayout(JBUI.scale(3), 0)).apply {
                    isOpaque = false
                    add(statistics, BorderLayout.CENTER)
                    add(restore, BorderLayout.EAST)
                }, BorderLayout.EAST)
                items.add(row)
            }
        }
        entry = next
        currentPatch = patch
        val base = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
        val restorable = patch?.remaining.orEmpty().mapTo(HashSet()) { it.path } + patch?.historicalSteps.orEmpty().keys
        for ((path, restore) in restoreButtons) {
            val available = reviewPath(path, base) in restorable
            restore.isEnabled = idle && available
            restore.toolTipText = when {
                !available -> ui("此文件当前没有可用的恢复补丁")
                !idle -> ui("任务结束后可恢复改动")
                else -> ui("比对并恢复此文件的改动")
            }
        }
        heading.foreground = if (next.title == ui("本轮完成")) addedColor else JBColor.foreground()
        hint.text = when {
            restorable.isEmpty() -> ui("恢复需要此文件的原始补丁。")
            else -> ""
        }
        hint.isVisible = hint.text.isNotEmpty()
        viewPatch.isVisible = patch?.patch?.isNotBlank() == true
        undo.isVisible = patch?.canReverse == true && restorable.isNotEmpty()
        undo.isEnabled = canUndo
        updateDisclosure()
        return true
    }

    private fun updateDisclosure() {
        val change = entry ?: return
        val count = change.changedFiles.size
        val summary = if (count == 0) change.title else ui("{0}  ·  {1} 个变更文件", change.title, count)
        heading.text = summary
        heading.icon = if (expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        heading.toolTipText = if (expanded) ui("收起变更") else ui("展开变更")
        content.isVisible = expanded
        revalidate()
        repaint()
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    companion object {
        private val addedColor = JBColor(0x257044, 0x90CDA6)
        private val removedColor = JBColor(0xAF3D48, 0xFF8A97)
    }
}
