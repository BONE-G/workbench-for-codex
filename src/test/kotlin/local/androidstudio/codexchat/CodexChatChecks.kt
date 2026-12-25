package local.androidstudio.codexchat

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.editor.EditorModificationUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.BorderLayout
import java.awt.KeyboardFocusManager
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.event.ActionEvent
import java.awt.event.FocusEvent
import java.awt.event.InputMethodEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import java.io.StringWriter
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.text.AttributedString
import java.util.Locale
import java.util.concurrent.Executor
import javax.imageio.ImageIO
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.TransferHandler
import javax.swing.event.HyperlinkEvent
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument
import javax.swing.text.html.HTMLEditorKit
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // 242 的平台线程池在无界面测试结束后仍有非守护线程。只在独立测试进程里显式退出。
    try {
        runChecks(args)
    } catch (error: Throwable) {
        error.printStackTrace()
        exitProcess(1)
    }
    exitProcess(0)
}

private fun runChecks(args: Array<String>) = runBlocking {
    val staging = Path.of(args[0])
    val source = Path.of(args[1])
    val descriptor = Files.readString(source.resolve("src/main/resources/META-INF/plugin.xml"))
    check(!descriptor.contains("require-restart=\"true\""))
    check(descriptor.contains(WorkbenchPluginLifecycle::class.java.name))
    check(descriptor.contains("topic=\"com.intellij.ide.plugins.DynamicPluginListener\""))
    val sandbox = staging.resolve("test-project")
    Files.createDirectory(sandbox)
    checkCodexDiscovery(staging)
    checkTurnSettings(sandbox)
    checkTurnPreferences(sandbox)
    checkWindowRestore()
    checkLocalization()
    checkReviewTurnIdentity()
    checkApprovalReview()
    checkAttachments()
    checkTaskHistoryPanel()
    checkComposerNotice()
    checkQuestionCard(staging)
    checkHistoryMarkdown(sandbox)
    checkCodeLinks(sandbox)
    checkRepeatedLinks(sandbox)
    checkOutputLinks(sandbox)
    checkNextMessage()
    checkWorkbenchLayout(this)
    checkMediaTransfer(staging)
    checkImageThumbnails(staging)
    checkPrivacy(staging, sandbox)
    checkCommandTitles()
    checkProtocol(source, sandbox)
    checkRevert(sandbox.resolve("git"))
    checkFileRestore(sandbox.resolve("file-restore"))
    args.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { checkRealCodex(Path.of(it), sandbox) }
    checkStripeIcon()
    Unit
}

private fun checkStripeIcon() {
    IconLoader.activate()
    val window = CodexToolWindow()
    for (size in listOf(16, 20)) {
        val icon = checkNotNull(window.stripeIcon(size))
        val width = JBUI.scale(size)
        check(icon.iconWidth == width && icon.iconHeight == width)
        // 只测外框会漏掉 SizedIcon 放大而位图仍然偏小的情况。
        val image = BufferedImage(width, width, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            icon.paintIcon(null, graphics, 0, 0)
        } finally {
            graphics.dispose()
        }
        val ink = (0 until width).filter { image.getRGB(it, width / 2) ushr 24 > 64 }
        check(ink.isNotEmpty() && ink.last() - ink.first() + 1 >= width * 0.85)
    }
    println("Workbench sidebar icon bounds and painted width passed")
}

private fun checkCodexDiscovery(staging: Path) {
    val guiPath = Files.createDirectory(staging.resolve("gui-path"))
    val windows = Files.writeString(guiPath.resolve("codex.exe"), "fixture")
    check(locateCodex("", guiPath.toString(), null, windows = true, mac = false).path == windows)
    val appData = Files.createDirectory(staging.resolve("App Data"))
    val npm = Files.createDirectory(appData.resolve("npm"))
    Files.writeString(npm.resolve("codex.cmd"), "never execute this shim")
    val module = Files.createDirectories(npm.resolve("node_modules/@openai/codex-win32-x64/vendor/x86_64-pc-windows-msvc/bin"))
    val npmExe = Files.writeString(module.resolve("codex.exe"), "npm native fixture")
    val localData = Files.createDirectory(staging.resolve("Local App Data"))
    val links = Files.createDirectories(localData.resolve("Microsoft/WinGet/Links"))
    val winGet = Files.writeString(links.resolve("codex.exe"), "WinGet fixture")
    fun detectWindows(path: String, arm: Boolean = false) = locateCodex("", path, null, windows = true, mac = false,
        windowsFallbacks = windowsCodexPaths(path, arm, appData.toString(), localData.toString(), null))
    check(detectWindows("").path == npmExe)
    check(detectWindows("relative;\"${guiPath}\"").path == windows)
    check(detectWindows("", arm = true).path == winGet)
    check(locateCodex(npm.resolve("codex.cmd").toString(), "", null, windows = true, mac = false).problem == INVALID_CODEX_PATH)
    val armModule = Files.createDirectories(npm.resolve("node_modules/@openai/codex/node_modules/@openai/codex-win32-arm64/vendor/aarch64-pc-windows-msvc/bin"))
    val armExe = Files.writeString(armModule.resolve("codex.exe"), "arm64 nested npm native fixture")
    check(detectWindows("", arm = true).path == armExe)
    println("Windows Codex discovery: GUI PATH, npm native x64/ARM64, WinGet and invalid shim tests passed")
    checkCodexUpgrade(staging, npmExe)
    if (com.intellij.openapi.util.SystemInfo.isWindows) return
    val brew = Files.createDirectory(staging.resolve("brew"))
    val binary = Files.writeString(brew.resolve("codex"), "fixture")
    check(binary.toFile().setExecutable(true))
    val first = Files.writeString(guiPath.resolve("codex"), "fixture")
    check(first.toFile().setExecutable(true))
    fun detect(explicit: String = "", path: String = "") =
        locateCodex(explicit, path, null, windows = false, mac = true, macDirs = listOf(brew))
    check(detect().path == binary)
    check(detect(path = guiPath.toString()).path == first)
    check(detect(path = "." + java.io.File.pathSeparator + "relative").path == binary)
    check(detect(explicit = first.toString()).path == first)
    check(detect(explicit = brew.toString()).problem == INVALID_CODEX_PATH)
    check(detect(explicit = "nonexistent/codex").problem == INVALID_CODEX_PATH)
    check(locateCodex("", "", null, windows = false, mac = false).problem == MISSING_CODEX)
    check(first.toFile().setExecutable(false))
    check(detect(path = guiPath.toString()).path == binary)
    check(detect(explicit = first.toString()).problem == INVALID_CODEX_PATH)
    println("Codex discovery: macOS GUI PATH, precedence, missing/invalid settings and Windows executable passed")
}

private fun checkCodexUpgrade(staging: Path, npm: Path) {
    val root = staging.resolve("ide")
    val current = root.resolve("AndroidStudio2026.3.1")
    fun fixture(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "fixture")
        if (!com.intellij.openapi.util.SystemInfo.isWindows) check(path.toFile().setExecutable(true))
        return path
    }
    fun agent(ide: Path, version: String, nested: Boolean = false): Path {
        val modules = ide.resolve("acp-agents/codex-acp/$version/node_modules/@openai")
        val folder = if (nested) modules.resolve("codex/node_modules/@openai") else modules
        return fixture(folder.resolve("codex-win32-x64/vendor/x86_64-pc-windows-msvc/bin/codex.exe"))
    }
    var desktop: Path? = null
    var queries = 0
    fun detect(explicit: String = "", installed: List<Path> = emptyList()) =
        locateCodex(explicit, "relative;.", null, windows = true, mac = false, windowsFallbacks = installed,
            systemDir = current) { queries++; desktop }

    for (name in listOf("WebStorm2026.2", "AndroidStudio2026.4", "AndroidStudio2026.2.3.backup")) {
        agent(root.resolve(name), "3.0.0")
    }
    check(detect().problem == MISSING_CODEX)
    val previous = root.resolve("AndroidStudio2026.2.3")
    val oldest = agent(root.resolve("AndroidStudio2026.2.1"), "3.0.0")
    val older = agent(previous, "2.9.0")
    val latest = agent(previous, "2.16.0", nested = true)
    check(detect().path == latest)
    Files.delete(latest)
    check(detect().path == older)
    Files.delete(older)
    check(detect().path == oldest)

    val packages = staging.resolve("WindowsApps")
    val location = packages.resolve("OpenAI.Codex_26.1.0.0_x64__2p2nqsd0c76g0")
    val binary = fixture(location.resolve("app/resources/codex.exe"))
    desktop = windowsPackageCodex(location.toString())
    check(detect().path == binary)
    Files.delete(binary)
    check(detect().path == oldest)
    val upgrade = packages.resolve("OpenAI.Codex_26.2.0.0_arm64__2p2nqsd0c76g0")
    val updated = fixture(upgrade.resolve("app/resources/codex-cli/bin/codex.exe"))
    desktop = windowsPackageCodex(upgrade.toString())
    check(detect().path == updated)
    val other = packages.resolve("OpenAI.Codex_26.1.0.0_x64__other")
    fixture(other.resolve("app/resources/codex.exe"))
    check(windowsPackageCodex(other.toString()) == null)

    queries = 0
    val active = agent(current, "2.15.0")
    check(detect().path == active)
    check(detect(installed = listOf(npm)).path == npm)
    check(detect(oldest.toString(), listOf(npm)).path == oldest)
    check(detect(binary.toString(), listOf(npm)).problem == INVALID_CODEX_PATH)
    check(queries == 0)

    val mac = root.resolve("WebStorm2026.3")
    val applications = staging.resolve("Applications")
    fun detectMac(arm: Boolean) = locateCodex("", "", null, windows = false, mac = true,
        macDirs = emptyList(), systemDir = mac, arm = arm) { macDesktopCodex(listOf(applications)) }
    val app = fixture(applications.resolve("Codex.app/Contents/Resources/codex"))
    check(detectMac(false).path == app)
    Files.delete(app)
    val bundled = fixture(applications.resolve("ChatGPT.app/Contents/Resources/codex-cli/bin/codex"))
    check(detectMac(true).path == bundled)
    Files.delete(bundled)
    val modules = root.resolve("WebStorm2026.2/acp-agents/codex-acp/2.15.0/node_modules/@openai")
    val silicon = fixture(modules.resolve("codex-darwin-arm64/vendor/aarch64-apple-darwin/bin/codex"))
    val intel = fixture(modules.resolve("codex-darwin-x64/vendor/x86_64-apple-darwin/bin/codex"))
    check(detectMac(true).path == silicon && detectMac(false).path == intel)
    println("Codex upgrade: IDE cache migration, Windows and macOS desktop layouts and precedence passed")
}

private fun checkWindowRestore() {
    val writes = mutableListOf<Boolean>()
    val actions = mutableListOf<Boolean>()
    fun reopenProject() = WorkbenchWindowState(writes.lastOrNull()) { writes.add(it) }
    val upgrade = reopenProject()
    upgrade.changed(false)
    upgrade.restore(true, false) { actions.add(it) }
    upgrade.changed(true)
    upgrade.closing = true
    upgrade.changed(false)
    check(actions == listOf(true) && writes == listOf(true))

    val restart = reopenProject()
    restart.changed(false)
    restart.restore(false, false) { actions.add(it) }
    restart.restore(false, false) { error("Duplicate restore") }
    check(actions == listOf(true, true) && writes == listOf(true))
    restart.changed(false)
    restart.changed(false)
    check(writes == listOf(true, false))
    reopenProject().restore(false, false) { error("Reopened a manually hidden window") }
    reopenProject().restore(true, true) { actions.add(it) }
    check(actions.last() == false)

    val otherProject = WorkbenchWindowState(null) { check(!it) }
    otherProject.restore(false, false) { error("Opened in a new project") }
    WorkbenchWindowState(true) { error("Unexpected write") }.restore(true, true) { error("Already visible") }
    val closing = WorkbenchWindowState(true) { error("Write during shutdown") }
    closing.closing = true
    closing.restore(false, false) { error("Opened during shutdown") }
    println("Workbench window upgrade, restart, manual hide, project isolation and shutdown passed")
}

