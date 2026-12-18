package local.androidstudio.codexchat

import com.google.gson.JsonArray
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

internal const val WORKBENCH_NAME = "Codex 工作台"
internal const val SETTINGS_ID = "local.androidstudio.codexchat.settings"
private const val EXECUTABLE_KEY = "local.codexChat.executable"
internal const val INLINE_KEY = "local.codexChat.inlineCompletion"
internal const val COMMIT_MODEL_KEY = "local.codexChat.commitModel"
internal const val COMMIT_EFFORT_KEY = "local.codexChat.commitEffort"
internal const val DEFAULT_COMMIT_EFFORT = "low"
internal var commitModelIds = emptyList<String>()
internal const val MISSING_CODEX = "找不到 Codex CLI。请配置可执行文件，或安装后重试。"
internal const val INVALID_CODEX_PATH = "已设置的 Codex 路径不可执行。请重新选择，或清空后自动查找。"

internal class CodexUnavailable(val messageKey: String) : IllegalStateException(ui(messageKey))
internal data class CodexLocation(val path: Path?, val problem: String? = null) {
    fun requirePath(): Path = path ?: throw CodexUnavailable(problem ?: MISSING_CODEX)
}

internal fun codexLocation(): CodexLocation {
    val configured = PropertiesComponent.getInstance().getValue(EXECUTABLE_KEY).orEmpty()
    val arm = System.getProperty("os.arch").lowercase() in setOf("arm64", "aarch64")
    val platform = if (arm) "arm64" else "x64"
    val arch = if (arm) "aarch64" else "x86_64"
    val agent = when {
        SystemInfo.isWindows -> "codex-win32-$platform/vendor/$arch-pc-windows-msvc/bin/codex.exe"
        SystemInfo.isMac -> "codex-darwin-$platform/vendor/$arch-apple-darwin/bin/codex"
        else -> null
    }
    val versions = Path.of(PathManager.getSystemPath(), "acp-agents", "codex-acp")
    return locateCodex(configured, System.getenv("PATH").orEmpty(), System.getProperty("user.home"),
        SystemInfo.isWindows, SystemInfo.isMac, agent?.let { versionedAgentPaths(versions, it) }.orEmpty(),
        windowsFallbacks = if (SystemInfo.isWindows) windowsCodexPaths(System.getenv("PATH").orEmpty(), arm,
            System.getenv("APPDATA"), System.getenv("LOCALAPPDATA"), System.getenv("NPM_CONFIG_PREFIX")) else emptyList())
}

internal fun findCodex(): Path? = codexLocation().path

internal fun codexExecutable(path: Path, windows: Boolean): Boolean =
    path.isAbsolute && Files.isRegularFile(path) &&
        if (windows) path.fileName.toString().endsWith(".exe", true) else Files.isExecutable(path)

internal fun macCodexBinDirs(home: String?): List<Path> = buildList {
    add(Path.of("/opt/homebrew/bin"))
    add(Path.of("/usr/local/bin"))
    val user = home?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { it.isAbsolute }
    user?.let {
        add(it.resolve(".local/bin"))
        add(it.resolve(".npm-global/bin"))
        add(it.resolve(".volta/bin"))
    }
}

private fun absoluteCodexDir(value: String?): Path? = value?.let {
    runCatching { Path.of(it.trim().trim('"')) }.getOrNull()
}?.takeIf { it.isAbsolute }

internal fun windowsCodexPaths(path: String, arm: Boolean, appData: String?, localAppData: String?,
    npmPrefix: String?): List<Path> = buildList {
    val platform = if (arm) "arm64" else "x64"
    val triple = if (arm) "aarch64-pc-windows-msvc" else "x86_64-pc-windows-msvc"
    val vendorBin = "vendor/$triple/bin/codex.exe"
    val platformModule = "@openai/codex-win32-$platform/$vendorBin"
    val npmDir = absoluteCodexDir(appData)?.resolve("npm")
    // npm exposes codex.cmd to terminals. Run the genuine package's native .exe instead of invoking cmd.exe.
    val prefixes = (path.split(';').mapNotNull(::absoluteCodexDir) + listOfNotNull(absoluteCodexDir(npmPrefix), npmDir)).distinct()
    for (prefix in prefixes) {
        add(prefix.resolve("codex.exe"))
        val modules = prefix.resolve("node_modules")
        add(modules.resolve("@openai/codex/node_modules/$platformModule"))
        add(modules.resolve(platformModule))
        add(modules.resolve("@openai/codex/$vendorBin"))
    }
    absoluteCodexDir(localAppData)?.let { add(it.resolve("Microsoft/WinGet/Links/codex.exe")) }
}

