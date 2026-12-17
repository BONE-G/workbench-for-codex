package local.androidstudio.codexchat

import com.google.gson.JsonObject
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diff.impl.patch.PatchLine
import com.intellij.openapi.diff.impl.patch.PatchReader
import com.intellij.openapi.diff.impl.patch.PatchSyntaxException
import com.intellij.openapi.diff.impl.patch.TextFilePatch
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.vcsUtil.VcsUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class LineChanges(val added: Int, val removed: Int)
internal data class ChangedFile(
    val path: String,
    val kind: String,
    val counts: LineChanges? = null,
    val diff: String? = null,
    val movePath: String? = null,
)
internal data class ChangeSummary(val files: List<ChangedFile>, val canReverse: Boolean)

internal fun summarizeChanges(edits: List<ChangedFile>, patch: String?, cwd: Path?): ChangeSummary {
    // 移动后点击应定位新文件，和补丁的 afterName 使用同一路径。
    val byPath = edits.filter { it.path.isNotBlank() }.groupBy { reviewPath(it.movePath ?: it.path, cwd) }
    val files = byPath.mapValuesTo(LinkedHashMap()) { (_, editsForFile) ->
        val last = editsForFile.last()
        // 多次修改同一文件时，单次编辑行数不能当成整轮净变化。
        last.copy(path = last.movePath ?: last.path, counts = if (editsForFile.size == 1) last.counts else null,
            diff = null, movePath = null)
    }
    if (patch.isNullOrBlank()) return ChangeSummary(files.values.toList(), false)
    val parsed = try {
        PatchReader(patch).apply { parseAllPatches() }.allPatches
    } catch (_: PatchSyntaxException) {
        return ChangeSummary(files.values.toList(), false)
    }
    val patchedPaths = HashSet<String>()
    for (file in parsed) {
        val path = (if (file.isDeletedFile) file.beforeName else file.afterName)?.takeIf(String::isNotBlank) ?: continue
        val key = reviewPath(path, cwd)
        val previous = files[key]
        patchedPaths.add(key)
        val counts = (file as? TextFilePatch)?.takeIf { it.hunks.isNotEmpty() }?.let { text ->
            var added = 0
            var removed = 0
            for (hunk in text.hunks) for (line in hunk.lines) {
                if (line.type == PatchLine.Type.ADD) added++
                if (line.type == PatchLine.Type.REMOVE) removed++
            }
            LineChanges(added, removed)
        }
        files[key] = ChangedFile(previous?.path ?: path, when {
            file.isNewFile -> "add"
            file.isDeletedFile -> "delete"
            else -> previous?.kind ?: "update"
        }, counts)
    }
    return ChangeSummary(files.values.toList(), patchedPaths.isNotEmpty() && patchedPaths.containsAll(byPath.keys))
}

internal fun readChangedFiles(item: JsonObject): List<ChangedFile> {
    if (item.str("type") != "fileChange" || item.str("status") != "completed") return emptyList()
    return item.arr("changes").objects().mapNotNull { edit ->
        val path = edit.str("path").ifBlank { return@mapNotNull null }
        var hunk = false
        var added = 0
        var removed = 0
        val diff = edit.str("diff")
        for (line in diff.lineSequence()) {
            when {
                line.startsWith("@@ ") -> hunk = true
                hunk && line.startsWith('+') -> added++
                hunk && line.startsWith('-') -> removed++
            }
        }
        val changeKind = edit.obj("kind")
        ChangedFile(path, changeKind.str("type"), if (hunk) LineChanges(added, removed) else null,
            diff.takeIf(String::isNotBlank), changeKind.str("movePath").ifBlank { null })
    }
}

internal fun showPatch(project: Project, patch: String) {
    val factory = DiffContentFactory.getInstance()
    DiffManager.getInstance().showDiff(project, SimpleDiffRequest(ui("Codex 本轮补丁"),
        factory.create(project, "", PlainTextFileType.INSTANCE),
        factory.create(project, patch, PlainTextFileType.INSTANCE), ui("补丁前"), ui("本轮补丁")))
}