private fun checkTurnPreferences(project: Path) {
    val saved = mutableMapOf<String, String>()
    check(loadTurnOptions(null, saved::get) == TurnOptions(ChatMode.AGENT, AccessMode.WORKSPACE))
    saved["local.codexChat.mode"] = "CHAT"
    saved["local.codexChat.model"] = "chosen-model"
    saved["local.codexChat.effort"] = "high"
    saved["local.codexChat.tier"] = "priority"
    saved["local.codexChat.access"] = "FULL_ACCESS"
    check(loadTurnOptions(null, saved::get).access == AccessMode.WORKSPACE)
    for (access in AccessMode.entries) {
        val restored = loadTurnOptions(access.name, saved::get)
        check(restored.access == access && restored.effectiveAccess == AccessMode.READ_ONLY)
        check(restored.copy(mode = ChatMode.PLAN).effectiveAccess == AccessMode.READ_ONLY)
    }
    saved["local.codexChat.mode"] = "AGENT"
    val options = loadTurnOptions("AUTO_REVIEW", saved::get)
    val params = options.turnParams("t", project.toString(), composeInput("test", emptyList()), "history-model", "low")
    check(params.str("approvalsReviewer") == "auto_review" && params.str("approvalPolicy") == "on-request")
    check(params.str("model") == "chosen-model" && params.str("effort") == "high")
    check(params.str("serviceTierForTurn") == "priority")
    val limited = json("supportedReasoningEfforts" to emptyList<String>())
    check(options.forModel(limited) == options.copy(effort = "", serviceTier = "default"))
    val capable = json("supportedReasoningEfforts" to listOf(json("reasoningEffort" to "high")),
        "serviceTiers" to listOf(json("id" to "fast", "name" to "Fast")))
    check(loadTurnOptions("AUTO_REVIEW", saved::get).forModel(capable) == options.copy(serviceTier = "fast"))
    check(options.copy(serviceTier = "unknown").forModel(capable).serviceTier == "default")
    saved["local.codexChat.tier"] = "default"
    saved["local.codexChat.mode"] = "obsolete"
    val fallback = loadTurnOptions("obsolete", saved::get)
    check(fallback.forModel(capable).serviceTier == "default" && fallback.mode == ChatMode.AGENT && fallback.access == AccessMode.WORKSPACE)
    println("Project preferences, local access choice, read-only tasks and overriding historical defaults passed")
}

private fun checkTaskHistoryPanel() = SwingUtilities.invokeAndWait {
    val opened = mutableListOf<Pair<String, String>>()
    var returned = false
    val history = TaskHistoryPanel("Sample", { returned = true }, {}) { id, title -> opened.add(id to title) }
    val other = TaskHistoryPanel("Other", {}, {}) { _, _ -> error("Opened a task in another project") }
    val first = json("id" to "first", "name" to "修复界面", "updatedAt" to 1_700_000_000)
    val second = json("id" to "second", "preview" to "检查 @[View.kt](file:///D:/Project/View.kt)\n其他文字")
    history.startLoading(true)
    history.display(listOf(first, second, json("name" to "missing id")), refreshing = true)
    val list = history.components.filterIsInstance<JScrollPane>().single().viewport.view as JList<*>
    check(list.model.size == 2 && list.selectedIndex == 0)
    check(history.search.parent != null && SwingUtilities.isDescendingFrom(list, history))
    check(SwingUtilities.getWindowAncestor(list) == null)

    val down = history.search.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
    history.search.actionMap.get(down).actionPerformed(ActionEvent(history.search, ActionEvent.ACTION_PERFORMED, "down"))
    history.startLoading(false)
    check(list.selectedValue.toString() == "检查 View.kt")
    history.display(listOf(second, first))
    history.search.postActionEvent()
    check(opened.single() == ("second" to "检查 View.kt"))
    history.search.text = "VIEw.KT"
    check(list.model.size == 1)
    history.search.text = "不存在"
    history.search.postActionEvent()
    check(list.model.size == 0 && opened.size == 1)
    history.search.text = "修复"
    history.startLoading(false)
    history.showError("offline")
    history.refreshLanguage()
    check(history.search.text == "修复" && list.model.size == 1)
    history.search.postActionEvent()
    check(opened.last() == ("first" to "修复界面"))
    other.startLoading(true)
    other.display(emptyList())
    check(list.model.size == 1 && other.search.text.isEmpty())

    history.startLoading(true)
    check(history.search.text.isEmpty() && list.model.size == 2)
    val escape = history.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0))
    history.actionMap.get(escape).actionPerformed(ActionEvent(history, ActionEvent.ACTION_PERFORMED, "back"))
    check(returned && opened.size == 2)
    println("Embedded task history, keyboard navigation, search, project isolation, cache, refresh and back passed")
}

private fun checkComposerNotice() = SwingUtilities.invokeAndWait {
    var retries = 0
    var forks = 0
    var setups = 0
    val notice = ComposerNotice({ retries++ }, { forks++ }, { setups++ })
    val issue = HistoryIssue("shared", WorkbenchText("Another writer"), readOnly = true)
    notice.update(issue, null, false)
    val message = notice.components.filterIsInstance<JTextArea>().single()
    val actions = notice.components.filterIsInstance<JPanel>().single()
    val buttons = actions.components.filterIsInstance<JButton>().filter { it.isVisible }
    check(notice.isVisible && message.text == "Another writer" && !message.isEditable)
    check(buttons.size == 2 && buttons.all { it.isVisible } && retries == 0 && forks == 0)
    actions.setSize(buttons.maxOf { it.preferredSize.width } + 16, 1)
    actions.setSize(actions.width, actions.preferredSize.height)
    actions.doLayout()
    check(buttons.last().y > buttons.first().y && buttons.all { it.y + it.height <= actions.height })
    buttons.forEach { it.doClick(0) }
    check(retries == 1 && forks == 1)
    notice.update(issue.copy(readOnly = false), null, false)
    check(buttons.first().isVisible && !buttons.last().isVisible)
    notice.update(issue.copy(readOnly = false, needsCliSetup = true), null, false)
    val setup = actions.components.filterIsInstance<JButton>().single { it.isVisible && it !== buttons.first() }
    check(setup.text == ui("配置 Codex CLI"))
    setup.doClick(0)
    check(setups == 1 && retries == 1 && forks == 1)
    notice.update(issue.copy(readOnly = false), null, false)
    check(!setup.isVisible)
    notice.update(null, WorkbenchText("Send failed"), false)
    check(message.text == "Send failed" && !actions.isVisible)
    notice.update(null, null, false)
    check(!notice.isVisible)
    println("Composer errors, retry, CLI setup and explicit fork controls passed")
}