internal fun locateCodex(configured: String, path: String, home: String?, windows: Boolean, mac: Boolean,
    agentPaths: List<Path> = emptyList(), macDirs: List<Path> = if (mac) macCodexBinDirs(home) else emptyList(),
    windowsFallbacks: List<Path> = emptyList()): CodexLocation {
    val explicit = configured.trim()
    if (explicit.isNotEmpty()) {
        val file = runCatching { Path.of(explicit) }.getOrNull()?.takeIf { codexExecutable(it, windows) }
        return CodexLocation(file?.normalize(), if (file == null) INVALID_CODEX_PATH else null)
    }
    val binary = if (windows) "codex.exe" else "codex"
    // Ignore empty and relative PATH entries: a project folder must not silently supply a binary.
    val pathDirs = path.split(if (windows) ';' else File.pathSeparatorChar).mapNotNull(::absoluteCodexDir)
    val file = ((pathDirs + macDirs).map { it.resolve(binary) } + windowsFallbacks + agentPaths).distinct()
        .firstOrNull { codexExecutable(it, windows) }
    return CodexLocation(file?.normalize(), if (file == null) MISSING_CODEX else null)
}

private fun versionedAgentPaths(versions: Path, vendorPath: String): List<Path> {
    if (!Files.isDirectory(versions)) return emptyList()
    return runCatching {
        Files.list(versions).use { children ->
            children.filter(Files::isDirectory).sorted(compareByDescending<Path> {
                runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0)
            }).map { it.resolve("node_modules/@openai/$vendorPath") }.toList()
        }
    }.getOrDefault(emptyList())
}

internal class CommitGenerationSettings : JPanel(BorderLayout(0, JBUI.scale(4))) {
    private val models = ComboBox((listOf("") + commitModelIds).toTypedArray()).apply {
        isEditable = true
        prototypeDisplayValue = "mmm-mmmmm-mmmmm-mmmm"
    }
    private val efforts = ComboBox(arrayOf("", "minimal", "low", "medium", "high", "xhigh")).apply {
        renderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?,
                index: Int, selected: Boolean, focused: Boolean): java.awt.Component =
                super.getListCellRendererComponent(list, effortLabel(value?.toString().orEmpty()), index, selected, focused)
        }
    }
    private val modelLabel = JBLabel().apply { labelFor = models }
    private val reasoningCaption = JBLabel().apply { labelFor = efforts }
    private val help = JBLabel()
    private val promptSettings = CommitPromptSettings()
    private val model get() = models.editor.item?.toString()?.trim().orEmpty()
    private val effort get() = efforts.selectedItem as? String ?: DEFAULT_COMMIT_EFFORT
    val preferredFocus: JComponent get() = promptSettings.editor

    init {
        alignmentX = java.awt.Component.LEFT_ALIGNMENT
        add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            add(modelLabel)
            add(models)
            add(reasoningCaption)
            add(efforts)
        }, BorderLayout.NORTH)
        add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(help, BorderLayout.NORTH)
            add(promptSettings, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        refreshLabels()
        reset()
    }

    fun refreshLabels() {
        modelLabel.text = ui("提交信息模型")
        reasoningCaption.text = ui("推理强度")
        help.text = ui("模型留空时使用 Codex 默认模型，也可输入模型 ID。")
        promptSettings.refreshLabels()
    }

    fun isModified(settings: PropertiesComponent): Boolean =
        model != settings.getValue(COMMIT_MODEL_KEY).orEmpty() ||
            effort != settings.getValue(COMMIT_EFFORT_KEY, DEFAULT_COMMIT_EFFORT) ||
            promptSettings.snapshot() != CommitPromptTemplates.read(settings)

    fun reset() {
        val settings = PropertiesComponent.getInstance()
        models.selectedItem = settings.getValue(COMMIT_MODEL_KEY).orEmpty()
        efforts.selectedItem = settings.getValue(COMMIT_EFFORT_KEY, DEFAULT_COMMIT_EFFORT)
        promptSettings.restore(CommitPromptTemplates.read(settings))
    }

    fun save() {
        val settings = PropertiesComponent.getInstance()
        settings.setValue(COMMIT_MODEL_KEY, model, "")
        settings.setValue(COMMIT_EFFORT_KEY, effort, DEFAULT_COMMIT_EFFORT)
        promptSettings.snapshot().save(settings)
    }
}

