package local.androidstudio.codexchat

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.diff.impl.patch.PatchReader
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributeView
import java.util.concurrent.TimeUnit
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

internal data class RestoreHunk(val id: Int, val line: Int, val text: String) {
    val counts: LineChanges
        get() {
            val lines = text.lineSequence().drop(1).toList()
            return LineChanges(lines.count { it.startsWith('+') }, lines.count { it.startsWith('-') })
        }

    fun preview(): Pair<String, String> {
        val before = StringBuilder()
        val after = StringBuilder()
        for (row in text.lineSequence().drop(1)) {
            if (row.startsWith(' ') || row.startsWith('-')) before.appendLine(row.substring(1))
            if (row.startsWith(' ') || row.startsWith('+')) after.appendLine(row.substring(1))
        }
        return before.toString() to after.toString()
    }
}

internal data class RestoreFilePatch(
    val path: String,
    val previousPath: String?,
    val header: String,
    val hunks: List<RestoreHunk>,
    val canSelectHunks: Boolean,
) {
    fun text(selected: Set<Int> = hunks.mapTo(HashSet()) { it.id }): String {
        if (canSelectHunks && selected.isEmpty()) return ""
        return header + hunks.filter { it.id in selected || !canSelectHunks }.joinToString("") { it.text }
    }
}

private val fileHeader = Regex("(?m)^diff --git ")
private val hunkHeader = Regex("""(?m)^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@[^\r\n]*""")
private val structuralChange = Regex("(?m)^(?:old mode |new mode |rename (?:from|to) |copy (?:from|to) |GIT binary patch)")

internal fun reviewPath(path: String, cwd: Path?): String {
    val file = runCatching { Path.of(path).normalize() }.getOrNull()
    return if (file != null && cwd != null && file.isAbsolute && file.startsWith(cwd)) {
        cwd.relativize(file).toString().replace('\\', '/')
    } else (file?.toString() ?: path).replace('\\', '/')
}

internal fun splitRestorePatch(patch: String): List<RestoreFilePatch> {
    val starts = fileHeader.findAll(patch).map { it.range.first }.toList()
    if (starts.isEmpty()) return emptyList()
    val files = starts.mapIndexedNotNull { index, start ->
        val part = patch.substring(start, starts.getOrElse(index + 1) { patch.length })
        val file = runCatching { PatchReader(part).apply { parseAllPatches() }.allPatches.singleOrNull() }
            .getOrNull() ?: return@mapIndexedNotNull null
        val rawPath = if (file.isDeletedFile) file.beforeName else file.afterName
        val path = rawPath?.let(::safePatchPath) ?: return@mapIndexedNotNull null
        val previous = if (file.isNewFile) null else file.beforeName?.let(::safePatchPath)
        if (!file.isNewFile && previous == null) return@mapIndexedNotNull null
        if (part.contains("\nBinary files ") && !part.contains("\nGIT binary patch")) return@mapIndexedNotNull null
        val hunks = readHunks(part)
        val header = part.substring(0, hunkHeader.find(part)?.range?.first ?: part.length)
        val selectable = !file.isNewFile && !file.isDeletedFile && previous == path &&
            hunks.isNotEmpty() && !structuralChange.containsMatchIn(header)
        RestoreFilePatch(path, previous, header, hunks, selectable)
    }
    return files.groupBy { it.path }.values.mapNotNull { it.singleOrNull() }
}

private fun readHunks(patch: String): List<RestoreHunk> {
    val markers = hunkHeader.findAll(patch).toList()
    return markers.mapIndexed { number, marker ->
        val from = marker.range.first
        val to = markers.getOrNull(number + 1)?.range?.first ?: patch.length
        RestoreHunk(number, marker.groupValues[1].toIntOrNull() ?: 0, patch.substring(from, to))
    }
}