private fun checkQuestionCard(staging: Path) = SwingUtilities.invokeAndWait {
    val title = "请选择要继续查看的示例文件。"
    val long = "查看第二个选项中的完整文件名，切换到另一个测试目录再打开说明文档"
    val item = json("type" to "agentMessage", "delivery" to "async", "id" to "call_choices",
        "text" to "$title\n- A\n- $long", "questions" to listOf(
            json("title" to title, "options" to listOf("A", long)),
            json("title" to "补充说明", "options" to null)))
    val request = checkNotNull(readQuestions(item, "turn-one"))
    check(readQuestions(item, "") == null)
    check(readQuestions(item.deepCopy().apply { remove("delivery") }, "turn-one") == null)
    check(readQuestions(item.deepCopy().apply { remove("questions") }, "turn-one") == null)
    check(readQuestions(item.deepCopy().apply { addProperty("type", "userMessage") }, "turn-one") == null)
    check(runCatching { request.reply(listOf("A", "")) }.isFailure)
    check(readQuestionReply(item.str("text")) == null)
    check(readQuestionReply("<send_user_message_question_reply>bad</send_user_message_question_reply>") == null)

    val replies = mutableListOf<Pair<Boolean, String>>()
    fun pressEnter(field: JTextField) {
        val keyboard = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        keyboard.redispatchEvent(field, FocusEvent(field, FocusEvent.FOCUS_GAINED))
        val key = KeyEvent(field, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n')
        check(SwingUtilities.processKeyBindings(key)) { "Enter was not handled by the answer field" }
        keyboard.redispatchEvent(field, FocusEvent(field, FocusEvent.FOCUS_LOST))
    }

    val single = request.copy(questions = listOf(request.questions.last()))
    val singleCard = QuestionCard(single, true) { question, answers, active ->
        replies.add(active to question.reply(answers))
    }
    val input = singleCard.components.filterIsInstance<ChatSurface>().single().components
        .filterIsInstance<JPanel>().flatMap { it.components.toList() }.filterIsInstance<JTextField>().single()
    input.text = "  "
    pressEnter(input)
    check(replies.isEmpty())
    input.text = "已"
    input.dispatchEvent(InputMethodEvent(input, InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
        AttributedString("hao").iterator, 0, null, null))
    check(input.text == "已hao")
    pressEnter(input)
    check(replies.isEmpty())
    input.dispatchEvent(InputMethodEvent(input, InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
        AttributedString("好").iterator, 1, null, null))
    check(input.text == "已好" && replies.isEmpty())
    pressEnter(input)
    check(replies.single() == (true to single.reply(listOf("已好"))))
    replies.clear()

    val card = QuestionCard(request, true) { question, answers, active ->
        replies.add(active to question.reply(answers))
    }
    val surface = card.components.filterIsInstance<ChatSurface>().single()
    val rows = surface.components.filterIsInstance<javax.swing.JRadioButton>()
    val fields = surface.components.filterIsInstance<JPanel>().flatMap { it.components.toList() }
        .filterIsInstance<JTextField>()
    val send = surface.components.filterIsInstance<JPanel>().flatMap { it.components.toList() }
        .filterIsInstance<JButton>().single()
    check(rows.size == 2 && rows.none { it.isSelected } && !send.isEnabled)
    fun layout(width: Int) {
        card.fitMessageWidth(width)
        card.setSize(width, card.preferredSize.height)
        card.doLayout()
        surface.doLayout()
        for (component in surface.components) component.doLayout()
    }
    refreshWorkbenchFonts(card, workbenchFont().deriveFont(19f))
    layout(285)
    val row = rows.last()
    val wrappedHeight = row.height
    val text = row.components.filterIsInstance<JTextArea>().single()
    check(text.height >= text.preferredSize.height && text.height > text.getFontMetrics(text.font).height)
    check(row.width > 210 && send.width > 0)
    val x = text.x + text.width / 2
    val y = row.height / 2
    check(SwingUtilities.getDeepestComponentAt(row, x, y) === row)
    for (event in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
        row.dispatchEvent(MouseEvent(row, event, System.currentTimeMillis(), 0, x, y, 1, false, MouseEvent.BUTTON1))
    }
    check(row.isSelected && !send.isEnabled && replies.isEmpty())
    rows.first().doClick(0)
    check(rows.first().isSelected && !row.isSelected)
    fields.first().text = "自定义"
    pressEnter(fields.first())
    check(replies.isEmpty())
    check(rows.none { it.isSelected })
    row.doClick(0)
    check(row.isSelected && fields.first().text.isBlank())
    val note = "用引号 \" 和 <标签> 测试。"
    fields.last().text = note
    check(send.isEnabled && replies.isEmpty())
    layout(620)
    check(row.height < wrappedHeight)
    card.update(request, true, true, true)
    check(row.isSelected && fields.last().text == note)
    send.doClick(0)
    check(replies.single().first)
    val payload = replies.single().second
    val reply = checkNotNull(readQuestionReply(payload))
    check(reply.itemId == request.itemId && reply.text == "$long\n$note")
    check(readQuestionReply(readSentUserInput(composeInput(payload, emptyList())).text) == reply)
    check(readQuestionReply(payload.replaceFirst("call_choices", "different_item")) == null)
    check(!payload.contains("<标签>") && readQuestionReply("prefix$payload") == null)
    Files.writeString(staging.resolve("question-reply.txt"), payload)
    card.update(request.copy(sending = true), true, true, false)
    send.doClick(0)
    fields.last().postActionEvent()
    check(!send.isEnabled && replies.size == 1 && !row.isEnabled)
    card.update(request, false, true, false)
    check(send.text == ui("回复并继续") && send.isEnabled && row.isSelected)
    pressEnter(fields.last())
    check(replies.last() == (false to payload))
    card.update(request, false, false, false)
    check(!send.isEnabled && fields.none { it.isEnabled })
    card.update(request, false, true, false)
    check(send.isEnabled && row.isSelected && fields.last().text == note)
    println("Async questions: option click, custom answers, Enter, IME, incomplete and pending answers, history passed")
}

private suspend fun checkHistoryMarkdown(workspace: Path) {
    val report = Files.writeString(workspace.resolve("横屏 report.txt"), "ok")
    val path = report.toString().replace('\\', '/')
    val source = """
        已完成 **横竖屏切换** 检查。

        - **热启动** 通过
        - **冷启动** 通过

        1. [测试记录](<$path>)
        2. [结果](<D:/Example/detail.png>)

        ![远程图片](https://example.invalid/image.png)

        ```kotlin
        val ok = true
        ```

        ```kotlin
        println(ok)
        ```
    """.trimIndent()
    val renderer = WorkbenchMarkdown()
    try {
        val doc = checkNotNull(withTimeout(10000) { renderer.render(source) })
        val text = doc.getText(0, doc.length)
        check("横竖屏切换" in text && "**" !in text && "[测试记录]" !in text && "detail.png" !in text) { text }
        val out = StringWriter()
        HTMLEditorKit().write(out, doc, 0, doc.length)
        val html = out.toString()
        check(("<strong>" in html || "<b>" in html) && "<ul>" in html && "<ol>" in html && "<img" !in html) { html }
        val links = doc.getIterator(HTML.Tag.A)
        check(links.isValid) { html }
        val href = links.attributes.getAttribute(HTML.Attribute.HREF).toString()
        check(projectFileLink(workspace.toString(), href) == ProjectFileLink(report.toRealPath(), null, 1)) { href }
        links.next()
        check(links.isValid && links.attributes.getAttribute(HTML.Attribute.HREF).toString().endsWith("/D:/Example/detail.png")) { html }
        check("val ok = true" in text && "println(ok)" in text && "<pre" in html) { html }
        val outside = Files.writeString(workspace.parent.resolve("outside.txt"), "outside")
        check(projectFileLink(workspace.toString(), outside.toUri().toString()) == null)
        check(projectFileLink(workspace.toString(), outside.toUri().toString() + ":10") == null)
        check(projectFileLink(workspace.toString(), "file://server/share/test.txt") == null)
        check(projectFileLink(workspace.toString(), "file:////server/share/test.txt") == null)
        check(projectFileLink(workspace.toString(), "https://example.invalid") == null)
    } finally {
        renderer.dispose()
    }
    println("History Markdown, Chinese lists, code blocks and project-only links passed")
}

private suspend fun checkRepeatedLinks(workspace: Path) {
    val root = workspace.toString()
    val image = Files.writeString(Files.createDirectories(workspace.resolve("charts")).resolve("compare.svg"), "svg")
    val renderer = WorkbenchMarkdown()
    try {
        val reply = """
            ![对比结果](charts/compare.svg)

            [查看高清对比图](charts/compare.svg)

            | 项目 | 结果 |
            | --- | --- |
            | 测试 | 通过 |
        """.trimIndent()
        val doc = checkNotNull(renderer.render(reply, root))
        val text = doc.getText(0, doc.length)
        val links = clickMessageLinks(doc)
        check(links.size == 1 && projectFileLink(root, links.single())?.path == image.toRealPath()) { links }
        check("对比结果" in text && "查看高清对比图" !in text && "通过" in text) { text }

        val caption = """预览 "A" & B（原图）"""
        val quoted = checkNotNull(renderer.render("![$caption](charts/compare.svg) [原图](charts/compare.svg)", root))
        check(quoted.getText(0, quoted.length).trim() == caption)
        check(projectFileLink(root, clickMessageLinks(quoted).single())?.path == image.toRealPath())

        val variants = listOf(
            "[查看](charts/compare.svg) **![对比结果](./charts/compare.svg)**",
            "![对比结果](charts/compare.svg)\n[原图](charts/./compare.svg)",
            "![](charts/compare.svg)  \n[对比结果](<${image.toUri()}>)",
            "[对比结果](charts/compare.svg)\n\n**[下载](charts/compare.svg)**\n\n[原图](charts/compare.svg)",
            "[![对比结果](charts/compare.svg)](charts/compare.svg) [查看](charts/compare.svg)",
        )
        for (source in variants) {
            val rendered = checkNotNull(renderer.render(source, root))
            val label = rendered.getText(0, rendered.length).trim()
            check(label == "对比结果") { "$source -> $label" }
            check(clickMessageLinks(rendered).map { projectFileLink(root, it)?.path } == listOf(image.toRealPath()))
        }

        val distinct = """
            ![缩略图](charts/compare.svg) [高清图](original/compare.svg)

            [甲](src/Code.kt:7:1) [乙](src/Code.kt:7:2) [丙](src/Code.kt#L9)

            [说明](report.txt) 和 [结论](report.txt)

            | 前 | 后 |
            | --- | --- |
            | [左](report.txt) | [右](report.txt) |

            - [第一项](report.txt)
            - [第二项](report.txt)
        """.trimIndent()
        val separate = clickMessageLinks(checkNotNull(renderer.render(distinct, root)))
        check(separate.size == 11) { separate }
    } finally {
        renderer.dispose()
    }
    println("Repeated local image and file links, captions and distinct navigation targets passed")
}

private suspend fun checkOutputLinks(workspace: Path) {
    val root = workspace.toString()
    val directory = Files.createDirectories(workspace.resolve("outputs/图片 1")).toRealPath()
    val image = Files.writeString(directory.resolve("图.png"), "image")
    val archive = Files.writeString(directory.resolve("result.ZIP"), "archive")
    val source = """
        ![总览](<outputs/图片 1/图.png>)

        | 项目 | 图片 |
        |---|---|
        | 甲 | [查看](./outputs/图片%201/图.png) |

        **[下载 ZIP](<outputs/图片 1/result.ZIP>)**

        [目录](<outputs/图片 1/>) [图片](<${image.toUri()}>) 和 [图](<outputs\图片 1\图.png>)

        [上级](../outside.txt) [编码上级](%2e%2e/outside.txt) [不存在](missing.png)

        [网络共享](//server/share) [非法地址](javascript:alert) ![远程图片](https://example.invalid/remote.png)
    """.trimIndent()
    val renderer = WorkbenchMarkdown()
    try {
        val hrefs = clickMessageLinks(checkNotNull(renderer.render(source, root)))
        check(hrefs.map { projectFileLink(root, it)?.path } == listOf(
            image, image, archive, directory, image, image, null, null, null,
        )) { hrefs }
        check(projectFileLink(root, directory.toUri().toString() + "#L1") == null)
        for (base in listOf("D:/Projects/示例 Project", "/Users/test/示例 Project")) {
            val absolute = if (base.startsWith('/')) base else "/$base"
            val duplicate = "![对比图](<outputs/图片 1/图.png>)\n\n[原图](<$base/outputs/图片%201/图.png>)"
            val images = clickMessageLinks(checkNotNull(renderer.render(duplicate, base)))
            check(images.size == 1 && java.net.URI(images.single()).path == "$absolute/outputs/图片 1/图.png") { images }
            val links = """
                [文件](<$base/src/Foo.kt:7:4>) [ZIP](outputs/test.zip)

                [源码](Foo.kt:12) [行号](src/Foo.kt#L3C5)
            """.trimIndent()
            val document = checkNotNull(renderer.render(links, base))
            val urls = clickMessageLinks(document).map { java.net.URI(it) }
            check(urls.all { it.scheme == "file" && it.rawAuthority == null })
            check(urls.map { it.path } == listOf("$absolute/src/Foo.kt:7:4", "$absolute/outputs/test.zip",
                "$absolute/Foo.kt:12", "$absolute/src/Foo.kt")) { urls }
            check(urls.last().fragment == "L3C5")
        }
    } finally {
        renderer.dispose()
    }
    println("Windows and macOS links, images, bold ZIP, folders and project boundaries passed")
}

private fun clickMessageLinks(document: HTMLDocument): List<String> {
    val hrefs = mutableListOf<String>()
    SwingUtilities.invokeAndWait {
        val pane = JEditorPane().apply {
            editorKit = HTMLEditorKit()
            isEditable = false
            this.document = document
            setSize(460, 800)
            addHyperlinkListener { if (it.eventType == HyperlinkEvent.EventType.ACTIVATED) hrefs.add(it.description) }
        }
        val link = document.getIterator(HTML.Tag.A)
        while (link.isValid) {
            val point = pane.modelToView2D((link.startOffset + link.endOffset) / 2)
            pane.dispatchEvent(MouseEvent(pane, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0,
                point.centerX.toInt(), point.centerY.toInt(), 1, false, MouseEvent.BUTTON1))
            link.next()
        }
    }
    return hrefs
}

private suspend fun checkCodeLinks(workspace: Path) {
    val file = Files.writeString(workspace.resolve("示例 文件.kt"), "val text = 1\n".repeat(50)).toRealPath()
    val path = file.toString().replace('\\', '/')
    val source = """
        文件 [示例 文件.kt](<$path:12>)

        | 位置 | 说明 |
        | --- | --- |
        | [第 12 行](<$path:12>) | 甲 |
        | [第 24 行](<$path:24:3>) | 乙 |
        | [第 36 行](<$path#L36>) | 丙 |
    """.trimIndent()
    val renderer = WorkbenchMarkdown()
    val document = try {
        checkNotNull(renderer.render(source))
    } finally {
        renderer.dispose()
    }
    val hrefs = clickMessageLinks(document)
    val root = workspace.toString()
    check(hrefs.map { projectFileLink(root, it) } == listOf(
        ProjectFileLink(file, 12, 1), ProjectFileLink(file, 12, 1),
        ProjectFileLink(file, 24, 3), ProjectFileLink(file, 36, 1),
    )) { hrefs }
    val url = file.toUri().toString()
    check(projectFileLink(root, "$url#L8C2") == ProjectFileLink(file, 8, 2))
    check(projectFileLink(root, "$url#L13-L20") == ProjectFileLink(file, 13, 1))
    for (suffix in listOf(":0", ":3:0", ":9999999999999", "#L0", "#note", "?url=x:8")) {
        check(projectFileLink(root, url + suffix) == null) { suffix }
    }
    check(projectFileLink(root, "file://server/share/test.kt:2") == null)
    check(projectFileLink(root, workspace.resolve("missing.kt").toUri().toString() + ":4") == null)
    println("Swing filename and table clicks, source positions and rejected links passed")
}

@Suppress("OVERRIDE_DEPRECATION")
private class TestSettings : PropertiesComponent() {
    private val values = mutableMapOf<String, String>()
    override fun isValueSet(name: String) = name in values
    override fun getValue(name: String) = values[name]
    override fun unsetValue(name: String) { values.remove(name) }
    override fun setValue(name: String, value: String?) {
        if (value == null) unsetValue(name) else values[name] = value
    }
    override fun setValue(name: String, value: String?, defaultValue: String?) =
        setValue(name, value.takeUnless { it == defaultValue })
    override fun setValue(name: String, value: Boolean, defaultValue: Boolean) =
        setValue(name, value.toString(), defaultValue.toString())
    override fun setValue(name: String, value: Int, defaultValue: Int) =
        setValue(name, value.toString(), defaultValue.toString())
    override fun setValue(name: String, value: Float, defaultValue: Float) = Unit
    override fun updateValue(name: String, value: Boolean) = false
    override fun getValues(name: String): Array<String>? = null
    override fun getList(name: String): List<String>? = null
    override fun setValues(name: String, values: Array<out String>?) = Unit
    override fun setList(name: String, values: Collection<String>?) = Unit
}

private suspend fun checkWorkbenchLayout(scope: CoroutineScope) {
    val longName = "longIdentifier".repeat(9)
    val code = "if (isCircle() || (isEllipse() && $longName)) drawOutline()"
    val source = """
        核对了 **图形 SDK、项目中的 SO 源码以及原版源码**，确认两边实现了一致的逻辑。

        ```kotlin
        $code
        ```

        行内代码 `$longName` 和 [链接](https://example.invalid/).

        | 模式 | 位置 |
        | --- | --- |
        | 圆形 | $longName |
    """.trimIndent()
    val renderer = WorkbenchMarkdown()
    val document = try {
        checkNotNull(withTimeout(10000) { renderer.render(source) })
    } finally {
        renderer.dispose()
    }
    SwingUtilities.invokeAndWait {
        val settings = TestSettings()
        val system = WorkbenchFontSettings.read(settings)
        check(!system.custom && system.resolve() == workbenchFont())
        val custom = system.copy(custom = true, family = "Dialog", size = 19)
        custom.save(settings)
        check(WorkbenchFontSettings.read(settings) == custom)
        custom.copy(custom = false).save(settings)
        check(WorkbenchFontSettings.read(settings) == custom.copy(custom = false))
        val panel = WorkbenchFontPanel()
        panel.refreshLabels()
        panel.restore(custom)
        check(panel.snapshot() == custom) { panel.snapshot() }
        panel.restore(system)
        check(panel.snapshot() == system)

        val original = document.getText(0, document.length)
        check(code in original && longName in original)
        val pane = JEditorPane().apply {
            editorKit = HTMLEditorKit()
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            useWorkbenchFont()
            isEditable = false
            this.document = document
        }
        val codeStart = original.indexOf(code)
        pane.select(codeStart, codeStart + code.length)
        val clipboard = Clipboard("code")
        pane.transferHandler.exportToClipboard(pane, clipboard, TransferHandler.COPY)
        check(clipboard.getData(DataFlavor.stringFlavor) == code)
        val draft = JTextArea("保留草稿").apply {
            useWorkbenchFont()
            select(2, 4)
        }
        val attach = composerButton(AllIcons.General.Add)
        val current = composerButton(AllIcons.Actions.ListFiles)
        val fast = JBCheckBox("Fast 模式").apply { useWorkbenchFont() }
        val access = composerButton(AllIcons.General.ArrowDown).apply { text = "自动审批" }
        val insert = composerButton().apply { text = "插入本轮" }
        val stop = composerButton(AllIcons.Run.Stop)
        val button = composerButton(primary = true).apply { text = "排队" }
        val actions = ComposerActions(listOf(attach, current, fast, access), insert, stop, button)
        val root = JPanel().apply {
            add(pane)
            add(draft)
            add(actions)
        }
        for (size in listOf(13, 19, 26, 32, 16)) {
            val font = custom.copy(size = size).resolve()
            refreshWorkbenchFonts(root, font)
            check(pane.font == font && draft.font == font && button.font == font)
            check(draft.selectedText == "草稿" && draft.text == "保留草稿")
            check(button.preferredSize.height >= button.getFontMetrics(font).height + button.insets.top + button.insets.bottom)
            for (width in listOf(655, 260, 428)) {
                actions.setSize(width, 1)
                actions.setSize(width, actions.preferredSize.height)
                actions.doLayout()
                check(attach.width == JBUI.scale(28) && current.width == JBUI.scale(28))
                check(attach.x == JBUI.scale(3) && current.x == attach.x + attach.width + JBUI.scale(3))
                check(button.x + button.width == width - JBUI.scale(3))
                if (insert.width + stop.width + button.width + 4 * JBUI.scale(3) <= width) {
                    check(button.y < insert.y + insert.height && stop.y < insert.y + insert.height)
                }
                for ((index, item) in actions.components.withIndex()) {
                    check(actions.bounds.contains(item.bounds)) { "Action ${item.bounds} outside ${actions.bounds}" }
                    check(actions.components.take(index).none { it.bounds.intersects(item.bounds) })
                }
                pane.fitTextWidth(width)
                pane.setSize(width, pane.preferredSize.height)
                check(pane.minimumSize.width <= width)
                for (offset in original.indices) {
                    if (original[offset].isWhitespace()) continue
                    val rect = pane.modelToView2D(offset)
                    check(rect.x >= 0 && rect.x < width && rect.maxY <= pane.height) {
                        "Clipped text at $offset, width $width, size $size, bounds $rect, height ${pane.height}"
                    }
                }
            }
        }
        insert.isVisible = false
        stop.isVisible = false
        button.text = ""
        val iconPath = "/icons/workbenchSend.svg"
        checkNotNull(ChatPanel::class.java.getResource(iconPath))
        button.icon = IconLoader.getIcon(iconPath, ChatPanel::class.java)
        fast.text = "Fast"
        access.text = "Auto approval"
        actions.setSize(JBUI.scale(420), 1)
        actions.setSize(actions.width, actions.preferredSize.height)
        actions.doLayout()
        check(listOf(current, fast, access, button).all { it.y < attach.y + attach.height })
        check(attach.width == JBUI.scale(28) && button.width <= JBUI.scale(34))
        check(button.x > access.x + access.width)
        access.text = "Manual approval"
        val largeFont = custom.copy(size = 32).resolve()
        refreshWorkbenchFonts(root, largeFont)
        val mode = composerButton(AllIcons.General.ArrowDown).apply {
            text = "Code"
            font = largeFont
        }
        val model = composerButton(AllIcons.General.ArrowDown).apply {
            text = "Extra long model name · Medium"
            font = largeFont
        }
        val options = ComposerActions(listOf(mode, model))
        val images = JPanel().apply {
            repeat(5) { add(ImageAttachmentChip(chatButton(icon = AttachmentThumbnail()), chatButton())) }
        }
        val strip = ComposerAttachmentStrip(images)
        val frame = ChatSurface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6, 5, 4, 5)
            add(strip)
            add(actions)
        }
        val controls = ComposerControls(frame, actions, options).apply {
            add(frame)
            add(options)
        }
        val container = JPanel(BorderLayout()).apply { add(controls, BorderLayout.SOUTH) }
        val toolbarHeights = listOf(900, 260, 900).map { width ->
            container.setSize(JBUI.scale(width), JBUI.scale(600))
            container.doLayout()
            controls.doLayout()
            frame.doLayout()
            strip.doLayout()
            val expected = images.preferredSize.height - images.insets.bottom
            if (width == 260) check(strip.height >= expected + strip.horizontalScrollBar.preferredSize.height)
            else check(strip.height == expected)
            for (bar in listOf(actions, options)) {
                bar.doLayout()
                check(bar.height == bar.preferredSize.height)
                for (item in bar.components.filter { it.isVisible }) {
                    check(item.x >= 0 && item.x + item.width <= bar.width)
                    check(item.y >= 0 && item.y + item.height <= bar.height)
                }
            }
            controls.height
        }
        check(toolbarHeights[1] > toolbarHeights[0] && toolbarHeights[0] == toolbarHeights[2])

        // 固定窗口宽度，不触发调整大小时的布局补偿。每次增删后，第一轮测量就要给附件留出完整高度。
        val emptyHeight = controls.height - strip.height
        for (count in listOf(0, 1, 8, 1, 0, 1)) {
            images.removeAll()
            repeat(count) { images.add(chatButton("GeneralSettingsFragment$it.kt")) }
            strip.isVisible = count > 0
            images.revalidate()
            controls.refreshFrameLayout()
            val expected = if (count == 0) 0 else strip.preferredSize.height
            check(controls.preferredSize.height == emptyHeight + expected)
            container.doLayout()
            controls.doLayout()
            frame.doLayout()
            strip.doLayout()
            if (count > 0) {
                check(strip.height == expected && strip.viewport.height >= images.getComponent(0).preferredSize.height)
                check(strip.horizontalScrollBar.isVisible == (count == 8))
            }
        }
        println("Fixed-width composer first attachment, overflow, removal and re-add passed")
        refreshWorkbenchFonts(root, system.resolve())
        check(pane.font == workbenchFont() && document.getText(0, document.length) == original)

        val type = Project::class.java
        val project = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> error(method.name) } as Project
        val transcript = Transcript()
        val card = MessageCard(ChatEntry("user", "user", WorkbenchText("你"), longName.repeat(3)), project, scope) {}
        transcript.add(card)
        val viewport = javax.swing.JViewport().apply { view = transcript }
        val heights = listOf(620, 280, 620).map { width ->
            viewport.setSize(width, 400)
            val height = transcript.preferredSize.height
            transcript.setSize(width, height)
            transcript.doLayout()
            check(card.width <= width && card.y + card.height <= height)
            height
        }
        check(heights[1] > heights[0] && heights[0] == heights[2]) { heights }
    }
    println("Workbench font settings, selection, reflow, Markdown code copying, tables and mixed-script text passed")
}