class CodexSettingsPage : SearchableConfigurable {
    private var field: JBTextField? = null
    private var inline: JBCheckBox? = null
    private var prediction: ComboBox<PredictionMode>? = null
    private var language: ComboBox<WorkbenchLanguage>? = null
    private var fontSettings: WorkbenchFontPanel? = null
    private var commitSettings: CommitGenerationSettings? = null
    private var refreshLabels: (() -> Unit)? = null
    override fun getId() = SETTINGS_ID
    override fun getDisplayName() = ui(WORKBENCH_NAME)

    override fun createComponent(): JComponent {
        val input = JBTextField().also { field = it }
        val browse = JButton().apply {
            addActionListener {
                FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor().withTitle(ui("选择 Codex 可执行文件")),
                    null, this, null) { file -> input.text = file.path }
            }
        }
        val selector = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(input, BorderLayout.CENTER)
            add(browse, BorderLayout.EAST)
        }
        val intro = JBLabel().apply { labelFor = input }
        val executableHelp = JBLabel()
        val predictionMode = ComboBox(PredictionMode.entries.toTypedArray()).also { prediction = it }
        val predictionLabel = JBLabel().apply { labelFor = predictionMode }
        val predictionHelp = JBLabel()
        val predictionPrivacy = JBLabel()
        val inlineOption = JBCheckBox().also { inline = it }
        val inlineHelp = JBLabel()
        val inlinePause = JBLabel()
        val languages = ComboBox(WorkbenchLanguage.entries.toTypedArray()).also { language = it }
        languages.name = "workbenchLanguage"
        val languageLabel = JBLabel().apply { labelFor = languages }
        val languageHelp = JBLabel()
        val fontOptions = WorkbenchFontPanel().also { fontSettings = it }
        val commitOptions = CommitGenerationSettings().also { commitSettings = it }
        val settings = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(12)
            add(intro)
            add(selector.apply { alignmentX = java.awt.Component.LEFT_ALIGNMENT })
            add(executableHelp)
            add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)))
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                alignmentX = java.awt.Component.LEFT_ALIGNMENT
                add(languageLabel)
                add(languages)
            })
            add(languageHelp)
            add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)))
            add(fontOptions)
            add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)))
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                alignmentX = java.awt.Component.LEFT_ALIGNMENT
                add(predictionLabel)
                add(predictionMode)
            })
            add(predictionHelp)
            add(predictionPrivacy)
            add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)))
            add(inlineOption)
            add(inlineHelp)
            add(inlinePause)
            add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)))
            add(commitOptions)
        }
        refreshLabels = {
            browse.text = ui("浏览…")
            intro.text = ui("Codex 可执行文件")
            executableHelp.text = if (SystemInfo.isWindows)
                ui("留空时自动查找 Codex；手动配置请选择 codex.exe，不要选 codex.cmd。")
            else ui("留空时从 PATH、macOS 常用安装位置或 IDE 的 Codex 代理查找。")
            languageLabel.text = ui("语言")
            fontOptions.refreshLabels()
            languageHelp.text = ui("点击应用后，工作台立即切换语言。")
            predictionLabel.text = ui("下一条消息预测")
            predictionHelp.text = ui("默认只在本地生成建议。按 Tab 填入草稿，按 Esc 忽略。")
            predictionPrivacy.text = ui("使用模型时，每轮最多额外发送一次本轮提问和回复片段，可能产生费用。")
            inlineOption.text = ui("启用编辑器行内代码补全")
            inlineHelp.text = ui("停下输入后，Codex 读取光标附近的代码并显示灰色建议。按 Tab 接受。")
            inlinePause.text = ui("工作台有任务运行时，暂停后台补全。")
            commitOptions.refreshLabels()
            settings.revalidate()
            settings.repaint()
        }
        refreshLabels?.invoke()
        reset()
        return JPanel(BorderLayout()).apply { add(settings, BorderLayout.NORTH) }
    }

    override fun isModified(): Boolean {
        val settings = PropertiesComponent.getInstance()
        return field?.text?.trim().orEmpty() != settings.getValue(EXECUTABLE_KEY).orEmpty() ||
            (inline?.isSelected == true) != (settings.getBoolean(INLINE_KEY, false) &&
                settings.getBoolean(INLINE_DATA_CONSENT, false)) ||
            prediction?.selectedItem != PredictionMode.read(settings) ||
            (language?.selectedItem ?: workbenchLanguage()) != workbenchLanguage() ||
            fontSettings?.let { it.snapshot() != WorkbenchFontSettings.read(settings) } == true ||
            commitSettings?.isModified(settings) == true
    }
    override fun reset() {
        val settings = PropertiesComponent.getInstance()
        field?.text = settings.getValue(EXECUTABLE_KEY).orEmpty()
        inline?.isSelected = settings.getBoolean(INLINE_KEY, false) && settings.getBoolean(INLINE_DATA_CONSENT, false)
        prediction?.selectedItem = PredictionMode.read(settings)
        language?.selectedItem = workbenchLanguage()
        fontSettings?.restore(WorkbenchFontSettings.read(settings))
        commitSettings?.reset()
    }
    override fun apply() {
        val value = field?.text?.trim().orEmpty()
        if (value.isNotBlank() && runCatching {
                val path = Path.of(value)
                codexExecutable(path, SystemInfo.isWindows)
            }.getOrDefault(false).not()) {
            throw ConfigurationException(ui("请选择本机 Codex 可执行文件的绝对路径。"))
        }
        val settings = PropertiesComponent.getInstance()
        val enableInline = inline?.isSelected == true
        if (enableInline && !settings.getBoolean(INLINE_DATA_CONSENT, false)) {
            val answer = Messages.showYesNoDialog(
                ui("开启后，停下输入时会自动把文件名和光标附近的代码交给配置的 Codex 模型服务。允许发送这些内容？"),
                ui("Codex 数据与隐私"), ui("启用并允许"), ui("取消"), Messages.getQuestionIcon())
            if (answer != Messages.YES) throw ConfigurationException(ui("未启用行内代码补全。"))
        }
        settings.setValue(EXECUTABLE_KEY, value, "")
        settings.setValue(INLINE_KEY, enableInline, false)
        settings.setValue(INLINE_DATA_CONSENT, enableInline, false)
        val mode = prediction?.selectedItem as? PredictionMode
        if (mode != null && mode != PredictionMode.read(settings)) {
            settings.setValue(PredictionMode.KEY, mode.name, PredictionMode.LOCAL.name)
            ApplicationManager.getApplication().messageBus
                .syncPublisher(PredictionSettingsListener.TOPIC).predictionSettingsChanged()
        }
        commitSettings?.save()
        val font = fontSettings?.snapshot()
        if (font != null && font != WorkbenchFontSettings.read(settings)) {
            font.save(settings)
            ApplicationManager.getApplication().messageBus
                .syncPublisher(WorkbenchFontListener.TOPIC).fontChanged()
        }
        (language?.selectedItem as? WorkbenchLanguage)?.let(::applyWorkbenchLanguage)
        refreshLabels?.invoke()
    }
    override fun disposeUIResources() {
        field = null
        inline = null
        prediction = null
        language = null
        fontSettings = null
        commitSettings = null
        refreshLabels = null
    }
}