internal suspend fun showFileDiff(project: Project, path: String, kind: String) {
    try {
        val resolved = project.basePath?.let { Path.of(it).resolve(path).normalize() } ?: Path.of(path)
        val localPath = resolved.toString().replace('\\', '/')
        val local = LocalFileSystem.getInstance()
        val file = local.findFileByPath(localPath)?.takeIf { it.isValid }
            ?: withContext(Dispatchers.IO) { local.refreshAndFindFileByNioFile(resolved) }
        if (project.isDisposed) return
        if (file != null && (file.isDirectory || file.fileType.isBinary)) {
            openWorkbenchFile(project, file, null)
            return
        }
        val changes = ChangeListManager.getInstance(project)
        val change = if (file != null) changes.getChange(file) else changes.getChange(VcsUtil.getFilePath(localPath, false))
        val contents = DiffContentFactory.getInstance()
        val before = withContext(Dispatchers.IO) { change?.beforeRevision?.content }
        if (project.isDisposed) return
        if (file == null) {
            if (before != null) {
                DiffManager.getInstance().showDiff(project, SimpleDiffRequest(resolved.fileName.toString(),
                    contents.create(project, before, PlainTextFileType.INSTANCE), contents.createEmpty(), ui("版本库"), ui("已删除")))
            } else Messages.showInfoMessage(project, path, ui("文件已移除或尚未刷新"))
            return
        }
        if (before.isNullOrEmpty() && change == null && kind != "add") {
            openWorkbenchFile(project, file, null)
            return
        }
        val after = readAction { if (file.isValid) FileDocumentManager.getInstance().getDocument(file) else null }
        if (after == null) {
            if (file.isValid) openWorkbenchFile(project, file, null)
            else Messages.showInfoMessage(project, path, ui("文件已移除或尚未刷新"))
            return
        }
        DiffManager.getInstance().showDiff(project, SimpleDiffRequest(file.name, contents.create(project, before.orEmpty(), file.fileType),
            contents.create(project, after), ui("版本库"), ui("当前工作区")))
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        Messages.showErrorDialog(project, errorText(error), ui("无法查看差异"))
    }
}

internal fun verifySavedFiles(project: Project, paths: Set<Path>? = null): Boolean {
    val unsaved = FileDocumentManager.getInstance().unsavedDocuments.any {
        val file = FileDocumentManager.getInstance().getFile(it)
        file != null && if (paths == null) ProjectFileIndex.getInstance(project).isInContent(file)
        else runCatching { file.toNioPath().normalize() in paths }.getOrDefault(false)
    }
    if (unsaved) {
        Messages.showWarningDialog(project, ui("请先保存要恢复的文件。"), ui("恢复改动"))
        return false
    }
    return true
}

internal fun applyReversePatch(cwd: Path, patch: String) {
    require(patch.isNotBlank()) { ui("没有可还原的补丁") }
    val patchFile = Files.createTempFile("codex-studio-patch-", ".diff")
    val outputFile = Files.createTempFile("codex-studio-git-", ".log")
    try {
        fun git(vararg args: String): String {
            val builder = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true)
                .redirectOutput(outputFile.toFile()).redirectInput(patchFile.toFile())
            val process = builder.start()
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException(ui("Git 操作超时"))
            }
            val output = Files.newBufferedReader(outputFile).use { reader ->
                val message = CharArray(4000)
                val length = reader.read(message)
                if (length <= 0) "" else String(message, 0, length).trim()
            }
            if (process.exitValue() != 0) throw IOException(output.ifBlank { ui("Git 操作失败") })
            return output
        }
        val root = Path.of(git("rev-parse", "--show-toplevel")).toRealPath()
        require(root == cwd.toRealPath()) { ui("请从补丁对应的 Git 仓库根目录操作") }
        Files.writeString(patchFile, if (patch.endsWith('\n')) patch else patch + "\n")
        git("apply", "--reverse", "--check", "-")
        git("apply", "--reverse", "-")
    } finally {
        Files.deleteIfExists(patchFile)
        Files.deleteIfExists(outputFile)
    }
}