private fun checkPrivacy(staging: Path, workspace: Path) {
    check(isSensitiveCodexPath("cfg/.env.production"))
    check(isSensitiveCodexPath("signing/RELEASE.JKS"))
    check(!isSensitiveCodexPath("cfg/.env.example"))
    check(!isSensitiveCodexPath("src/Keys.kt"))
    check(containsLikelyCredential("+password = \"synthetic-test-fixture-value\""))
    check(!containsLikelyCredential("password = getPassword()"))

    val local = workspace.resolve("dir/Example.kt").toString()
    val prompt = composeInput("review", listOf(Attachment("Example.kt", local, selection = "val safe = true")), workspace)
    val payload = prompt.toString()
    check("dir/Example.kt" in payload)
    check(workspace.toString().replace('\\', '/') !in payload)
    check(readSentUserInput(prompt).attachments.single().path == "./dir/Example.kt")

    val screenshots = Files.createDirectory(staging.resolve("privacy-screenshots"))
    val old = Files.writeString(screenshots.resolve("screenshot-old.png"), "old")
    val recent = Files.writeString(screenshots.resolve("screenshot-recent.png"), "recent")
    val other = Files.writeString(screenshots.resolve("other.png"), "untouched")
    val cutoff = System.currentTimeMillis() - 10_000
    Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(cutoff - 1_000))
    Files.setLastModifiedTime(other, java.nio.file.attribute.FileTime.fromMillis(cutoff - 1_000))
    check(clearPreviousClipboardImages(screenshots, cutoff) == 1)
    check(!Files.exists(old) && Files.exists(recent) && Files.exists(other))
    println("Credential screening, relative model context, transcript attachments and screenshot cleanup passed")
}

private fun checkCommandTitles() {
    val shell = "\"C:\\WINDOWS\\System32\\WindowsPowerShell\\v1.0\\powershell.exe\" -NoProfile -Command "
    check(shortCommand(shell + "\"Get-Content -LiteralPath app.kt\"") == "Get-Content -LiteralPath app.kt")
    check(shortCommand("cmd.exe /c \"git status --short\"") == "git status --short")
    check(shortCommand("git log -1\nsecond line") == "git log -1")
    check(shortCommand("echo " + "a".repeat(256)).endsWith("…"))
    println("Terminal titles hide shell wrappers and preserve full commands for expanded output")
}

private fun checkTurnSettings(project: Path) {
    val input = composeInput("test", emptyList())
    val readOnly = TurnOptions(ChatMode.CHAT, AccessMode.FULL_ACCESS).turnParams("t", project.toString(), input, "m", "medium")
    check(readOnly.obj("sandboxPolicy").str("type") == "readOnly")
    check(readOnly.str("approvalPolicy") == "never")
    val auto = TurnOptions(ChatMode.AGENT, AccessMode.AUTO_REVIEW).turnParams("t", project.toString(), input, "m", "low")
    check(auto.obj("sandboxPolicy").str("type") == "workspaceWrite")
    check(auto.obj("sandboxPolicy").arr("writableRoots").first().asString == project.toString())
    check(auto.str("approvalPolicy") == "on-request" && auto.str("approvalsReviewer") == "auto_review")
    val plan = TurnOptions(ChatMode.PLAN, AccessMode.WORKSPACE).turnParams("t", project.toString(), input, "m", "high")
    check(plan.obj("collaborationMode").str("mode") == "plan")
    check(plan.obj("collaborationMode").obj("settings").str("reasoning_effort") == "high")
    val model = json("serviceTiers" to listOf(json("id" to "priority", "name" to "Fast")))
    check(fastTier(model) == "priority" && fastTier(JsonObject()) == null)
    val fast = TurnOptions(ChatMode.CHAT, AccessMode.READ_ONLY, effort = "medium", serviceTier = "priority")
        .turnParams("t", project.toString(), input, "m", "max")
    check(fast.str("serviceTierForTurn") == "priority" && !fast.has("serviceTier"))
    check(fast.str("effort") == "medium")
    val standard = TurnOptions(ChatMode.CHAT, AccessMode.READ_ONLY, model = "different", serviceTier = "default")
        .turnParams("t", project.toString(), input, "m", "max")
    check(standard.str("serviceTierForTurn") == "default" && !standard.has("effort"))
    val executable = project.resolve("codex.exe")
    check(CodexClient.appServerCommand(executable, windows = true) ==
        listOf(executable.toString(), "-c", "features.prefer_mxc=true", "app-server"))
    check(CodexClient.appServerCommand(executable, windows = false) == listOf(executable.toString(), "app-server"))
    println("Turn modes and sandbox policies passed")
}

private fun checkLocalization() {
    check(workbenchMessage(Locale.ENGLISH, "发送") == "Send")
    check(workbenchMessage(Locale.ENGLISH, "粘贴截图") == "Paste screenshot")
    check(workbenchMessage(Locale.ENGLISH, "搜索历史任务") == "Search task history")
    check(workbenchMessage(Locale.ENGLISH, "搜索已打开的任务") == "Search open tasks")
    check(workbenchMessage(Locale.ENGLISH, "已打开 {0} 个任务，{1} 个后台任务待确认", 5, 1) ==
        "5 open tasks, 1 waiting for input in the background")
    check(workbenchMessage(Locale.ENGLISH, "重试连接") == "Reconnect")
    check(workbenchMessage(Locale.ENGLISH, "正在载入任务 {0}", "Task") == "Loading task Task")
    check(workbenchMessage(Locale.CHINA, "没有匹配的任务") == "没有匹配的任务")
    check(workbenchMessage(Locale.CHINA, "发送") == "发送")
    check(workbenchMessage(Locale.JAPAN, "恢复…") == "Restore…")
    check(workbenchMessage(Locale.ENGLISH, "已移除") == "Removed")
    check(workbenchMessage(Locale.ENGLISH, "查看历史补丁 · {0}", "a.kt") == "View historical patch · a.kt")
    check(workbenchMessage(Locale.ENGLISH, "附件 {0}", 3) == "Attachments 3")
    check(workbenchMessage(Locale.CHINA, "已选 {0}/{1} 个差异块", 1, 2) == "已选 1/2 个差异块")
    check(WorkbenchLanguage.fromId(null) == WorkbenchLanguage.STUDIO)
    check(WorkbenchLanguage.fromId("zh-CN").locale == Locale.SIMPLIFIED_CHINESE)
    check(WorkbenchLanguage.fromId("en").locale == Locale.ENGLISH)
    check(workbenchMessage(Locale.ENGLISH, "跟随 IDE 语言") == "Follow IDE language")
    check(workbenchMessage(Locale.ENGLISH, "跟随系统设置") == "Follow system settings")
    check(workbenchMessage(Locale.ENGLISH, "自定义") == "Custom")
    println("English and Chinese resource strings, formatting, and fallback passed")
}

private fun checkReviewTurnIdentity() {
    val review = TurnReference()
    val accepted = json("id" to "review-response", "status" to "inProgress")
    val interrupted = json("id" to "review-response", "status" to "interrupted")
    review.requestSent()
    review.acknowledged(accepted)
    check(review.started("review-event"))
    check(review.activeId == "review-event")
    check(!review.isCurrentCompletion(json("id" to "unrelated", "status" to "completed")))
    check(review.isCurrentCompletion(interrupted))
    review.finish()
    check(review.activeId == null)
    check(!review.started("review-event"))
    check(!review.started("review-response"))
    check(!review.isCurrentCompletion(interrupted))
    review.requestSent()
    check(review.started("normal-turn"))
    review.acknowledged(json("id" to "normal-turn", "status" to "inProgress"))
    check(review.isCurrentCompletion(json("id" to "normal-turn", "status" to "completed")))

    val outOfOrder = TurnReference()
    outOfOrder.requestSent()
    check(outOfOrder.started("review-event"))
    check(!outOfOrder.isCurrentCompletion(interrupted))
    check(outOfOrder.acknowledged(accepted) == interrupted)
    check(outOfOrder.isCurrentCompletion(interrupted))
    outOfOrder.finish()
    check(outOfOrder.activeId == null)
    println("Review response/event IDs, earlier terminal notification, and a subsequent turn passed")
}