internal data class Attachment(
    val label: String,
    val path: String,
    val file: VirtualFile? = null,
    val selection: String? = null,
    val lines: String? = null,
    val skill: Boolean = false,
    val image: Boolean = false,
    val audio: Boolean = false,
    val clipboardCopy: Boolean = false,
) {
    val key get() = when {
        skill -> "skill:$path"
        lines != null -> "$path@$lines"
        else -> path
    }
}
internal data class GitMark(val label: String, val detail: String, val color: Color?)

internal fun activeFile(project: Project): VirtualFile? {
    val manager = FileEditorManager.getInstance(project)
    val selected = manager.selectedEditor?.file
    if (selected != null && selected.isValid && selected.isInLocalFileSystem) return selected
    return manager.selectedFiles.firstOrNull { it.isValid && it.isInLocalFileSystem }
}

internal fun currentAttachment(project: Project, selection: Boolean = false): Attachment? {
    val file = activeFile(project) ?: return null
    if (!selection) return attachFile(project, file)
    val editor = FileEditorManager.getInstance(project).selectedTextEditor
    val selected = editor?.selectionModel?.selectedText
    if (editor == null || selected.isNullOrEmpty() || FileDocumentManager.getInstance().getFile(editor.document) != file) {
        return attachFile(project, file)
    }
    val begin = editor.document.getLineNumber(editor.selectionModel.selectionStart) + 1
    val end = editor.document.getLineNumber(
        (editor.selectionModel.selectionEnd - 1).coerceAtLeast(editor.selectionModel.selectionStart),
    ) + 1
    return Attachment(pathLabel(project, file.path), file.path, file, selected, "$begin–$end")
}