internal fun restoreFromHistory(edit: ChangedFile, cwd: Path?): RestoreFilePatch? {
    val path = safePatchPath(reviewPath(edit.path, cwd)) ?: return null
    val raw = edit.diff ?: return null
    if (raw.startsWith("diff --git ")) return splitRestorePatch(raw).singleOrNull()?.takeIf { it.path == path }
    fun quoted(prefix: String): String = "\"" + "$prefix/$path".replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r") + "\""
    val old = quoted("a")
    val new = quoted("b")
    val prefix = "diff --git $old $new\n"
    if (edit.kind == "add" && '\u0000' !in raw) {
        // 新增文件项的 diff 是写入内容。反向应用前，Git 会确认整个文件仍与补丁匹配。
        val header = prefix + "new file mode 100644\n"
        if (raw.isEmpty()) return RestoreFilePatch(path, null, header, emptyList(), false)
        val lines = raw.removeSuffix("\n").split('\n')
        val end = if (raw.endsWith('\n')) "" else "\\ No newline at end of file\n"
        val hunk = "@@ -0,0 +1,${lines.size} @@\n" + lines.joinToString("") { "+$it\n" } + end
        return RestoreFilePatch(path, null, header + "--- /dev/null\n+++ $new\n", listOf(RestoreHunk(0, 1, hunk)), false)
    }
    if (edit.kind != "update" || edit.movePath != null || hunkHeader.find(raw)?.range?.first != 0) return null
    // 用固定路径校验差异块结构，实际路径来自这条文件记录，保留 Git 所需的路径转义。
    val data = if (raw.endsWith('\n')) raw else "$raw\n"
    val verified = runCatching {
        PatchReader("diff --git a/file b/file\n--- a/file\n+++ b/file\n$data").apply { parseAllPatches() }.allPatches.singleOrNull()
    }.getOrNull() ?: return null
    if (verified.isNewFile || verified.isDeletedFile) return null
    return RestoreFilePatch(path, path, prefix + "--- $old\n+++ $new\n", readHunks(data), true)
}

internal fun compareHistoricalEdits(cwd: Path, steps: List<RestoreFilePatch>): RestoreFilePatch {
    require(steps.isNotEmpty())
    val path = steps.first().path
    require(steps.all { it.path == path && (it.previousPath == null || it.previousPath == path) })
    val base = cwd.toRealPath()
    val file = base.resolve(path).normalize()
    require(file.startsWith(base) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && file.toRealPath().startsWith(base)) {
        ui("文件已移除或尚未刷新")
    }
    val scratch = Files.createTempDirectory("codex-workbench-restore-")
    try {
        val repo = Files.createDirectory(scratch.resolve("repo"))
        val workingCopy = repo.resolve(path).normalize()
        require(workingCopy.startsWith(repo))
        Files.createDirectories(workingCopy.parent)
        Files.copy(file, workingCopy)
        val output = scratch.resolve("git-output.txt")
        fun git(vararg arguments: String): String {
            val command = listOf("git", "-C", repo.toString(), "-c", "core.autocrlf=false", "--no-pager") + arguments
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).apply {
                environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                environment()["GIT_CONFIG_GLOBAL"] = if (com.intellij.openapi.util.SystemInfo.isWindows) "NUL" else "/dev/null"
            }.start()
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException(ui("Git 操作超时"))
            }
            val message = Files.readString(output)
            if (process.exitValue() != 0) throw IOException(message.take(500).ifBlank { ui("Git 操作失败") })
            return message
        }
        git("init", "-q")
        // applyReversePatch 也启动 Git，临时仓库须保留原始行尾。
        git("config", "core.autocrlf", "false")
        val staged = git("hash-object", "-w", "--no-filters", "--", path).trim()
        git("update-index", "--add", "--cacheinfo", "100644,$staged,$path")
        for (step in steps.asReversed()) applyReversePatch(repo, step.text(), listOf(step))
        val patch = git("-c", "core.quotePath=false", "diff", "--binary", "--no-ext-diff", "--no-textconv",
            "--color=never", "-R", "--src-prefix=b/", "--dst-prefix=a/", "--", path)
        return splitRestorePatch(patch).singleOrNull()?.takeIf { it.path == path }
            ?: error(ui("无法从历史编辑中得到可恢复的改动"))
    } finally {
        Files.walk(scratch).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { entry ->
                try {
                    Files.deleteIfExists(entry)
                } catch (error: AccessDeniedException) {
                    // Git 在 Windows 上把对象文件标为只读，先清除临时副本的属性。
                    val dos = Files.getFileAttributeView(entry, DosFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (dos == null || !dos.readAttributes().isReadOnly) throw error
                    dos.setReadOnly(false)
                    Files.deleteIfExists(entry)
                }
            }
        }
    }
}