private fun checkApprovalReview() {
    val review = json("reviewId" to "review-1", "action" to json("command" to "cmd /d /c echo example"),
        "review" to json("status" to "inProgress"))
    val started = checkNotNull(ApprovalResponses.reviewEntry(review))
    check(!started.done && started.title == ui("自动审批 · 审核中"))
    review.add("review", json("status" to "approved", "rationale" to "Local check"))
    val completed = checkNotNull(ApprovalResponses.reviewEntry(review))
    check(completed.id == started.id && completed.done && completed.title == ui("自动审批 · 已允许"))
    check(completed.text.endsWith("Local check"))
    println("Automatic approval review status passed")
}

private fun checkAttachments() {
    val inputs = composeInput("解释变更", listOf(
        Attachment("Main.kt", "C:/test/Main.kt", selection = "未保存的选中文本", lines = "2–4"),
        Attachment("error.png", "C:/test/error.png", image = true),
        Attachment("voice.wav", "C:/test/voice.wav", audio = true),
        Attachment("audit", "C:/test/.agents/skills/audit/SKILL.md", skill = true),
    ))
    val items = inputs.objects()
    check(items[0].str("text").contains("Main.kt（行 2–4）"))
    check(items[0].str("text").contains("未保存的选中文本"))
    check(items[1].str("type") == "localImage")
    check(items[2].str("type") == "localAudio" && items[2].str("path") == "C:/test/voice.wav")
    check(items[3].str("type") == "skill")
    val restored = readSentUserInput(inputs)
    check(restored.text == "解释变更")
    check(restored.attachments.map { it.label } == listOf("Main.kt", "error.png", "voice.wav", "audit"))
    check(restored.attachments.first().lines == "2–4")
    check(restored.attachments[1].image && restored.attachments[2].audio && restored.attachments[3].skill)
    val literal = "解释这段文本\n\n[IDE 附件]\n- C:/test/example.txt"
    check(readSentUserInput(composeInput(literal, listOf(Attachment("A.kt", "C:/test/A.kt")))).text == literal)
    val legacy = readSentUserInput(com.google.gson.JsonArray().apply {
        add(json("type" to "text", "text" to ("早期消息\n\n[IDE 附件]\n- C:/test/A.kt（行 2–4）" +
            "\n<editor-text>\n- C:/not-an-attachment.txt\n</editor-text>\n- C:/test/B.kt")))
        add(json("type" to "image", "url" to "https://example.invalid/image.png"))
    })
    check(legacy.text == "早期消息" && legacy.attachments.map { it.label } == listOf("A.kt", "B.kt", ui("图片附件")))
    println("Text, selection, image, audio and skill attachment inputs and transcript restoration passed")
}

private fun checkMediaTransfer(staging: Path) {
    val editor = JTextArea()
    val pixels = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB).apply { setRGB(2, 1, 0x6B3B5FC9) }
    val files = listOf(staging.resolve("media-fixture.png").toFile(), staging.resolve("voice.wav").toFile())
    var image: Attachment? = null
    var dropped = emptyList<File>()
    val handler = MediaTransferHandler(object : TransferHandler() {
        override fun importData(component: JComponent, data: Transferable): Boolean {
            editor.replaceSelection(data.getTransferData(DataFlavor.stringFlavor) as String)
            return true
        }
    }, { dropped = it }, { image = saveClipboardImage(it, staging.resolve("clipboard")) })
    fun transfer(flavor: DataFlavor, value: Any) = object : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(flavor)
        override fun isDataFlavorSupported(requested: DataFlavor) = requested == flavor
        override fun getTransferData(requested: DataFlavor): Any =
            if (isDataFlavorSupported(requested)) value else throw UnsupportedFlavorException(requested)
    }
    val screenshot = transfer(DataFlavor.imageFlavor, pixels)
    // 纯截图没有文本。用独立剪贴板走 IDE 的快捷键动作，不读写用户的系统剪贴板。
    check(EditorModificationUtil.getStringContent(screenshot) == null)
    val clipboard = Clipboard("test")
    val key = KeyStroke.getKeyStroke(KeyEvent.VK_V, KeyEvent.CTRL_DOWN_MASK)
    val pasted = mutableListOf<Attachment>()
    val action = PasteScreenshotAction(clipboard) {
        pasted.add(saveClipboardImage(readClipboardImage(clipboard), staging.resolve("clipboard")))
    }
    action.registerCustomShortcutSet(CustomShortcutSet(key), editor)
    val registered = ActionUtil.getActions(editor).filterIsInstance<PasteScreenshotAction>().single()
    check(KeyboardShortcut(key, null) in registered.shortcutSet.shortcuts)
    clipboard.setContents(StringSelection("普通文字"), null)
    check(!registered.canPaste() && runCatching { readClipboardImage(clipboard) }.isFailure)
    editor.text = "已有草稿"
    clipboard.setContents(screenshot, null)
    check(registered.canPaste())
    registered.paste()
    check(editor.text == "已有草稿" && pasted.size == 1)
    val attachment = pasted.single()
    check(ImageIO.read(File(attachment.path)).getRGB(2, 1) == 0x6B3B5FC9)
    check(readAttachmentThumbnail(attachment.path)?.getRGB(2, 1) == 0x6B3B5FC9)
    val input = composeInput("", pasted).objects()
    check(input.single { it.str("type") == "localImage" }.str("path") == attachment.path)
    discardClipboardCopy(attachment)
    action.unregisterCustomShortcutSet(editor)
    check(action !in ActionUtil.getActions(editor))
    editor.text = ""
    println("IDE screenshot paste action, draft preservation, image-only input and text fallback passed")
    val support = TransferHandler.TransferSupport(editor, screenshot)
    check(handler.canImport(support) && handler.importData(support))
    val saved = checkNotNull(image)
    val savedFile = Path.of(saved.path)
    val decoded = ImageIO.read(savedFile.toFile())
    check(saved.image && saved.clipboardCopy && decoded.width == 3 && decoded.height == 2 && decoded.getRGB(2, 1) == 0x6B3B5FC9)
    Files.copy(savedFile, staging.resolve("media-fixture.png"))
    discardClipboardCopy(saved.copy(clipboardCopy = false))
    check(Files.isRegularFile(savedFile))
    discardClipboardCopy(saved)
    check(!Files.exists(savedFile))
    check(handler.importData(editor, transfer(DataFlavor.javaFileListFlavor, files)) && dropped == files)
    check(handler.importData(editor, StringSelection("Plain text paste")) && editor.text == "Plain text paste")
    println("Clipboard PNG pixels, file transfer, plain text paste and draft cleanup passed")
}

private fun checkImageThumbnails(staging: Path) {
    for ((width, height) in listOf(2400 to 1200, 600 to 2400)) {
        val pixels = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = pixels.createGraphics()
        graphics.color = java.awt.Color.RED
        graphics.fillRect(0, 0, width / 2, height)
        graphics.color = java.awt.Color.BLUE
        graphics.fillRect(width / 2, 0, width / 2, height)
        graphics.dispose()
        val attachment = saveClipboardImage(pixels, staging.resolve("clipboard"))
        val path = Path.of(attachment.path)
        val original = Files.readAllBytes(path)
        val preview = checkNotNull(readAttachmentThumbnail(attachment.path))
        check(preview.width <= 144 && preview.height <= 96)
        SwingUtilities.invokeAndWait {
            val icon = AttachmentThumbnail(preview)
            var opens = 0
            var removals = 0
            val open = chatButton(icon = icon).apply { addActionListener { opens++ } }
            val remove = chatButton(hint = "移除图片").apply { addActionListener { removals++ } }
            val chip = ImageAttachmentChip(open, remove)
            chip.setSize(chip.preferredSize)
            chip.doLayout()
            check(chip.width <= JBUI.scale(54) && chip.height <= JBUI.scale(37))
            check(remove.y == 0 && remove.x + remove.width == chip.width)
            val corner = SwingUtilities.getDeepestComponentAt(chip, remove.x + remove.width / 2, remove.height / 2)
            check(corner === remove)
            remove.doClick(0)
            check(opens == 0 && removals == 1)
            check(SwingUtilities.getDeepestComponentAt(chip, chip.width / 2, chip.height / 2) === open)
            open.doClick(0)
            check(opens == 1 && removals == 1)
            open.text = "broken.png"
            chip.setSize(chip.preferredSize)
            chip.doLayout()
            check(!open.bounds.intersects(remove.bounds))
            val rendered = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB)
            val canvas = rendered.createGraphics()
            icon.paintIcon(JButton(), canvas, 0, 0)
            canvas.dispose()
            val x = rendered.width / 2
            val y = rendered.height / 2
            check(rendered.getRGB(x - 3, y) == java.awt.Color.RED.rgb)
            check(rendered.getRGB(x + 3, y) == java.awt.Color.BLUE.rgb)
            if (width > height) check(rendered.getRGB(x, 0) == 0 && rendered.getRGB(0, y) != 0)
            else check(rendered.getRGB(0, y) == 0 && rendered.getRGB(x, 0) != 0)
        }
        check(Files.readAllBytes(path).contentEquals(original))
        check(composeInput("", listOf(attachment)).objects().last().str("path") == attachment.path)
        discardClipboardCopy(attachment)
        check(!Files.exists(path) && readAttachmentThumbnail(attachment.path) == null)
    }
    val corrupt = Files.writeString(staging.resolve("corrupt.png"), "not a PNG")
    check(readAttachmentThumbnail(corrupt.toString()) == null)
    check(readAttachmentThumbnail("https://example.invalid/image.png") == null)
    println("Draft image thumbnails, aspect ratio, original attachment data and fallback passed")
}