internal fun attachFile(project: Project, file: VirtualFile): Attachment? {
    if (!file.isValid || !file.isInLocalFileSystem) return null
    val manager = FileDocumentManager.getInstance()
    val document = if (!file.isDirectory && !file.fileType.isBinary) manager.getCachedDocument(file) else null
    val snapshot = document?.takeIf { manager.isDocumentUnsaved(it) }?.text
    return Attachment(pathLabel(project, file.path), file.path, file, snapshot, null,
        image = isImageAttachment(file), audio = isAudioAttachment(file))
}

internal fun isImageAttachment(file: VirtualFile): Boolean =
    !file.isDirectory && file.extension?.lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")

internal fun isAudioAttachment(file: VirtualFile): Boolean =
    !file.isDirectory && file.extension?.lowercase() in setOf("wav", "mp3", "m4a", "webm", "ogg")

internal fun pathLabel(project: Project, path: String): String =
    project.basePath?.let { FileUtil.getRelativePath(FileUtil.toSystemIndependentName(it), FileUtil.toSystemIndependentName(path), '/') }
        ?.takeUnless { it.startsWith("../") } ?: path

internal fun gitMark(project: Project, file: VirtualFile?): GitMark? {
    if (file == null || !file.isValid || ProjectLevelVcsManager.getInstance(project).getVcsFor(file)?.name != "Git") return null
    val status = FileStatusManager.getInstance(project).getStatus(file)
    val change = ChangeListManager.getInstance(project).getChange(file)
    val letter = when {
        change?.isMoved == true || change?.isRenamed == true -> "R"
        status == FileStatus.MODIFIED -> "M"
        status == FileStatus.ADDED -> "A"
        status == FileStatus.DELETED || status == FileStatus.DELETED_FROM_FS -> "D"
        status == FileStatus.UNKNOWN -> "?"
        status in setOf(FileStatus.MERGED_WITH_CONFLICTS, FileStatus.MERGED_WITH_BOTH_CONFLICTS,
            FileStatus.MERGED_WITH_PROPERTY_CONFLICTS) -> "U"
        else -> return null
    }
    return GitMark(letter, status.text, status.color)
}

internal fun findFiles(
    project: Project,
    input: String,
    recent: List<VirtualFile> = FileEditorManager.getInstance(project).openFiles.toList(),
): List<VirtualFile> {
    val query = input.trim().replace('\\', '/')
    if (query.equals("git", true) || query.startsWith("git/", true)) {
        val changes = ChangeListManager.getInstance(project)
        val needle = query.substringAfter('/', "")
        return (changes.affectedFiles + changes.unversionedFilesPaths.mapNotNull { it.virtualFile }).distinct()
            .filter { it.isValid && pathLabel(project, it.path).contains(needle, true) && gitMark(project, it) != null }
            .sortedBy { pathLabel(project, it.path) }.take(24)
    }
    val hits = LinkedHashSet<VirtualFile>()
    hits.addAll(recent.filter { it.isValid && it.isInLocalFileSystem && pathLabel(project, it.path).contains(query, true) })
    if (query.isNotEmpty() && !DumbService.isDumb(project)) {
        val scope = GlobalSearchScope.projectScope(project)
        val name = query.substringAfterLast('/')
        FilenameIndex.processAllFileNames({ indexed ->
            if (indexed.contains(name, true)) {
                FilenameIndex.getVirtualFilesByName(indexed, scope).forEach {
                    if (it.isValid && it.isInLocalFileSystem && pathLabel(project, it.path).contains(query, true)) hits.add(it)
                }
            }
            hits.size < 44
        }, scope, null)
    }
    return hits.take(24)
}

