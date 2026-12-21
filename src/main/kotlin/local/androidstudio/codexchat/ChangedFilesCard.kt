package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class ChangedFilesCard(
    private val project: Project,
    private val scope: CoroutineScope,
    private val onReverse: (ReviewDiff) -> Unit,
    private val onReverseFile: (ReviewDiff, String) -> Unit,
    private val openPatch: (Project, String, String?) -> Unit = ::showPatch,
) : JPanel(BorderLayout()) {
    private val base = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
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
        addActionListener { currentPatch?.let { openPatch(project, it.patch, null) } }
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
    private inner class FileRow(val file: ChangedFile, val action: JButton, val status: JBLabel, val restore: JButton) {
        val key = reviewPath(file.path, base)
        val path = pathLabel(project, file.path)
        // 自动检查只访问项目内的路径，避免历史消息触发对外部目录的访问。
        val target = if (base == null || key.startsWith('/') || ':' in key) null
            else runCatching { base.resolve(key).normalize() }.getOrNull()?.takeIf { it.startsWith(base) }
    }
    private val rows = ArrayList<FileRow>()
    private val watchedPaths = HashSet<String>()
    private var removedPaths: Set<String>? = null
    private var checkFiles: Job? = null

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
            if (expanded) refreshFiles()
        }
    }

    fun update(next: ChatEntry, patch: ReviewDiff?, idle: Boolean, languageChanged: Boolean = false): Boolean {
        if (!languageChanged && entry == next && currentPatch === patch && lastIdle == idle) return false
        val filesChanged = entry?.changedFiles != next.changedFiles
        val refresh = filesChanged || idle && (!lastIdle || currentPatch !== patch)
        lastIdle = idle
        if (languageChanged) {
            viewPatch.text = ui("查看本轮补丁")
            undo.text = ui("还原本轮…")
        }
        if (languageChanged || filesChanged) {
            items.removeAll()
            rows.clear()
            watchedPaths.clear()
            next.changedFiles.forEach { file ->
                val row = object : JPanel(BorderLayout(JBUI.scale(5), 0)) {
                    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
                }.apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                }
                val filename = file.path.replace('\\', '/').substringAfterLast('/')
                val action = chatButton(filename).apply {
                    horizontalAlignment = JButton.LEADING
                }
                row.add(action, BorderLayout.CENTER)
                val status = JBLabel().apply { useWorkbenchFont(WorkbenchFontStyle.SMALL) }
                val statistics = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(6))).apply {
                    isOpaque = false
                    add(status)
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
                val controls = FileRow(file, action, status, restore)
                rows.add(controls)
                action.addActionListener { preview(controls) }
                // 清理整个临时目录时，IDE 可能只通知父目录的删除。
                var target = controls.target
                while (target != null && target != base && watchedPaths.add(target.toString().replace('\\', '/'))) {
                    target = target.parent
                }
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
        if (filesChanged) removedPaths = null
        if (refresh) refreshFiles()
        heading.foreground = if (next.title == ui("本轮完成")) addedColor else JBColor.foreground()
        viewPatch.isVisible = patch?.patch?.isNotBlank() == true
        updateActions()
        updateDisclosure()
        return true
    }

    private fun preview(row: FileRow) {
        row.action.isEnabled = false
        val review = currentPatch
        scope.launch {
            try {
                showFileDiff(project, row.file) {
                    val history = withContext(Dispatchers.IO) { historicalPatch(row.file, review, base) }
                    if (project.isDisposed || row !in rows) return@showFileDiff
                    removedPaths = removedPaths.orEmpty() + row.key
                    updateActions()
                    if (history != null) openPatch(project, history, row.path)
                    else {
                        hint.text = ui("未记录此文件的历史补丁。")
                        hint.isVisible = true
                    }
                }
            } finally {
                row.action.isEnabled = true
            }
        }
    }

    fun refreshAffectedFiles(paths: Set<String>) {
        if (expanded && watchedPaths.any { it in paths }) refreshFiles()
    }

    private fun refreshFiles() {
        val snapshot = rows.toList()
        checkFiles?.cancel()
        checkFiles = scope.launch {
            val removed = withContext(Dispatchers.IO) {
                val missing = HashSet<String>()
                for (row in snapshot) {
                    if (row.file.kind == "delete" || row.target != null && Files.notExists(row.target)) missing.add(row.key)
                }
                missing
            }
            if (removedPaths == removed) return@launch
            removedPaths = removed
            updateActions()
        }
    }

    private fun updateActions() {
        val patch = currentPatch
        val restorable = patch?.remaining.orEmpty().mapTo(HashSet()) { it.path } + patch?.historicalSteps.orEmpty().keys
        val removed = removedPaths
        var hasLiveFiles = false
        for (row in rows) {
            val missing = row.file.kind == "delete" || row.key in removed.orEmpty()
            if (!missing) hasLiveFiles = true
            row.status.isVisible = missing || row.file.kind == "add"
            row.status.text = if (missing) ui("已移除") else ui("新增")
            row.status.foreground = if (missing) removedColor else addedColor
            row.action.toolTipText = if (missing) ui("查看历史补丁 · {0}", row.path) else ui("查看工作区差异 · {0}", row.path)
            row.action.accessibleContext.accessibleName = row.action.toolTipText
            val available = row.key in restorable
            row.restore.isEnabled = lastIdle && removed != null && !missing && available
            row.restore.toolTipText = when {
                missing -> ui("文件已移除，无法恢复。")
                !available -> ui("此文件当前没有可用的恢复补丁")
                !lastIdle -> ui("任务结束后可恢复改动")
                else -> ui("比对并恢复此文件的改动")
            }
            row.restore.accessibleContext.accessibleName = row.restore.toolTipText
        }
        hint.text = if (restorable.isEmpty() && hasLiveFiles) ui("恢复需要此文件的原始补丁。") else ""
        hint.isVisible = hint.text.isNotEmpty()
        undo.isVisible = patch?.canReverse == true && restorable.isNotEmpty()
        val includesRemoved = patch?.remaining.orEmpty().any { it.path in removed.orEmpty() }
        undo.isEnabled = lastIdle && removed != null && !includesRemoved && patch?.canReverse == true && patch.remaining.isNotEmpty()
        undo.toolTipText = if (includesRemoved) ui("本轮包含已移除的文件，请单独恢复其他文件。") else null
        revalidate()
        repaint()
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