private fun checkNextMessage() = SwingUtilities.invokeAndWait {
    val settings = TestSettings()
    check(PredictionMode.read(settings) == PredictionMode.LOCAL)
    settings.setValue(PredictionMode.KEY, "MODEL")
    check(PredictionMode.read(settings) == PredictionMode.MODEL)
    settings.setValue(PredictionMode.KEY, "unknown")
    check(PredictionMode.read(settings) == PredictionMode.LOCAL)

    val draft = Submission("查一下原因", composeInput("查一下原因", emptyList()), TurnOptions(ChatMode.AGENT, AccessMode.WORKSPACE))
    val messages = listOf(
        ChatEntry("old", "answer", "Codex", "older answer"),
        ChatEntry("local:${draft.id}", "user", "You", "ignored attachment excerpt"),
        ChatEntry("first", "answer", "Codex", "working..."),
        ChatEntry("followup", "user", "You", "看一下这个问题"),
        ChatEntry("command", "command", "Tool", "not for prediction"),
        ChatEntry("answer", "answer", "Codex", "问题在 Example.kt 的参数传递。"),
    )
    check(completedExchange(draft, messages.dropLast(1), false) == null)
    val exchange = checkNotNull(completedExchange(draft, messages, false))
    check(exchange.prompt == "看一下这个问题" && exchange.answer == messages.last().text)
    check(exchange.localSuggestion()?.contains("Example.kt") == true)
    check(exchange.copy(prompt = "Explain this", answer = "Build failed").localSuggestion()?.startsWith("Find") == true)
    check(exchange.copy(mode = ChatMode.PLAN).localSuggestion()?.contains("计划") == true)
    check(exchange.copy(answer = "还没验证", changed = true).localSuggestion() == null)
    check(exchange.copy(answer = "OK").localSuggestion() == null)
    check(exchange.copy(answer = "0.6.0 安装包已打包，暂未安装").localSuggestion()?.contains("安装 0.6.0") == true)

    // 只推荐本轮明确剩下的动作。已完成的工作、代码示例、其他平台的结果不能互相覆盖。
    fun expect(prompt: String, answer: String, expected: String?, changed: Boolean = true) {
        val actual = CompletedExchange(prompt, answer, ChatMode.AGENT, changed).localSuggestion()
        check(actual == expected) { "Expected $expected, got $actual for $answer" }
    }
    expect("检查横竖屏", "构建和单测通过，尚未在真机上验证横竖屏切换。", "在真机上验证一下横竖屏切换。")
    expect("修复聊天丢字", "编译通过，尚未做真机验证。", "在真机上验证一下聊天丢字。")
    expect("查一下", "已在 Windows 上验证通过。macOS 上尚未验证。", "在 macOS 上再测一下。")
    expect("修一下 Ctrl+Enter", "已修好，尚未在 Android Studio 里实测。", "在 Android Studio 里验证一下 Ctrl+Enter。")
    expect("排查历史加载", "根因在 History.kt，下一步建议核对切换任务时草稿是否保留。", "核对一下切换任务时草稿是否保留。", false)
    expect("查一下缓存问题", "看过 Config.kt。根因在 History.kt。", "帮我修复 History.kt 里的这个问题并复测。", false)
    expect("只分析，不要改", "问题在 History.kt。", "具体说说 History.kt 里应该怎么改。", false)
    expect("修复编译", "之前编译失败，修复后构建通过。", null)
    expect("检查一下", "之前编译失败，已定位到原因并修复了。", null)
    expect("修复并测试", "第一次测试失败，修复后测试全部通过。", null)
    expect("帮我检查", "未在 macOS 验证输入法。Windows 复测通过。", "在 macOS 验证一下输入法。")
    expect("帮我检查", "尚未验证键盘操作。随后补测，所有测试通过。", null)
    expect("再看一次", "```text\n测试失败\n```\n已完成。", null)
    expect("这是干嘛的", "Example.kt 负责存储窗口的位置。", null, false)
    expect("优化一下", "已修改 Example.kt。", null)
    expect("修复", "测试通过，只有 `:app:testDebug` 仍然失败。", "查一下 :app:testDebug 失败的原因，给我最小修复方案。")
    expect("发我安装包", "已从 0.7.5 升级到 0.7.6，codex-workbench-0.7.6.zip 已打包，未安装。", "帮我安装 0.7.6 并验证这次改动。")
    expect("通过后我自行更新", "0.7.6 安装包已打包，暂未安装。", null)
    expect("我自己装", "0.7.6 安装包已打包，暂未安装。", null)
    expect("Check the fix", "HistoryTest failed. Build succeeded.", "Find out why HistoryTest failed and suggest the smallest fix.")
    expect("Check the fix", "Tests failed. All tests passed after the fix.", null)
    expect("Check the fix", "All checks passed. No failing tests.", null)
    expect("Check the fix", "Build failed initially but passed after the fix.", null)
    expect("Test paste", "Clipboard paste was not tested on macOS.", "Verify clipboard paste on macOS.")
    expect("Check task switching", "Next step: verify draft isolation between tabs.", "Verify draft isolation between tabs.")
    expect("Test the change", "Clipboard paste was not tested.", "Verify clipboard paste.")
    expect("查下这个报错", "还需要检查 password = \"do-not-expose-this-value\"。", null)
    expect("检查一下任务切换", "下一步建议检查任务切换。", null)
    val pending = messages.dropLast(1) + ChatEntry("reply", "answer", "Codex", "还没验证。")
    val changes = ChatEntry("summary", "changes", WorkbenchText("Done"), "",
        changedFiles = listOf(ChangedFile("src/ui/Composer.kt", "update")))
    check(completedExchange(draft, pending + changes, true)?.localSuggestion()?.contains("Composer.kt") == true)
    check(completedExchange(draft, pending + changes.copy(changedFiles = listOf(ChangedFile("auth.json", "update"))), true)
        ?.localSuggestion() == null)
    check(!exchange.usefulDraft("看一下这个问题！"))
    check(!exchange.usefulDraft("继续") && !exchange.usefulDraft("我已确认，允许操作"))
    check(!exchange.usefulDraft("/review") && !exchange.usefulDraft("下一步\n开始"))
    check(!exchange.copy(prompt = "不要安装").usefulDraft("安装 0.7.6"))
    check(!exchange.copy(prompt = "只分析").usefulDraft("直接修改文件"))
    println("Contextual follow-ups, resolved failures, explicit scope, local file names and silence passed")

    val scope = CoroutineScope(Dispatchers.Unconfined)
    val input = MessageComposer().apply {
        placeholder = "placeholder"
        setSize(340, 96)
    }
    val tab = KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0)
    val original = input.inputMap.get(tab)
    val button = input.components.filterIsInstance<JButton>().single { it.name == "acceptNextMessage" }
    var calls = 0
    input.offerSuggestion(scope, PredictionMode.OFF, exchange) { calls++; "skip" }
    check(!button.isVisible && input.document.length == 0)
    input.offerSuggestion(scope, PredictionMode.LOCAL, exchange) { calls++; "skip" }
    input.doLayout()
    check(button.isVisible && button.x > 0 && button.x + button.width <= input.width)
    for (width in listOf(240, 640)) {
        input.setSize(width, 135)
        refreshWorkbenchFonts(input, java.awt.Font("Dialog", java.awt.Font.PLAIN, if (width == 240) 24 else 14))
        input.doLayout()
        val hint = input.components.filterIsInstance<JTextArea>().single()
        check(hint.x + hint.width < button.x && button.x + button.width <= width && !hint.contains(1, 1))
    }
    check(input.text.isEmpty() && input.selectedText == null && input.inputMap.get(tab) == "acceptNextMessage")
    input.actionMap.get(input.inputMap.get(tab)).actionPerformed(ActionEvent(input, 0, "Tab"))
    check(input.text == exchange.localSuggestion() && input.caretPosition == input.text.length)
    check(!button.isVisible && input.inputMap.get(tab) == original)
    input.offerSuggestion(scope, PredictionMode.MODEL, exchange) { calls++; "skip" }
    check(calls == 0 && input.text == exchange.localSuggestion())
    input.text = ""
    input.offerSuggestion(scope, PredictionMode.MODEL, exchange) { calls++; null }
    check(input.text.isEmpty() && button.isVisible)
    input.dismissSuggestion()
    check(input.inputMap.get(tab) == original && input.emptyText.text == "placeholder")
    input.offerSuggestion(scope, PredictionMode.MODEL, exchange) { "" }
    check(!button.isVisible && input.emptyText.text == "placeholder")
    input.offerSuggestion(scope, PredictionMode.MODEL, exchange) { calls++; "再查一下调用顺序" }
    button.doClick(0)
    check(input.text == "再查一下调用顺序" && !button.isVisible)
    input.text = ""
    val late = CompletableDeferred<String>()
    input.offerSuggestion(scope, PredictionMode.MODEL, exchange) { calls++; late.await() }
    input.append("正在中文输入")
    input.text = ""
    late.complete("late suggestion")
    check(!button.isVisible && input.text.isEmpty() && calls == 3)
    input.offerSuggestion(scope, PredictionMode.LOCAL, exchange) { error("Unexpected model request") }
    input.append("@current")
    check(!button.isVisible && input.text == "@current" && input.inputMap.get(tab) == original)
    println("Local next messages, language, Tab, click, dismissal, draft isolation and stale model results passed")
}

private suspend fun checkProtocol(source: Path, cwd: Path) = withTimeout(15_000) {
    val server = source.resolve("src/test/resources/fake-codex.mjs")
    CodexClient.connect(listOf("node", server.toString()), cwd).use { client ->
        val load = ModelMenuLoad()
        var opened = 0
        check(load.begin())
        val response = async { client.request("model/list", json("limit" to 50)) }
        check(!load.begin { opened++ })
        check(load.active && opened == 0)
        val preSendModels = response.await().arr("data").objects()
        checkNotNull(load.finish(ready = true)).invoke()
        check(opened == 1 && !load.active && load.finish(ready = true) == null)
        check(load.begin { error("Picker reopened after closing") })
        check(load.finish(ready = false) == null)
        check(load.begin() && load.finish(ready = true) == null)
        check(preSendModels.single().str("model") == "fixture-model")
        check(preSendModels.single().arr("supportedReasoningEfforts").objects().map { it.str("reasoningEffort") } == listOf("low", "high"))
        val path = cwd.resolve("Sample").toAbsolutePath().normalize()
        var previewIds = emptyList<String>()
        val all = client.loadProjectHistory(path) { previewIds = it.map { row -> row.str("id") } }
        check(previewIds == listOf("current"))
        check(all.map { it.str("id") } == listOf("current", "repaired"))
        val sibling = client.loadProjectHistory(path.resolveSibling("Sample1"), verify = false)
        check(sibling.single().str("cwd").endsWith("Sample1"))
        val legacyList = client.loadProjectHistory(path.resolveSibling("legacy")) { error("Unexpected preview") }
        check(legacyList.size == 2)
        check(projectMatches(path, json("cwd" to path.resolve("nested/..").toString())))
        check(!projectMatches(path, json("cwd" to "bad\u0000path")))
        val unindexed = path.resolveSibling("empty-index")
        check(client.loadProjectHistory(unindexed).single().str("id") == "own")
        check(runCatching { client.loadThreadHistory("wrong-project", unindexed) }.exceptionOrNull()?.message ==
            ui("该任务不属于当前项目"))
        println("Indexed history, full refresh, legacy fallback and exact project isolation passed")
        println("App-server exposes models and supported reasoning before starting a conversation or turn")
        val preview = client.loadThreadHistory("shared")
        check(preview.readOnly && preview.response.obj("thread").str("name") == "Shared history")
        val turns = preview.response.obj("thread").arr("turns").objects()
        check(turns.map { it.str("id") } == listOf("old", "new"))
        check(turns.last().arr("items").objects().single().str("text") == "Latest answer")
        check(!client.loadThreadHistory("shared").readOnly)
        val legacy = client.loadThreadHistory("legacy")
        check(legacy.readOnly && legacy.response.obj("thread").arr("turns").objects().single().str("id") == "full")
        check(runCatching { client.loadThreadHistory("denied") }.exceptionOrNull()?.message == "permission denied")
        println("Writer conflict, ordered read-only history, reconnect, legacy fallback and unrelated errors passed")
        val thread = client.request("thread/start").obj("thread").str("id")
        check(thread == "fixture-thread")
        val first = client.request("turn/start", json("threadId" to thread, "input" to composeInput("first", emptyList())))
        val turn = first.obj("turn").str("id")
        check(client.events.receive().method == "turn/started")
        check(runCatching { client.request("turn/steer", json("threadId" to thread, "expectedTurnId" to "wrong")) }
            .exceptionOrNull() is CodexRpcException)
        val steer = client.request("turn/steer", json("threadId" to thread, "expectedTurnId" to turn,
            "input" to composeInput("same-turn instruction", emptyList())))
        check(steer.str("turnId") == turn)
        val delta = client.events.receive()
        check(delta.method == "item/agentMessage/delta" && delta.params.str("delta") == "same-turn instruction")
        val approval = client.events.receive()
        check(approval.id?.asString == "gate")
        val buttons = ApprovalResponses.choices(approval)
        check(buttons.map { it.response.str("decision") } == listOf("acceptForSession", "decline"))
        client.respond(checkNotNull(approval.id), buttons.first().response)
        check(client.events.receive().method == "serverRequest/resolved")
        client.request("turn/interrupt", json("threadId" to thread, "turnId" to turn))
        check(client.events.receive().params.obj("turn").str("status") == "interrupted")
        val exchange = CompletedExchange("查一下原因", "问题在 Example.kt", ChatMode.AGENT, false, "LocalOnly.kt")
        suspend fun predict(request: CompletedExchange, model: JsonObject): String? {
            val prediction = NextMessageRequest()
            val result = async { prediction.predict(client, cwd.toString(), "fixture-model", request, model) }
            repeat(2) {
                val response = client.events.receive()
                check(response.method == "turn/completed")
                prediction.receive(response.params)
            }
            check(client.events.receive().method == "fixture/predictionReleased")
            return result.await()
        }
        check(predict(exchange, preSendModels.single()) == "再看一下调用链")
        val mediumOnly = json("supportedReasoningEfforts" to listOf(json("reasoningEffort" to "medium")))
        check(predict(exchange.copy(answer = "已解决，所有测试通过"), mediumOnly) == "")
        val sensitive = exchange.copy(answer = "api_key = \"12345678901234567890\"")
        check(NextMessageRequest().predict(client, cwd.toString(), "fixture-model", sensitive) == null)
        println("Isolated read-only prediction, unrelated completion, cleanup and credential checks passed")
        checkWorkbenchIdle(this, client)
    }
    println("Ordered stdio events, same-turn steering, invalid turn, scoped approval and interrupt passed")
}

private fun checkSteerMessages(project: Project, scope: CoroutineScope) {
    val session = ChatWorkspace(project, scope).active
    // 独立进程没有 IDE 项目信任服务，直接按协议顺序驱动正式会话的消息处理，避免打开真实项目。
    fun method(name: String) = session.javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }
    val show = method("showSubmission")
    val confirm = method("confirmSubmission")
    val read = method("readItem")
    val settings = TurnOptions(ChatMode.AGENT, AccessMode.WORKSPACE)
    fun receive(item: JsonObject, done: Boolean = true) = read.invoke(session, item, done, false, "turn-1")
    fun echo(draft: Submission, serverId: String, legacy: Boolean = false) =
        json("id" to serverId, "type" to "userMessage", "content" to draft.input).apply {
            if (!legacy) addProperty("clientId", draft.id)
        }
    try {
        val compact = json("type" to "contextCompaction", "id" to "compact")
        receive(compact, false)
        val files = listOf(Attachment("Example.kt", "src/Example.kt"))
        val draft = Submission("检查这段代码", composeInput("检查这段代码", files), settings, files)
        show.invoke(session, draft, false)
        val pending = session.entries.last()
        check(!pending.done && pending.text == draft.prompt && pending.attachments == files)
        val widget = MessageCard(pending, project, scope) {}
        fun showsPrompt(container: java.awt.Container): Boolean = container.components.any {
            it.isVisible && (it is JTextArea && it.text == draft.prompt || it is java.awt.Container && showsPrompt(it))
        }
        check(showsPrompt(widget))
        confirm.invoke(session, draft, true)
        val accepted = session.entries.last()
        check(accepted.id == pending.id && accepted.done && accepted.title == ui("你 · 已加入当前轮"))
        check(widget.update(accepted) && showsPrompt(widget))
        receive(compact)
        receive(json("type" to "agentMessage", "id" to "response", "text" to "继续检查"))
        repeat(2) { receive(echo(draft, "echo-1")) }
        val user = session.entries.single { it.kind == "user" }
        check(user.id == pending.id && user.done && user.attachments == files && user.title == ui("你"))
        check(session.entries.last().id == "response")

        // 相同文本的两次真实插入要各留一条，重复事件不能占用下一条本地消息。
        val first = Submission("继续", composeInput("继续", emptyList()), settings)
        val second = first.copy()
        show.invoke(session, first, false)
        show.invoke(session, second, false)
        repeat(2) { receive(echo(first, "legacy-1", legacy = true)) }
        confirm.invoke(session, first, true)
        check(session.entries.takeLast(2).map { it.done } == listOf(true, false))
        receive(echo(second, "legacy-2", legacy = true))
        check(session.entries.count { it.text == "继续" && it.done } == 2)
        val delayed = first.copy()
        show.invoke(session, delayed, false)
        session.javaClass.getDeclaredField("failedDraft").apply { isAccessible = true }.set(session, delayed)
        check(session.preventsUnload)
        method("markUnconfirmed").invoke(session, "local:${delayed.id}", "发送未确认")
        check(session.entries.last().title == ui("发送未确认"))
        receive(echo(delayed, "late"))
        check(session.failedDraft == null && session.entries.count { it.text == "继续" } == 3)
        check(!session.preventsUnload)
        val unsent = first.copy()
        show.invoke(session, unsent, false)
        method("returnToQueue").invoke(session, listOf(unsent))
        check(session.queuePaused && session.queued.single() === unsent)
        check(session.preventsUnload)
        check(session.entries.none { it.id == "local:${unsent.id}" })
    } finally {
        session.dispose()
    }
    println("Steering bubbles, delayed compaction, attachments, repeated input, late receipts and unsent queue passed")
}