private fun safePatchPath(path: String): String? {
    val normalized = reviewPath(path, null)
    if (normalized.isBlank() || normalized == "." || normalized.startsWith('/') ||
        normalized == ".." || normalized.startsWith("../") || ':' in normalized) return null
    return normalized
}

internal class FileRestoreDialog(private val project: Project, private val file: RestoreFilePatch) : DialogWrapper(project, true) {
    private val selected = file.hunks.mapTo(LinkedHashSet()) { it.id }
    private val preview = JPanel(BorderLayout())
    private val count = JBLabel()
    private val boxes = LinkedHashMap<Int, JBCheckBox>()
    private val diffPanel by lazy { DiffManager.getInstance().createRequestPanel(project, disposable, null) }
    val selection: Set<Int> get() = selected.toSet()

    init {
        title = ui("恢复文件改动")
        setOKButtonText(if (file.canSelectHunks) ui("恢复所选") else ui("恢复整个文件"))
        init()
        file.hunks.firstOrNull()?.let(::compare)
        updateSelection()
    }

    override fun createCenterPanel(): JComponent {
        val label = JBLabel(file.path).apply {
            putClientProperty("html.disable", true)
            toolTipText = file.path
            border = JBUI.Borders.empty(0, 1, 8, 1)
        }
        if (file.hunks.isEmpty()) {
            preview.add(JBLabel(ui("此补丁记录了文件本身的变更，按整个文件恢复。")), BorderLayout.NORTH)
        } else preview.add(diffPanel.component, BorderLayout.CENTER)

        val parts = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            for (hunk in file.hunks) {
                val counts = hunk.counts
                val caption = ui("第 {0} 行 · +{1} -{2}", hunk.line, counts.added, counts.removed)
                val row = JPanel(BorderLayout(JBUI.scale(3), 0)).apply { alignmentX = Component.LEFT_ALIGNMENT }
                if (file.canSelectHunks) {
                    val box = JBCheckBox(caption, true).apply {
                        addActionListener {
                            if (isSelected) selected.add(hunk.id) else selected.remove(hunk.id)
                            compare(hunk)
                            updateSelection()
                        }
                    }
                    boxes[hunk.id] = box
                    row.add(box, BorderLayout.CENTER)
                } else row.add(JBLabel(caption), BorderLayout.CENTER)
                row.add(chatButton(ui("比对")).apply { addActionListener { compare(hunk) } }, BorderLayout.EAST)
                add(row)
            }
        }
        val list = JPanel(BorderLayout()).apply {
            add(count, BorderLayout.NORTH)
            add(JBScrollPane(parts), BorderLayout.CENTER)
            if (file.canSelectHunks) add(JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply {
                add(chatButton(ui("全选")).apply { addActionListener { setAll(true) } })
                add(chatButton(ui("清空选择")).apply { addActionListener { setAll(false) } })
            }, BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout()).apply {
            preferredSize = JBUI.size(850, 460)
            add(label, BorderLayout.NORTH)
            add(if (file.hunks.isEmpty()) preview else JBSplitter(false, 0.32f).apply {
                firstComponent = list
                secondComponent = preview
            }, BorderLayout.CENTER)
        }
    }

    private fun setAll(value: Boolean) {
        selected.clear()
        if (value) selected.addAll(boxes.keys)
        boxes.values.forEach { it.isSelected = value }
        updateSelection()
    }

    private fun compare(hunk: RestoreHunk) {
        val factory = DiffContentFactory.getInstance()
        val name = file.path.substringAfterLast('/')
        val type = FileTypeManager.getInstance().getFileTypeByFileName(name)
        val (before, after) = hunk.preview()
        diffPanel.setRequest(SimpleDiffRequest(name, factory.create(project, before, type), factory.create(project, after, type),
            ui("本轮修改前"), ui("本轮修改后")))
    }

    private fun updateSelection() {
        count.text = if (file.canSelectHunks) ui("已选 {0}/{1} 个差异块", selected.size, file.hunks.size)
            else ui("按整个文件恢复")
        isOKActionEnabled = !file.canSelectHunks || selected.isNotEmpty()
    }
}