internal fun composeInput(prompt: String, attachments: List<Attachment>, workspace: Path? = null): JsonArray {
    fun pathForModel(attachment: Attachment): String {
        if (workspace == null || attachment.skill || attachment.image || attachment.audio) return attachment.path
        val local = runCatching { Path.of(attachment.path).normalize() }.getOrNull() ?: return attachment.path
        val root = workspace.toAbsolutePath().normalize()
        return if (local.startsWith(root)) "./" + root.relativize(local).toString().replace('\\', '/') else attachment.path
    }
    val text = buildString {
        append(prompt.ifBlank { ui("请根据我添加的上下文继续。") })
        if (attachments.isNotEmpty()) append(ATTACHMENT_HEADER)
        for (attachment in attachments) {
            append("\n- ").append(pathForModel(attachment))
            attachment.lines?.let { append("（行 ").append(it).append("）") }
        }
        var remaining = 120_000
        for (attachment in attachments) {
            if (attachment.selection != null && remaining > 0) {
                val count = minOf(attachment.selection.length, remaining, 48_000)
                append(ATTACHMENT_EXCERPT).append(' ').append(pathForModel(attachment))
                attachment.lines?.let { append("（行 ").append(it).append("）") }
                append("\n<editor-text>\n").append(attachment.selection.take(count)).append("\n</editor-text>")
                if (count < attachment.selection.length) append(ui("\n编辑器文本已截取，请按文件路径查阅其余内容。"))
                remaining -= count
            }
        }
    }
    return JsonArray().apply {
        add(json("type" to "text", "text" to text, "text_elements" to emptyList<String>()))
        for (attachment in attachments) {
            if (attachment.image) add(json("type" to "localImage", "path" to attachment.path))
            if (attachment.audio) add(json("type" to "localAudio", "path" to attachment.path))
            if (attachment.skill) add(json("type" to "skill", "name" to attachment.label, "path" to attachment.path))
        }
    }
}

private const val ATTACHMENT_HEADER = "\n\n[IDE 附件清单]"
private const val LEGACY_ATTACHMENT_HEADER = "\n\n[IDE 附件]"
private const val ATTACHMENT_EXCERPT = "\n\n[IDE 编辑器摘录]"
private val attachmentLine = Regex("""^- (.+?)(?:（行 (\d+(?:[–-]\d+)?)）)?$""")

internal data class SentUserInput(val text: String, val attachments: List<Attachment>)

internal fun readSentUserInput(input: JsonArray): SentUserInput {
    val entries = input.objects()
    val text = entries.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text") }
    val typed = entries.mapNotNull { item ->
        val path = item.str("path")
        when (item.str("type")) {
            "localImage" -> Attachment(path.substringAfterLast('/').substringAfterLast('\\').ifBlank { ui("图片附件") }, path, image = true)
            "image" -> Attachment(ui("图片附件"), "", image = true)
            "localAudio" -> Attachment(path.substringAfterLast('/').substringAfterLast('\\').ifBlank { ui("音频附件") }, path, audio = true)
            "audio" -> Attachment(ui("音频附件"), "", audio = true)
            "skill" -> Attachment(item.str("name").ifBlank { ui("技能") }, path, skill = true)
            else -> null
        }
    }
    val marker = if (text.contains(ATTACHMENT_HEADER + "\n- ")) ATTACHMENT_HEADER else LEGACY_ATTACHMENT_HEADER
    val header = text.indexOf(marker + "\n- ")
    if (header < 0) return SentUserInput(text, typed)

    val listed = buildList {
        var inExcerpt = false
        // 旧版将摘录放在对应文件下面，新版先集中发送文件清单。
        val block = text.substring(header + marker.length).substringBefore(ATTACHMENT_EXCERPT)
        for (line in block.lineSequence()) {
            if (line == "<editor-text>") inExcerpt = true
            if (!inExcerpt) {
                val match = attachmentLine.matchEntire(line)
                val path = match?.groupValues?.get(1).orEmpty()
                if (path.startsWith("./") || path.startsWith('/') || path.startsWith("\\\\") ||
                    (path.length > 2 && path[1] == ':' && path[2] in "/\\")) {
                    add(typed.firstOrNull { it.path == path } ?: Attachment(
                        path.substringAfterLast('/').substringAfterLast('\\'), path,
                        lines = match?.groupValues?.get(2)?.ifBlank { null },
                    ))
                }
            }
            if (line == "</editor-text>") inExcerpt = false
        }
    }
    if (listed.isEmpty()) return SentUserInput(text, typed)
    return SentUserInput(text.substring(0, header), (listed.distinctBy { it.key } +
        typed.filter { typedItem -> typedItem.path.isBlank() || listed.none { it.path == typedItem.path } }))
}