private fun checkTaskSwitching(project: Project, scope: CoroutineScope, client: CodexClient) {
    val workspace = ChatWorkspace(project, scope)
    val first = workspace.active
    fun bind(session: ChatSession, id: String) {
        val method = session.javaClass.declaredMethods.single { it.name == "adoptThread" }
        method.isAccessible = true
        method.invoke(session, json("thread" to json("id" to id, "name" to "Task $id")), false, false)
    }
    fun deliver(method: String, params: JsonObject, approval: Boolean = false) = runBlocking {
        val id = if (approval) json("id" to "gate").get("id") else null
        workspace.route(client, ServerMessage(method, params, id))
    }
    fun turn(id: String, status: String) =
        json("threadId" to id, "turn" to json("id" to "turn-$id", "status" to status))
    lateinit var bar: TaskBar
    var historyOpened = false
    fun refresh() {
        bar.dismiss()
        bar.sync()
        bar.doLayout()
    }
    bar = TaskBar(workspace, { workspace.select(it); refresh() }, { check(workspace.close(it)); refresh() },
        { workspace.open(); refresh() }, { historyOpened = true })
    val count = bar.components.filterIsInstance<JButton>().single { it.text == "1" }
    val reminder = bar.components.filterIsInstance<JLabel>().single()
    val chooser = bar.dropdown
    fun layout(width: Int): List<TaskTab> {
        bar.setSize(JBUI.scale(width), bar.preferredSize.height)
        bar.doLayout()
        val visible = bar.components.filterIsInstance<TaskTab>().filter { it.isVisible }
        check(visible.single { it.active }.session === workspace.active)
        check(visible.all { it.width > 0 && it.y == 0 && (!count.isVisible || it.x + it.width <= count.x) })
        return visible
    }
    try {
        check(layout(320).size == 1 && !count.isVisible)
        check(workspace.open() === first)
        bind(first, "A")
        deliver("turn/started", turn("A", "inProgress"))
        val second = workspace.open()
        check(first !== second && workspace.active === second && workspace.foregroundTaskRunning)
        check(!workspace.close(first) && workspace.preventsUnload)
        bind(second, "B")
        deliver("turn/started", turn("B", "inProgress"))
        for (id in listOf("A", "B", "A", "unrelated")) {
            deliver("item/agentMessage/delta", json("threadId" to id, "turnId" to "turn-$id", "itemId" to "same", "delta" to id))
        }
        check(first.entries.single().text == "AA" && second.entries.single().text == "B")
        deliver("item/commandExecution/requestApproval", json("threadId" to "A", "turnId" to "turn-A"), true)
        check(first.needsAnswer && !second.needsAnswer && workspace.active === second)
        refresh()
        check(count.isVisible && count.text == "2" && reminder.isVisible)
        check(layout(260).single().session === second)
        val tab = layout(650).first { it.session === first }
        val buttons = tab.components.filterIsInstance<JButton>()
        check(tab.state == TaskState.INPUT && buttons.first().text == "Task A" && !buttons.last().isEnabled)
        check(buttons.first().toolTipText.contains(ui("待确认")) && !buttons.last().isVisible)
        buttons.first().dispatchEvent(MouseEvent(buttons.first(), MouseEvent.MOUSE_CLICKED, 1, 0, 3, 3, 1, false, MouseEvent.BUTTON2))
        check(workspace.sessions.size == 2)
        buttons.first().doClick(0)
        check(workspace.active === first && workspace.lastThreadId == "A" && !reminder.isVisible)
        deliver("serverRequest/resolved", json("requestId" to "gate"))
        bar.update(first)
        check(tab.state == TaskState.RUNNING)
        check(!first.needsAnswer)
        deliver("turn/completed", turn("B", "completed"))
        check(!second.running && first.running && workspace.foregroundTaskRunning)
        bar.update(second)
        check(layout(650).single { !it.active }.state == TaskState.DONE)
        count.doClick(0)
        check(chooser.isVisible && chooser.list.model.size == 2 && chooser.list.selectedValue.session === first)
        chooser.setSize(JBUI.scale(500), JBUI.scale(560))
        chooser.doLayout()
        val panel = chooser.components.single() as JPanel
        check(panel.x > 0 && panel.y > 0 && panel.x + panel.width < chooser.width && panel.y + panel.height < chooser.height)
        check(chooser.list.fixedCellWidth == panel.width - panel.insets.left - panel.insets.right)
        // 弹框内的底色要遮住聊天文字，框外保留半透明遮罩和可点击的收起区域。
        val image = BufferedImage(chooser.width, chooser.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            chooser.paint(graphics)
        } finally {
            graphics.dispose()
        }
        check(image.getRGB(panel.x + panel.width / 2, panel.y + JBUI.scale(4)) ushr 24 == 255)
        check(image.getRGB(chooser.width / 2, chooser.height - 1) ushr 24 in 1..254)
        chooser.dispatchEvent(MouseEvent(chooser, MouseEvent.MOUSE_PRESSED, 1, 0, chooser.width / 2, chooser.height - 1, 1, false))
        check(!chooser.isVisible && workspace.active === first && !historyOpened)
        count.doClick(0)
        chooser.search.text = "missing"
        chooser.search.postActionEvent()
        check(chooser.isVisible && chooser.list.model.size == 0 && workspace.active === first)
        chooser.search.text = "tASk B"
        check(chooser.list.model.size == 1 && chooser.list.selectedValue.session === second)
        chooser.search.postActionEvent()
        check(!chooser.isVisible && workspace.active === second && !second.unreadCompletion && !historyOpened)
        check(workspace.open("B") === second && workspace.sessions.size == 2)
        deliver("thread/name/updated", json("threadId" to "A", "threadName" to "Changed A"))
        check(workspace.lastThreadId == "B" && first.title == "Changed A" && second.title == "Task B")
        deliver("turn/completed", turn("A", "completed"))
        check(!workspace.foregroundTaskRunning && !workspace.preventsUnload)
        bar.update(first)
        check(tab.state == TaskState.DONE && tab.title == "Changed A")
        bar.components.filterIsInstance<JButton>().single { it.toolTipText == ui("新任务") }.doClick(0)
        val third = workspace.active
        bind(third, "C")
        val fourth = workspace.open()
        bind(fourth, "D")
        refresh()
        check(count.text == "4" && layout(900).size == 4)
        val compact = layout(410)
        check(compact.size in 1..3 && first !in compact.map { it.session })
        count.doClick(0)
        val down = chooser.search.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
        chooser.search.actionMap.get(down).actionPerformed(ActionEvent(chooser.search, 0, "down"))
        check(chooser.list.selectedValue.session === third)
        deliver("turn/started", turn("D", "inProgress"))
        bar.update(fourth)
        deliver("turn/completed", turn("D", "failed"))
        bar.update(fourth)
        check(chooser.list.model.getElementAt(0).state == TaskState.ERROR && chooser.list.selectedValue.session === third)
        chooser.search.postActionEvent()
        check(workspace.active === third && !chooser.isVisible)
        count.doClick(0)
        val escape = chooser.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0))
        chooser.actionMap.get(escape).actionPerformed(ActionEvent(chooser, 0, "cancel"))
        check(!chooser.isVisible && workspace.active === third)
        count.doClick(0)
        chooser.search.text = "Changed A"
        chooser.list.setSize(300, 160)
        chooser.list.dispatchEvent(MouseEvent(chooser.list, MouseEvent.MOUSE_CLICKED, 1, 0, 4, 4, 1, false, MouseEvent.BUTTON1))
        check(!chooser.isVisible && workspace.active === first)
        bar.refreshFonts(bar.font.deriveFont(26f))
        check(layout(320).single() === tab && tab.state == TaskState.IDLE && !first.unreadCompletion)
        val title = buttons.first()
        title.dispatchEvent(MouseEvent(title, MouseEvent.MOUSE_CLICKED, 1, 0, 3, 3, 2, false, MouseEvent.BUTTON1))
        check(bar.editor.isVisible && bar.editor.text == "Changed A")
        bar.editor.text = "Canceled"
        val cancel = bar.editor.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0))
        bar.editor.actionMap.get(cancel).actionPerformed(ActionEvent(bar.editor, 0, "cancel"))
        check(!bar.editor.isVisible && tab.title == "Changed A")
        deliver("thread/name/updated", json("threadId" to "C", "threadName" to "检查窄窗口下任务切换菜单的中文标题是否完整显示"))
        bar.update(third)
        bar.refreshFonts(bar.font.deriveFont(32f))
        count.doClick(0)
        chooser.search.text = "窄窗口"
        chooser.list.setSize(250, 400)
        val row = chooser.list.getCellBounds(0, 0)
        check(row.height in 64..360 && chooser.list.selectedValue.session === third)
        panel.components.filterIsInstance<JButton>().single().doClick(0)
        check(historyOpened && !chooser.isVisible && workspace.active === first)
        bar.refreshFonts(workbenchFont())
        val idle = layout(900).single { it.session === fourth }.components.filterIsInstance<JButton>()
        idle.first().dispatchEvent(MouseEvent(idle.first(), MouseEvent.MOUSE_ENTERED, 1, 0, 3, 3, 0, false))
        check(idle.last().isVisible && idle.last().isEnabled)
        idle.first().dispatchEvent(MouseEvent(idle.first(), MouseEvent.MOUSE_CLICKED, 1, 0, 3, 3, 1, false, MouseEvent.BUTTON2))
        check(fourth !in workspace.sessions && count.text == "3" && workspace.active === first)
        check(workspace.close(third))
        refresh()
        val draft = Submission("pending", composeInput("pending", emptyList()), TurnOptions(ChatMode.AGENT, AccessMode.WORKSPACE))
        first.javaClass.getDeclaredMethod("returnToQueue", Collection::class.java).apply { isAccessible = true }
            .invoke(first, listOf(draft))
        check(workspace.preventsUnload && !workspace.close(first) && second.queued.isEmpty())
        bar.update(first)
        check(!buttons.last().isEnabled)
        check(workspace.open("A") === first && first.takeQueued(draft.id) === draft)
        check(workspace.close(first) && workspace.active === second && workspace.lastThreadId == "B")
        check(!workspace.close(second) && workspace.sessions.size == 1)
        refresh()
        check(!count.isVisible && layout(320).single().session === second)
    } finally {
        workspace.dispose()
    }
    println("Parallel tasks, single-row tabs, task picker backdrop and dismissal, search, status, rename, approvals and close protection passed")
}

private fun checkWorkbenchIdle(scope: CoroutineScope, client: CodexClient) = SwingUtilities.invokeAndWait {
    // 独立测试进程只提供空项目设置，不读取开发者的最近对话和登录状态。
    val settings = TestSettings()
    var basePath = "Sample"
    val type = Project::class.java
    val project = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        when (method.name) {
            "getService" -> settings
            "getBasePath" -> basePath
            "getLocationHash" -> basePath
            "getServiceIfCreated" -> null
            "isDisposed" -> false
            else -> error(method.name)
        }
    } as Project
    checkSteerMessages(project, scope)
    checkTaskSwitching(project, scope, client)
    // 模拟复制了 .idea 的相邻项目，不能误恢复原目录的任务。
    basePath = "Sample1"
    val workspace = ChatWorkspace(project, scope)
    check(workspace.lastThreadId == null)
    val session = workspace.active
    fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    val timer = field(workspace, "idleTimer").get(workspace) as Timer
    try {
        workspace.windowVisibilityChanged(true)
        check(!session.connected && !timer.isRunning && !workspace.preventsUnload)
        field(workspace, "client").set(workspace, client)
        workspace.windowVisibilityChanged(false)
        check(timer.isRunning && timer.initialDelay == 120_000 && !timer.isRepeats && !workspace.preventsUnload)
        workspace.windowVisibilityChanged(true)
        check(!timer.isRunning && client.alive)
        for (flag in listOf("starting", "serverActive", "stopping", "historyLoading", "revertingPatch", "signingIn")) {
            val owner = if (flag == "signingIn") workspace else session
            field(owner, flag).setBoolean(owner, true)
            check(workspace.preventsUnload) { flag }
            workspace.windowVisibilityChanged(false)
            check(!timer.isRunning && client.alive)
            field(owner, flag).setBoolean(owner, false)
            check(!workspace.preventsUnload) { flag }
            workspace.windowVisibilityChanged(true)
        }
        workspace.windowVisibilityChanged(false)
        timer.actionListeners.single().actionPerformed(ActionEvent(timer, 0, "timeout"))
        check(!session.connected && !client.alive)
    } finally {
        workspace.dispose()
    }
    println("Lazy workbench, hidden idle timeout, reopen and busy safeguards passed")
}

private suspend fun checkRevert(directory: Path) {
    Files.createDirectory(directory)
    fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", directory.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        return output
    }
    git("init", "-q")
    git("config", "user.name", "Codex Chat Test")
    git("config", "user.email", "test@example.invalid")
    git("config", "core.autocrlf", "false")
    val edited = directory.resolve("edited.txt")
    val unrelated = directory.resolve("unrelated.txt")
    Files.writeString(edited, "before\n")
    Files.writeString(unrelated, "base\n")
    git("add", ".")
    git("commit", "-qm", "baseline")
    Files.writeString(edited, "after\n")
    val patch = git("diff", "--", "edited.txt")
    val edit = ChangedFile(edited.toString(), "update", LineChanges(5, 4))
    val moved = edit.copy(movePath = directory.resolve("renamed.txt").toString())
    check(summarizeChanges(listOf(moved), null, directory).files.single().path == moved.movePath)
    val summary = summarizeChanges(listOf(edit, edit), patch, directory)
    check(summary.canReverse && summary.files.single() == edit.copy(counts = LineChanges(1, 1))) { summary }
    val incomplete = summarizeChanges(listOf(edit, ChangedFile(unrelated.toString(), "update")), patch, directory)
    check(!incomplete.canReverse && incomplete.files.size == 2)
    check(summarizeChanges(listOf(edit, edit), null, directory).files.single().counts == null)
    val fileChange = json("type" to "fileChange", "status" to "completed", "changes" to listOf(
        json("path" to "edited.txt", "kind" to json("type" to "update"), "diff" to patch),
    ))
    check(readChangedFiles(fileChange).single().counts == LineChanges(1, 1))
    Files.writeString(unrelated, "user work\n")
    Files.writeString(edited, "later user work\n")
    check(runCatching { applyReversePatch(directory, patch) }.isFailure)
    check(Files.readString(edited) == "later user work\n")
    Files.writeString(edited, "after\n")
    applyReversePatch(directory, patch)
    check(Files.readString(edited) == "before\n")
    check(Files.readString(unrelated) == "user work\n")
    println("Turn change summaries, patch coverage, rollback and dirty-workspace protection passed")

    Files.delete(edited)
    val mixed = git("diff")
    val deletion = git("diff", "--", "edited.txt")
    check(runCatching { applyReversePatch(directory, deletion) }.exceptionOrNull()?.message == ui("文件已移除，无法恢复。"))
    check(Files.notExists(edited) && Files.readString(unrelated) == "user work\n")
    checkRemovedFiles(directory, mixed, deletion)
}

private suspend fun checkRemovedFiles(base: Path, patch: String, deletion: String) = coroutineScope {
    val type = Project::class.java
    val project = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        when (method.name) {
            "getBasePath" -> base.toString()
            "isDisposed" -> false
            else -> error(method.name)
        }
    } as Project
    val dispatcher = Executor { SwingUtilities.invokeLater(it) }.asCoroutineDispatcher()
    val scope = CoroutineScope(coroutineContext + dispatcher)
    suspend fun onEdt(block: () -> Unit) {
        withContext(dispatcher) { block() }
        coroutineContext.job.children.toList().joinAll()
    }
    fun controls(root: JComponent): List<JComponent> =
        listOf(root) + root.components.filterIsInstance<JComponent>().flatMap { controls(it) }
    val outputs = mutableListOf<Pair<String?, String>>()
    val restored = mutableListOf<String>()
    val files = summarizeChanges(emptyList(), patch, base).files
    val entry = ChatEntry("mixed", "changes", localizedText("本轮完成"), "", changedFiles = files)
    val review = ReviewDiff(entry.id, patch, true, splitRestorePatch(patch))
    check(files.single { it.path == "edited.txt" }.kind == "delete")
    check(historicalPatch(files.first { it.path == "edited.txt" }, review.copy(remaining = emptyList()), base) == deletion)
    lateinit var card: ChangedFilesCard
    fun button(text: String) = controls(card).filterIsInstance<JButton>().single { it.text == text }
    fun restore(text: String) = controls(button(text).parent as JPanel).filterIsInstance<JButton>().single { it.text.isEmpty() }
    fun removedCount() = controls(card).filterIsInstance<JLabel>().count { it.isVisible && it.text == ui("已移除") }
    onEdt {
        card = ChangedFilesCard(project, scope, { error("Unexpected turn restore") }, { _, path -> restored.add(path) }) { _, text, path ->
            outputs.add(path to text)
        }
        card.update(entry, review, true)
    }
    onEdt {
        check(removedCount() == 1 && !restore("edited.txt").isEnabled && restore("unrelated.txt").isEnabled)
        check(!button(ui("还原本轮…")).isEnabled)
        restore("edited.txt").doClick(0)
        restore("unrelated.txt").doClick(0)
        button("edited.txt").doClick(0)
    }
    check(restored == listOf("unrelated.txt") && outputs.single() == ("edited.txt" to deletion))

    // 先修改临时文件，随后由终端清理。历史中保留的是 update，且可能没有整轮补丁。
    val tmp = base.resolve("work/测试 Example.kt")
    val hunk = "@@ -1 +1 @@\n-old\n+new\n"
    val edit = ChangedFile(tmp.toString(), "update", LineChanges(1, 1), hunk)
    val history = summarizeChanges(listOf(edit), null, base).files
    val recorded = checkNotNull(restoreFromHistory(edit, base))
    val previous = ReviewDiff("history", recorded.text(), true, listOf(recorded))
    val loaded = entry.copy(id = previous.entryId, changedFiles = history)
    onEdt { card.update(loaded, previous, true) }
    onEdt {
        check(removedCount() == 1 && !restore("测试 Example.kt").isEnabled)
        button("测试 Example.kt").doClick(0)
    }
    check(outputs.last().second == recorded.text() && Files.notExists(tmp))
    Files.createDirectories(tmp.parent)
    Files.writeString(tmp, "new\n")
    val folderPath = tmp.parent.toString().replace('\\', '/')
    onEdt { card.refreshAffectedFiles(setOf(folderPath)) }
    onEdt { check(removedCount() == 0 && restore("测试 Example.kt").isEnabled && button(ui("还原本轮…")).isEnabled) }
    Files.delete(tmp)
    Files.delete(tmp.parent)
    onEdt { card.refreshAffectedFiles(setOf(folderPath)) }
    onEdt { check(removedCount() == 1 && !restore("测试 Example.kt").isEnabled) }
    Files.createDirectories(tmp.parent)
    Files.writeString(tmp, "new\n")
    onEdt { card.update(loaded, previous, false) }
    onEdt { card.update(loaded, previous, true) }
    onEdt { check(removedCount() == 0 && restore("测试 Example.kt").isEnabled) }
    Files.delete(tmp)
    onEdt { button("测试 Example.kt").doClick(0) }
    onEdt {
        check(removedCount() == 1 && !restore("测试 Example.kt").isEnabled && !button(ui("还原本轮…")).isEnabled)
        card.update(loaded, null, true, languageChanged = true)
    }
    onEdt { button("测试 Example.kt").doClick(0) }
    check(outputs.size == 4 && outputs.last().second == hunk)
    val multiple = summarizeChanges(listOf(edit, edit.copy(diff = "@@ -1 +1 @@\n-new\n+last\n")), null, base).files.single()
    check(historicalPatch(multiple, null, base)?.contains("+last") == true)
    onEdt { card.update(loaded.copy(changedFiles = listOf(edit.copy(diff = null))), null, true) }
    onEdt { button("测试 Example.kt").doClick(0) }
    onEdt {
        check(outputs.size == 4 && !restore("测试 Example.kt").isEnabled)
        check(controls(card).filterIsInstance<JLabel>().any { it.isVisible && it.text == ui("未记录此文件的历史补丁。") })
    }
    check(Files.notExists(tmp) && Files.notExists(base.resolve("edited.txt")))
    println("Removed files, isolated historical previews, transient files and per-file restore controls passed")
}

private fun checkFileRestore(directory: Path) {
    Files.createDirectory(directory)
    fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", directory.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        return output
    }
    git("init", "-q")
    git("config", "core.autocrlf", "false")
    git("config", "user.name", "Codex Workbench Test")
    git("config", "user.email", "test@example.invalid")
    val main = directory.resolve("两处 changes.txt")
    val side = directory.resolve("side.txt")
    val base = (1..60).joinToString("\n", postfix = "\n") { "line $it" }
    Files.writeString(main, base)
    Files.writeString(side, "original\n")
    git("add", ".")
    git("commit", "-qm", "baseline")
    Files.writeString(main, base.replace("line 8\n", "first edit\n").replace("line 49\n", "second edit\n"))
    Files.writeString(side, "separate working change\n")
    val patches = splitRestorePatch(git("diff"))
    val file = patches.single { it.path == main.fileName.toString() }
    check(file.canSelectHunks && file.hunks.size == 2) { file.path + ": " + file.hunks.size }
    val first = file.hunks.first()
    val (old, after) = first.preview()
    check(old.contains("line 8") && after.contains("first edit"))
    val history = checkNotNull(restoreFromHistory(ChangedFile(main.toString(), "update",
        diff = file.hunks.joinToString("") { it.text }), directory))
    check(history.path == file.path && history.hunks.size == 2)
    val steps = file.hunks.map { hunk ->
        checkNotNull(restoreFromHistory(ChangedFile(main.toString(), "update", diff = hunk.text), directory))
    }
    val merged = compareHistoricalEdits(directory, steps)
    check(merged.canSelectHunks && merged.hunks.size == 2) { merged.text().take(1600) }
    check(Files.readString(main).contains("first edit") && Files.readString(main).contains("second edit"))
    Files.writeString(main, Files.readString(main).replace("first edit", "user changed this hunk"))
    check(runCatching { applyReversePatch(directory, file.text(setOf(first.id))) }.isFailure)
    check(Files.readString(main).contains("user changed this hunk"))
    Files.writeString(main, Files.readString(main).replace("user changed this hunk", "first edit"))
    applyReversePatch(directory, merged.text(setOf(first.id)))
    check(Files.readString(main) == base.replace("line 49\n", "second edit\n"))
    check(Files.readString(side) == "separate working change\n")
    applyReversePatch(directory, file.text(setOf(file.hunks.last().id)))
    check(Files.readString(main) == base)
    check(Files.readString(side) == "separate working change\n")
    val added = directory.resolve("added.txt")
    Files.writeString(added, "new file\n")
    val addedPatch = git("diff", "HEAD", "--", "added.txt")
    check(addedPatch.isEmpty())
    git("add", "--intent-to-add", "added.txt")
    val add = splitRestorePatch(git("diff", "HEAD", "--", "added.txt")).single()
    check(!add.canSelectHunks && add.path == added.fileName.toString())
    val olderAdd = checkNotNull(restoreFromHistory(ChangedFile(added.toString(), "add", diff = "first version\nline two\n"), directory))
    Files.writeString(added, "second version\nline two\n")
    val update = checkNotNull(restoreFromHistory(ChangedFile(added.toString(), "update",
        diff = "@@ -1,2 +1,2 @@\n-first version\n+second version\n line two\n"), directory))
    val addedMerged = compareHistoricalEdits(directory, listOf(olderAdd, update))
    check(!addedMerged.canSelectHunks && Files.readString(added).contains("second version"))
    applyReversePatch(directory, addedMerged.text())
    check(!Files.exists(added) && Files.readString(side) == "separate working change\n")
    println("File and hunk restore preserves other changes and rejects stale hunks")
}

private suspend fun checkRealCodex(executable: Path, cwd: Path) = withTimeout(25_000) {
    val profile = cwd.resolve("isolated-codex-profile")
    Files.createDirectory(profile)
    CodexClient.connect(CodexClient.appServerCommand(executable), cwd,
        mapOf("CODEX_HOME" to profile.toString())).use { client ->
        check(client.request("account/read", json("refreshToken" to false)).has("requiresOpenaiAuth"))
        val params = TurnOptions(ChatMode.CHAT, AccessMode.READ_ONLY).threadParams(cwd.toString())
        params.addProperty("ephemeral", true)
        val started = client.request("thread/start", params)
        val thread = started.obj("thread")
        check(thread.str("id").isNotBlank())
        check(thread.flag("ephemeral"))
        val result = runCatching {
            client.request("turn/steer", json("threadId" to thread.str("id"), "expectedTurnId" to "missing",
                "input" to composeInput("not sent", emptyList())))
        }
        check(result.exceptionOrNull() is CodexRpcException)
    }
    println("Installed Codex app-server handshake, isolated thread and idle-steer rejection passed")
}
