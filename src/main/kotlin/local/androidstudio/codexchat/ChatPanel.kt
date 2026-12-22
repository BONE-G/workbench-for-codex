package local.androidstudio.codexchat

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.UISettings
import com.intellij.ide.ui.UISettingsListener
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vcs.FileStatusListener
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ActionEvent
import java.awt.event.HierarchyEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.Icon
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class CodexToolWindow : ToolWindowFactory, DumbAware {
    override fun init(toolWindow: ToolWindow) {
        fun updateTitle() {
            val title = ui(WORKBENCH_NAME)
            toolWindow.stripeTitle = title
            toolWindow.title = title
        }
        updateTitle()
        val app = ApplicationManager.getApplication()
        app.messageBus.connect(toolWindow.disposable)
            .subscribe(WorkbenchLanguageListener.TOPIC, WorkbenchLanguageListener { updateTitle() })

        val project = toolWindow.project
        if (project.isDefault || app.isHeadlessEnvironment) return
        val properties = PropertiesComponent.getInstance(project)
        val key = "local.codexChat.windowVisible"
        val state = WorkbenchWindowState(properties.getValue(key)?.toBooleanStrictOrNull()) {
            properties.setValue(key, it.toString())
        }
        val initiallyVisible = toolWindow.isVisible
        val connection = project.messageBus.connect(toolWindow.disposable)
        connection.subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
            override fun projectClosingBeforeSave(project: Project) {
                if (project === toolWindow.project) state.closing = true
            }
        })
        fun canUpdate() = !state.closing && !project.isDisposed && !toolWindow.isDisposed && toolWindow.isAvailable
        connection.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
            override fun stateChanged(toolWindowManager: ToolWindowManager) {
                if (canUpdate()) state.changed(toolWindow.isVisible)
            }
        })
        // 等 Studio 恢复布局后再补开窗口，避免重复创建面板或主动抢走编辑器焦点。
        ToolWindowManager.getInstance(project).invokeLater {
            if (!canUpdate()) return@invokeLater
            state.restore(initiallyVisible, toolWindow.isVisible) { visible ->
                if (visible) toolWindow.show() else toolWindow.hide()
            }
        }
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val session = project.getService(ChatSession::class.java)
        val panel = ChatPanel(project, session)
        session.view = panel
        // Studio 恢复布局时可能提前创建隐藏面板，只有实际显示才需要会话。
        panel.root.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && session.view === panel) {
                session.windowVisibilityChanged(panel.root.isShowing)
                if (panel.root.isShowing) panel.checkFirstRun()
            }
        }
        val content = ContentFactory.getInstance().createContent(panel.root, "", false)
        content.setPreferredFocusedComponent { panel.preferredFocus }
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }
}

internal class WorkbenchWindowState(private var saved: Boolean?, private val save: (Boolean) -> Unit) {
    private var ready = false
    var closing = false

    fun restore(initiallyVisible: Boolean, visible: Boolean, setVisible: (Boolean) -> Unit) {
        if (closing || ready) return
        // 首次升级沿用 IDE 记录的窗口状态，不根据是否有历史对话推断。
        val reopen = saved ?: (initiallyVisible || visible)
        if (reopen != visible) setVisible(reopen)
        ready = true
        changed(reopen)
    }

    fun changed(visible: Boolean) {
        // 忽略注册和退出时 IDE 临时隐藏窗口的事件。
        if (!ready || closing || visible == saved) return
        saved = visible
        save(visible)
    }
}

// EDT-only. A welcome-screen click during preload should open the picker once the catalog arrives.
internal class ModelMenuLoad {
    var active = false
        private set
    private var pending: (() -> Unit)? = null

    fun begin(onReady: (() -> Unit)? = null): Boolean {
        if (onReady != null) pending = onReady
        if (active) return false
        active = true
        return true
    }

    fun finish(ready: Boolean): (() -> Unit)? {
        val next = pending.takeIf { ready }
        pending = null
        active = false
        return next
    }
}

private data class ModelOption(val label: String, val id: String, val definition: JsonObject = JsonObject())
private data class ContextOption(val name: String, val attachment: Attachment)

internal fun loadTurnOptions(access: String?, read: (String) -> String?): TurnOptions {
    val mode = read("local.codexChat.mode")
    return TurnOptions(
        ChatMode.entries.firstOrNull { it.name == mode } ?: ChatMode.AGENT,
        AccessMode.entries.firstOrNull { it.name == access } ?: AccessMode.WORKSPACE,
        read("local.codexChat.model").orEmpty(),
        read("local.codexChat.effort").orEmpty(),
        read("local.codexChat.tier").orEmpty(),
    )
}

internal fun TurnOptions.forModel(definition: JsonObject): TurnOptions {
    if (definition.size() == 0) return this
    val efforts = definition.arr("supportedReasoningEfforts").objects()
    val supported = !definition.has("supportedReasoningEfforts") || efforts.any { it.str("reasoningEffort") == effort }
    val fast = fastTier(definition)
    val tier = when (serviceTier) {
        "", "default" -> serviceTier
        "priority", "fast", fast -> fast ?: "default"
        else -> "default"
    }
    return copy(effort = if (supported) effort else "", serviceTier = tier)
}

internal class ChatPanel(private val project: Project, private val session: ChatSession) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val localizedControls = mutableListOf<() -> Unit>()
    private val status = JBLabel()
    private val account = JBLabel()
    private val header = JBLabel().apply { putClientProperty("html.disable", true) }
    private val usage = JBLabel()
    private val cards = Transcript()
    private val transcript = JBScrollPane(cards).apply {
        border = JBUI.Borders.empty()
        viewport.background = chatBackground
    }
    private val cardViews = LinkedHashMap<String, JComponent>()
    private val questionJump = localizedButton("查看待答问题").apply {
        isVisible = false
        foreground = JBColor(0x6041B1, 0xBEAAFF)
        addActionListener {
            val pending = session.entries.firstNotNullOfOrNull { it.question } ?: return@addActionListener
            val card = cardViews["questions:${pending.itemId}"] ?: return@addActionListener
            card.scrollRectToVisible(java.awt.Rectangle(0, 0, card.width, minOf(card.height, transcript.viewport.height)))
        }
    }
    private var renderedEntries = emptyList<ChatEntry>()
    private var renderedReviews = emptyMap<String, ReviewDiff>()
    private var renderedBusy = false
    private var scrollPosted = false
    private val context = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(5), 0)).apply { background = chatSurface }
    private val attachmentScroll = ComposerAttachmentStrip(context).apply { isVisible = false }
    private val controls: ComposerControls
    private val approvalArea = JPanel(BorderLayout())
    private val queueArea = JPanel(BorderLayout())
    private val planArea = JPanel(BorderLayout())
    private val notice = ComposerNotice(session::refreshStatus, session::fork, ::openCodexSettings)
    private val attach = composerButton(AllIcons.General.Add).localize { toolTipText = ui("添加附件 · 可粘贴截图或拖入文件") }
    private val addCurrent = composerButton(AllIcons.Actions.ListFiles).localize { toolTipText = ui("添加当前编辑的文件") }
    private val sendIcon = IconLoader.getIcon("/icons/workbenchSend.svg", ChatPanel::class.java)
    private val send = composerButton(sendIcon, primary = true)
    private val stop = composerButton(AllIcons.Run.Stop).localize { toolTipText = ui("停止 Codex") }
    private val insert = composerButton().localize {
        text = ui("插入本轮")
        toolTipText = ui("插入当前 Codex 轮次 · Ctrl+Enter")
    }
    private val newChat = localizedButton("新任务", AllIcons.General.Add)
    private val history = localizedButton("历史", AllIcons.Vcs.History)
    private val modeButton = composerButton()
    private val accessButton = composerButton()
    private val modelButton = composerButton()
    private val fastButton = JBCheckBox().apply {
        isOpaque = false
        useWorkbenchFont()
    }.localize { text = ui("Fast 模式") }
    private val expandComposer = composerButton(AllIcons.General.ExpandComponent)
    private val optionStore = PropertiesComponent.getInstance(project)
    // 审批方式按项目保存在本机 IDE 中，别人的项目文件不能替用户开启完整访问。
    private val accessKey = "local.codexChat.access." + project.locationHash
    private var turnOptions = loadTurnOptions(PropertiesComponent.getInstance().getValue(accessKey), optionStore::getValue)
    private var availableModels = listOf(ModelOption(ui("默认模型"), ""))
    private var availableEfforts = listOf(ui("默认") to "")
    private var availableFast: String? = null
    private var shownThreadOptions = Triple("", "", "")
    private var contextPopup: JBPopup? = null
    private var mcpPopup: JBPopup? = null
    private var historyRequest: Job? = null
    private var pendingAttachmentImports = 0
    private val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    val composer = MessageComposer().apply {
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        useWorkbenchFont()
        border = JBUI.Borders.empty(8, 10, 4, 10)
    }.localize { accessibleContext.accessibleName = ui("Codex 消息") }
    private val screenshotAction = PasteScreenshotAction(clipboard) {
        importAttachments { listOf(saveClipboardImage(readClipboardImage(clipboard))) }
        composer.requestFocusInWindow()
    }
    private val composerScroll = JBScrollPane(composer).apply {
        name = "composerScroll"
        border = JBUI.Borders.empty()
        viewport.isOpaque = false
        isOpaque = false
    }
    private val attachments = LinkedHashMap<String, Attachment>()
    private val imageButtons = mutableMapOf<String, JButton>()
    private val thumbnailIO = Dispatchers.IO.limitedParallelism(2)
    private val suggestionModel = DefaultListModel<ContextOption>()
    private val suggestions = JBList(suggestionModel)
    private val suggestionArea = JBScrollPane(suggestions).apply {
        isVisible = false
        preferredSize = JBUI.size(340, 116)
    }
    private var suggestionJob: Job? = null
    private var suggestionStart = -1
    private var suggestionEnd = -1
    private var ctrlDown = false
    private var approvalKey = ""
    private var queueSignature = ""
    private var currentPlan = ""
    private var modelsVersion: List<JsonObject> = emptyList()
    private val modelLoad = ModelMenuLoad()
    private var codexProblem: String? = null
    private var firstRunCheck: Job? = null
    private var checkingBeforeSend = false
    private val renderTimer = Timer(65) { render() }.apply { isRepeats = false }
    private val waitTimer = Timer(1_000) { renderStatus() }
    private val pages = CardLayout()
    // UISettings notifies listeners in the Swing component tree without a message-bus subscription.
    val root: JPanel = object : JPanel(pages), UISettingsListener {
        override fun uiSettingsChanged(uiSettings: UISettings) {
            if (scope.isActive) refreshFonts()
        }
    }.apply { background = chatBackground }
    private val historyPage = TaskHistoryPanel(project.name, ::showChat, ::showHistory) { id, name ->
        showChat()
        session.resume(id, name)
    }
    val preferredFocus: JComponent get() = if (historyPage.isVisible) historyPage.search else composer
    private val openSetup = localizedButton("配置 Codex CLI", AllIcons.General.Settings).apply {
        addActionListener { openCodexSettings() }
    }
    private val loginFirst = localizedButton("使用 ChatGPT 登录…").apply {
        isVisible = false
        addActionListener { signIn() }
    }
    private val chooseFirstModel = localizedButton("选择模型和推理强度", AllIcons.General.ArrowDown).apply {
        addActionListener { withModels { showModelMenu(this) } }
    }
    private val emptyTaskActions = object : JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(3))) {
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        border = JBUI.Borders.empty(8, 1)
        add(chooseFirstModel)
        add(openSetup)
        add(loginFirst)
        add(localizedButton("修改当前文件", AllIcons.Actions.Execute).apply {
            addActionListener {
                val file = currentAttachment(project)
                if (file == null) status.text = ui("可先打开要修改的文件，或直接描述任务")
                prepare("", file, ChatMode.AGENT)
            }
        })
        add(localizedButton("制定计划", AllIcons.Actions.ListFiles).apply {
            addActionListener { prepare("", preferredMode = ChatMode.PLAN) }
        })
        add(localizedButton("解释当前文件", AllIcons.Actions.ListFiles).apply {
            addActionListener {
                val file = currentAttachment(project)
                if (file == null) status.text = ui("请先在编辑器打开文件")
                else prepare(ui("解释当前文件的用途和主要调用关系。"), file, ChatMode.CHAT)
            }
        })
        add(localizedButton("审阅 Git 改动", AllIcons.Actions.Diff).apply { addActionListener { session.review(turnOptions) } })
        components.filterIsInstance<JButton>().forEach { it.horizontalAlignment = JButton.LEADING }
    }

    init {
        val more = chatButton(icon = AllIcons.Actions.More).localize { toolTipText = ui("任务操作") }.also { button ->
            button.addActionListener { chatMenu(button) }
        }
        header.useWorkbenchFont(WorkbenchFontStyle.BOLD)
        val toolbar = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLine(chatOutline, 0, 0, 1, 0), JBUI.Borders.empty(6, 11, 6, 6))
            add(JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(header)
                add(account)
            }, BorderLayout.CENTER)
            add(row(newChat, history, more), BorderLayout.EAST)
        }
        val actions = ComposerActions(listOf(attach, addCurrent, fastButton, accessButton), insert, stop, send)
        val options = ComposerActions(listOf(modeButton, modelButton))
        val frame = ChatSurface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6, 5, 4, 5)
            add(notice)
            add(attachmentScroll)
            add(suggestionArea)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(composerScroll, BorderLayout.CENTER)
                add(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(expandComposer, BorderLayout.NORTH)
                }, BorderLayout.EAST)
            })
            add(actions)
            components.filterIsInstance<JComponent>().forEach { it.alignmentX = Component.LEFT_ALIGNMENT }
        }
        controls = ComposerControls(frame, actions, options).apply {
            val feedback = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(5, 3, 2, 3)
                add(questionJump, BorderLayout.WEST)
                add(status, BorderLayout.CENTER)
                add(usage, BorderLayout.EAST)
            }
            add(queueArea)
            add(approvalArea)
            add(planArea)
            add(frame)
            modelButton.horizontalAlignment = JButton.LEADING
            add(options)
            add(feedback)
            components.filterIsInstance<JComponent>().forEach { it.alignmentX = Component.LEFT_ALIGNMENT }
        }
        root.add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(toolbar, BorderLayout.NORTH)
            add(transcript, BorderLayout.CENTER)
            add(controls, BorderLayout.SOUTH)
        }, "chat")
        root.add(historyPage, "history")
        cards.add(emptyTaskActions)
        val addFiles: (List<java.io.File>) -> Unit = { files ->
            importAttachments {
                val local = LocalFileSystem.getInstance()
                files.distinct().take(ATTACHMENT_LIMIT + 1).mapNotNull {
                    local.refreshAndFindFileByIoFile(it)?.let { file -> attachFile(project, file) }
                }
            }
        }
        val addImage: (java.awt.Image) -> Unit = { image -> importAttachments { listOf(saveClipboardImage(image)) } }
        composer.transferHandler = MediaTransferHandler(composer.transferHandler, addFiles, addImage)
        frame.transferHandler = MediaTransferHandler(null, addFiles, addImage)
        screenshotAction.registerCustomShortcutSet(CommonShortcuts.getPaste(), composer, this)
        for (label in listOf(account, status, usage)) {
            label.foreground = UIUtil.getContextHelpForeground()
            label.useWorkbenchFont(WorkbenchFontStyle.SMALL)
        }
        newChat.addActionListener { session.newChat(); composer.requestFocusInWindow() }
        history.addActionListener { showHistory() }
        expandComposer.localize { toolTipText = if (composer.rows == 9) ui("收起输入框") else ui("展开输入框") }
        expandComposer.addActionListener {
            val expanding = composer.rows == 3
            composer.rows = if (expanding) 9 else 3
            expandComposer.icon = if (expanding) AllIcons.General.CollapseComponent else AllIcons.General.ExpandComponent
            expandComposer.toolTipText = if (expanding) ui("收起输入框") else ui("展开输入框")
            expandComposer.accessibleContext.accessibleName = expandComposer.toolTipText
            controls.refreshFrameLayout()
            composer.requestFocusInWindow()
        }
        attach.addActionListener { showContextPicker() }
        addCurrent.addActionListener {
            val item = currentAttachment(project)
            if (item == null) status.text = ui("当前没有可添加的文件") else addAttachment(item)
            composer.requestFocusInWindow()
        }
        send.addActionListener {
            if (showStopAsPrimary) session.stop()
            else submit(ctrlDown || (it.modifiers and ActionEvent.CTRL_MASK) != 0)
        }
        stop.addActionListener { session.stop() }
        insert.addActionListener { submit(true) }
        setupOptions()
        setupComposer()
        setupSuggestions()
        FileStatusManager.getInstance(project).addFileStatusListener(object : FileStatusListener {
            override fun fileStatusesChanged() { scope.launch {
                if (attachments.isNotEmpty()) renderAttachments()
                contextPopup?.content?.repaint()
            } }
            override fun fileStatusChanged(virtualFile: com.intellij.openapi.vfs.VirtualFile) {
                scope.launch {
                    if (attachments.values.any { it.file == virtualFile }) renderAttachments()
                    contextPopup?.content?.repaint()
                }
            }
        }, this)
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val paths = HashSet<String>()
                for (event in events) when (event) {
                    is VFileDeleteEvent, is VFileCreateEvent -> paths.add(event.path)
                    is VFileMoveEvent -> {
                        paths.add(event.oldPath)
                        paths.add(event.newPath)
                    }
                    is VFilePropertyChangeEvent -> if (event.isRename) {
                        paths.add(event.oldPath)
                        paths.add(event.newPath)
                    }
                }
                if (paths.isNotEmpty()) scope.launch {
                    for (card in cardViews.values) if (card is ChangedFilesCard) card.refreshAffectedFiles(paths)
                }
            }
        })
        connection.subscribe(WorkbenchLanguageListener.TOPIC, WorkbenchLanguageListener { refreshLanguage() })
        connection.subscribe(PredictionSettingsListener.TOPIC, PredictionSettingsListener { composer.dismissSuggestion() })
        connection.subscribe(WorkbenchFontListener.TOPIC, WorkbenchFontListener { refreshFonts() })
        render()
    }

    private fun <T : JComponent> T.localize(update: T.() -> Unit): T = apply {
        val refresh = {
            update()
            toolTipText?.let { accessibleContext?.accessibleName = it }
            Unit
        }
        localizedControls.add(refresh)
        refresh()
    }

    private fun localizedButton(key: String, icon: Icon? = null) = chatButton(icon = icon).localize { text = ui(key) }

    private fun refreshFonts() {
        val font = workbenchFont()
        if (composer.font == font) return
        refreshWorkbenchFonts(root, font)
        queueSignature = ""
        renderQueue(languageChanged = false)
        refreshTranscript()
        root.revalidate()
        root.repaint()
    }

    private fun refreshLanguage() {
        composer.dismissSuggestion()
        localizedControls.forEach { it() }
        contextPopup?.cancel()
        historyPage.refreshLanguage()
        mcpPopup?.cancel()
        suggestionJob?.cancel()
        hideSuggestions()
        renderAttachments()
        render(languageChanged = true)
        root.revalidate()
        root.repaint()
    }

    fun scheduleRender(updateControls: Boolean = false) {
        if (updateControls && SwingUtilities.isEventDispatchThread()) renderControls()
        if (!renderTimer.isRunning) renderTimer.start()
    }

    fun prepare(text: String, attachment: Attachment? = null, preferredMode: ChatMode? = null) {
        showChat()
        if (text.isNotBlank()) {
            if (composer.text.isBlank()) composer.text = text else composer.append("\n\n$text")
        }
        preferredMode?.let(::selectMode)
        attachment?.let(::addAttachment)
        composer.requestFocusInWindow()
    }

    fun offerNextMessage(exchange: CompletedExchange, model: String) {
        if (historyPage.isVisible || attachments.isNotEmpty() || pendingAttachmentImports > 0 ||
            suggestionArea.isVisible || contextPopup != null) return
        composer.offerSuggestion(scope, PredictionMode.read(), exchange) { session.predictNextMessage(exchange, model) }
    }

    private fun setupComposer() {
        bind(KeyEvent.VK_ENTER, 0, "send") {
            if (suggestionArea.isVisible && suggestions.selectedIndex >= 0) chooseSuggestion() else submit(false)
        }
        bind(KeyEvent.VK_ENTER, KeyEvent.CTRL_DOWN_MASK, "steer") { submit(true) }
        bind(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK, "newline") { composer.replaceSelection("\n") }
        bind(KeyEvent.VK_ESCAPE, 0, "hideSuggestions") {
            hideSuggestions()
            composer.dismissSuggestion()
        }
        bind(KeyEvent.VK_DOWN, 0, "nextSuggestion") {
            if (suggestionArea.isVisible) selectSuggestion(1) else moveCaret("caret-down")
        }
        bind(KeyEvent.VK_UP, 0, "previousSuggestion") {
            if (suggestionArea.isVisible) selectSuggestion(-1) else moveCaret("caret-up")
        }
        composer.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_CONTROL) { ctrlDown = true; updateSendButton() }
            }
            override fun keyReleased(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_CONTROL) { ctrlDown = false; updateSendButton() }
            }
        })
        composer.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusLost(e: java.awt.event.FocusEvent) {
                ctrlDown = false
                updateSendButton()
            }
        })
        composer.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = draftChanged()
            override fun removeUpdate(e: DocumentEvent) = draftChanged()
            override fun changedUpdate(e: DocumentEvent) = draftChanged()

            private fun draftChanged() {
                updateSendButton()
                requestContextSearch()
            }
        })
    }

    private fun bind(key: Int, modifiers: Int, name: String, handler: () -> Unit) {
        composer.inputMap.put(KeyStroke.getKeyStroke(key, modifiers), name)
        composer.actionMap.put(name, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = handler()
        })
    }

    private fun moveCaret(action: String) {
        composer.actionMap.get(action)?.actionPerformed(ActionEvent(composer, ActionEvent.ACTION_PERFORMED, action))
    }

    private fun setupSuggestions() {
        suggestions.selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
        suggestions.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                val row = super.getListCellRendererComponent(list, value, index, selected, focus) as javax.swing.JLabel
                val option = value as? ContextOption ?: return row
                val mark = gitMark(project, option.attachment.file)
                row.text = if (mark == null) option.name else "[${mark.label}]  ${option.name}"
                if (!selected && mark != null) row.foreground = gitColor(mark)
                return row
            }
        }
        suggestions.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) chooseSuggestion() }
        })
    }

    private fun requestContextSearch() {
        suggestionJob?.cancel()
        suggestionJob = scope.launch {
            delay(70) // 等待文本控件更新光标，并合并同一次快速输入。
            if (!composer.hasFocus()) { hideSuggestions(); return@launch }
            val text = composer.text
            val cursor = composer.caretPosition.coerceAtMost(text.length)
            val token = MENTION.find(text.substring(0, cursor))
            if (token == null) { hideSuggestions(); return@launch }
            val query = token.groupValues[1]
            val current = currentAttachment(project)
            val selection = currentAttachment(project, true)?.takeIf { it.lines != null }
            val rows = mutableListOf<ContextOption>()
            if (query.isBlank() || "current".startsWith(query, true) || "当前文件".startsWith(query)) {
                current?.let { rows.add(ContextOption(ui("当前文件  {0}", it.label), it)) }
                selection?.let { rows.add(ContextOption(ui("当前选区  {0}:{1}", it.label, it.lines), it)) }
            }
            if (!query.equals("current", true) && query != "当前文件") {
                val found = runCatching { readAction { findFiles(project, query) } }.getOrDefault(emptyList())
                for (file in found) {
                    val candidate = attachFile(project, file) ?: continue
                    if (rows.none { it.attachment.key == candidate.key }) rows.add(ContextOption(candidate.label, candidate))
                }
            }
            if (composer.text != text || cursor != composer.caretPosition || rows.isEmpty()) {
                hideSuggestions()
                return@launch
            }
            suggestionStart = token.range.first
            suggestionEnd = cursor
            suggestionModel.clear()
            rows.forEach(suggestionModel::addElement)
            suggestions.selectedIndex = 0
            if (!suggestionArea.isVisible) {
                suggestionArea.isVisible = true
                controls.refreshFrameLayout()
            }
        }
    }

    private fun selectSuggestion(step: Int) {
        if (suggestionModel.isEmpty) return
        suggestions.selectedIndex = (suggestions.selectedIndex + step).coerceIn(0, suggestionModel.size() - 1)
        suggestions.ensureIndexIsVisible(suggestions.selectedIndex)
    }

    private fun chooseSuggestion() {
        val next = suggestions.selectedValue?.attachment ?: return
        if (suggestionStart in 0 until suggestionEnd && suggestionEnd <= composer.document.length) {
            composer.replaceRange("", suggestionStart, suggestionEnd)
        }
        hideSuggestions()
        addAttachment(next)
        composer.requestFocusInWindow()
    }

    private fun hideSuggestions() {
        if (suggestionArea.isVisible) {
            suggestionArea.isVisible = false
            controls.refreshFrameLayout()
        }
        suggestionStart = -1
        suggestionEnd = -1
    }

    private fun showContextPicker(skills: Boolean = false) {
        hideSuggestions()
        contextPopup?.cancel()
        val width = (root.width - JBUI.scale(22)).coerceIn(JBUI.scale(230), JBUI.scale(384))
        val height = (root.height - JBUI.scale(124)).coerceIn(JBUI.scale(250), JBUI.scale(422))
        contextPopup = AttachmentPicker(project, session, attach, width, height, screenshotAction.paste) { item ->
            addAttachment(item)
            SwingUtilities.invokeLater { composer.requestFocusInWindow() }
        }.show(skills) { contextPopup = null }
    }

    private fun addAttachment(item: Attachment) {
        addAttachments(listOf(item))
    }

    private fun addAttachments(items: List<Attachment>) {
        if (items.isNotEmpty()) composer.dismissSuggestion()
        var reachedLimit = false
        for (item in items) {
            if (attachments.size >= ATTACHMENT_LIMIT && !attachments.containsKey(item.key)) {
                discardClipboardCopy(item)
                reachedLimit = true
            } else {
                attachments[item.key] = item
                imageButtons.remove(item.key)
            }
        }
        renderAttachments()
        if (items.any { it.audio } && session.modelCatalog.isEmpty() && canConnectCodex(project)) {
            withModels { updateOptionLabels() }
        }
        if (reachedLimit) status.text = ui("每条消息最多添加 40 个附件")
    }

    private fun importAttachments(load: () -> List<Attachment>) {
        pendingAttachmentImports++
        renderControls()
        scope.launch {
            var imported = emptyList<Attachment>()
            var feedback: String? = null
            var loaded = false
            try {
                withContext(Dispatchers.IO) { imported = load() }
                loaded = true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                feedback = ui("无法添加附件。 {0}", errorText(error))
            } finally {
                if (!loaded) imported.forEach(::discardClipboardCopy)
                pendingAttachmentImports--
                if (scope.isActive) renderControls()
            }
            if (feedback != null) status.text = feedback
            else if (imported.isEmpty()) status.text = ui("未找到可添加的本地文件")
            else addAttachments(imported)
        }
    }

    private fun imageButton(item: Attachment, caption: String, details: String): JButton {
        // Git 状态和语言切换都会重建附件栏，同一张草稿图片只解码一次。
        val button = imageButtons.getOrPut(item.key) {
            val preview = chatButton(icon = AttachmentThumbnail()).apply {
                addActionListener { openWorkbenchAttachment(project, item) }
            }
            scope.launch {
                val pixels = withContext(thumbnailIO) { readAttachmentThumbnail(item.path) }
                if (imageButtons[item.key] !== preview) return@launch
                if (pixels != null) preview.icon = AttachmentThumbnail(pixels)
                else {
                    preview.icon = AllIcons.FileTypes.Image
                    preview.text = if (item.clipboardCopy) ui("剪贴板图片") else caption
                    controls.refreshFrameLayout()
                }
            }
            preview
        }
        if (button.icon !is AttachmentThumbnail) button.text = caption
        button.toolTipText = ui("查看原图 · {0}", details)
        button.accessibleContext.accessibleName = button.toolTipText
        return button
    }

    private fun renderAttachments() {
        imageButtons.keys.retainAll(attachments.keys)
        context.removeAll()
        for (item in attachments.values) {
            val mark = gitMark(project, item.file)
            val chip = ChatSurface(chatSelection, outlined = false).apply {
                layout = BorderLayout(if (item.image) 0 else JBUI.scale(5), 0)
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(0, if (item.image && mark == null) 1 else 7, 0, 1)
                val filename = buildString {
                    append(if (item.clipboardCopy) ui("剪贴板图片") else item.label.replace('\\', '/').substringAfterLast('/'))
                    item.lines?.let { append(':').append(it) }
                }
                val caption = if (filename.length > 34) filename.take(31) + "…" else filename
                val title = if (item.clipboardCopy) filename else item.label
                val details = listOfNotNull(title, mark?.detail, item.lines).joinToString(" · ")
                val remove = chatButton(icon = AllIcons.General.Close, hint = ui("移除 {0}", filename)).apply {
                    addActionListener { attachments.remove(item.key)?.let(::discardClipboardCopy); renderAttachments() }
                }
                val label = when {
                    item.image -> ImageAttachmentChip(imageButton(item, caption, details), remove)
                    item.path.isNotBlank() -> chatButton(caption, if (item.audio) AllIcons.Actions.ListFiles else null, details).apply {
                        if (!item.audio) border = JBUI.Borders.empty(2, 3)
                        addActionListener { openWorkbenchAttachment(project, item) }
                    }
                    else -> JBLabel(caption).apply {
                        useWorkbenchFont()
                        toolTipText = details
                    }
                }
                if (mark != null) add(JBLabel(mark.label).apply {
                    foreground = gitColor(mark)
                    font = JBUI.Fonts.smallFont().deriveFont(java.awt.Font.BOLD)
                    toolTipText = mark.detail
                }, BorderLayout.WEST)
                add(label, BorderLayout.CENTER)
                if (!item.image) add(remove, BorderLayout.EAST)
            }
            context.add(chip)
        }
        attachmentScroll.isVisible = attachments.isNotEmpty()
        context.revalidate()
        context.repaint()
        updateSendButton()
        controls.refreshFrameLayout()
    }

    private fun setupOptions() {
        for (button in listOf(modeButton, accessButton, modelButton)) button.horizontalTextPosition = SwingConstants.LEFT
        modeButton.addActionListener {
            val menu = JPopupMenu()
            choices(menu, ChatMode.entries.map { it.toString() to it }, turnOptions.mode) {
                optionStore.setValue("local.codexChat.mode", it.name, ChatMode.AGENT.name)
                selectMode(it)
            }
            showAbove(menu, modeButton)
        }
        accessButton.addActionListener {
            val menu = JPopupMenu()
            choices(menu, AccessMode.entries.map { it.toString() to it }, turnOptions.access) { selected ->
                if (selected == AccessMode.FULL_ACCESS && turnOptions.access != AccessMode.FULL_ACCESS &&
                    Messages.showYesNoDialog(project, ui("完整访问允许 Codex 使用当前 Windows 用户权限运行。启用后会为此项目记住该选择，重启后仍有效。是否启用？"),
                        ui("Codex 完整访问"), ui("启用"), ui("取消"), Messages.getQuestionIcon()) != Messages.YES) return@choices
                PropertiesComponent.getInstance().setValue(accessKey, selected.name, AccessMode.WORKSPACE.name)
                turnOptions = turnOptions.copy(access = selected)
                updateOptionLabels()
            }
            showAbove(menu, accessButton)
        }
        modelButton.addActionListener { withModels { showModelMenu(modelButton) } }
        fastButton.addActionListener {
            val enable = fastButton.isSelected
            withModels {
                val tier = availableFast ?: return@withModels
                turnOptions = turnOptions.copy(serviceTier = if (enable) tier else "default")
                optionStore.setValue("local.codexChat.tier", turnOptions.serviceTier, "")
                updateOptionLabels()
            }
        }
        updateOptionLabels()
    }

    private fun showModelMenu(anchor: JButton) {
        val menu = JPopupMenu()
        val modelOption = currentModel()
        menu.add(JMenuItem(ui("模型")).apply { isEnabled = false })
        choices(menu, availableModels.map { it.label to it.id }, turnOptions.model) {
            optionStore.setValue("local.codexChat.model", it, "")
            turnOptions = turnOptions.copy(model = it)
            updateModelSettings()
        }
        menu.addSeparator()
        menu.add(JMenuItem(ui("推理强度")).apply { isEnabled = false })
        val inherited = defaultEffort(modelOption)
        val efforts = listOf(ui("默认（{0}）", effortLabel(inherited)) to "") + availableEfforts.drop(1)
        choices(menu, efforts, turnOptions.effort) {
            optionStore.setValue("local.codexChat.effort", it, "")
            turnOptions = turnOptions.copy(effort = it)
            updateOptionLabels()
        }
        menu.addSeparator()
        menu.add(JMenuItem(ui("刷新模型列表")).apply {
            addActionListener { withModels(refresh = true) { showModelMenu(anchor) } }
        })
        if (!anchor.isShowing) return
        if (anchor === modelButton) showAbove(menu, anchor) else menu.show(anchor, 0, anchor.height)
    }

    internal fun checkFirstRun(refresh: Boolean = false) {
        firstRunCheck?.cancel()
        if (session.busy) return
        firstRunCheck = scope.launch {
            val location = withContext(Dispatchers.IO) { codexLocation() }
            setCodexProblem(location.problem)
            if (location.path != null && canConnectCodex(project) &&
                (refresh || !session.hasThread && session.modelCatalog.isEmpty())) {
                withModels(refresh = refresh, promptForConsent = false)
            }
        }
    }

    private fun setCodexProblem(key: String?) {
        codexProblem = key
        renderStatus()
    }

    private fun openCodexSettings() {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, CodexSettingsPage::class.java)
        checkFirstRun(refresh = true)
    }

    private fun withModels(refresh: Boolean = false, promptForConsent: Boolean = true, ready: (() -> Unit)? = null) {
        if (!modelLoad.active && !refresh && session.modelCatalog.isNotEmpty() && codexProblem == null) {
            if (modelsVersion != session.modelCatalog) render()
            ready?.invoke()
            return
        }
        if (!modelLoad.begin(ready)) return
        fastButton.isEnabled = false
        renderStatus()
        scope.launch {
            var modelsAvailable = false
            try {
                val location = withContext(Dispatchers.IO) { codexLocation() }
                setCodexProblem(location.problem)
                if (location.path == null) {
                    if (promptForConsent && root.isShowing) {
                        val next = Messages.showDialog(project, ui(location.problem ?: MISSING_CODEX),
                            ui("配置 Codex CLI"), arrayOf(ui("打开设置"), ui("安装 CLI 指南"), ui("取消")),
                            0, Messages.getWarningIcon())
                        if (next == 0) openCodexSettings()
                        if (next == 1) BrowserUtil.browse("https://developers.openai.com/codex/cli")
                    }
                    return@launch
                }
                if (promptForConsent && !confirmCodexData(project)) return@launch
                if (!canConnectCodex(project) || !promptForConsent && !root.isShowing) return@launch
                session.ensureModels(refresh)
                modelsAvailable = session.modelCatalog.isNotEmpty()
                if (!modelsAvailable) status.text = ui("无法读取模型列表，请重试。")
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (error is CodexUnavailable) setCodexProblem(error.messageKey) else status.text = errorText(error)
            } finally {
                val next = modelLoad.finish(modelsAvailable && root.isShowing)
                updateOptionLabels()
                if (status.text == ui("正在读取模型列表…")) renderStatus()
                if (modelsAvailable && root.isShowing) {
                    render()
                    next?.invoke()
                }
            }
        }
    }

    private fun <T> choices(menu: JPopupMenu, entries: List<Pair<String, T>>, selected: T, choose: (T) -> Unit) {
        val group = ButtonGroup()
        for ((label, value) in entries) {
            val item = JRadioButtonMenuItem(label, value == selected).apply {
                putClientProperty("html.disable", true)
                addActionListener { choose(value) }
            }
            group.add(item)
            menu.add(item)
        }
    }

    private fun showAbove(menu: JPopupMenu, button: JButton) {
        menu.show(button, 0, -menu.preferredSize.height)
    }

    private fun selectMode(value: ChatMode) {
        turnOptions = turnOptions.copy(mode = value)
        updateOptionLabels()
    }

    private fun updateOptionLabels() {
        modeButton.text = turnOptions.mode.toString()
        modeButton.icon = AllIcons.General.ArrowDown
        modeButton.toolTipText = ui("任务模式")
        composer.placeholder = when (turnOptions.mode) {
            ChatMode.AGENT -> ui("描述要修改或实现的内容，输入 @ 引用文件")
            ChatMode.PLAN -> ui("描述目标和约束，输入 @ 补充上下文")
            ChatMode.CHAT -> ui("提问或请 Codex 解释代码，输入 @ 引用文件")
        }
        accessButton.isEnabled = turnOptions.mode == ChatMode.AGENT
        accessButton.text = if (accessButton.isEnabled) turnOptions.access.toString() else ui("只读")
        accessButton.icon = if (accessButton.isEnabled) AllIcons.General.ArrowDown else null
        accessButton.toolTipText = when (turnOptions.effectiveAccess) {
            AccessMode.WORKSPACE -> ui("工作区权限，需要时在输入框上方确认审批")
            AccessMode.AUTO_REVIEW -> ui("由 Codex 审核权限请求，在任务中显示结果")
            AccessMode.READ_ONLY -> ui("只读沙箱")
            AccessMode.FULL_ACCESS -> ui("完整访问")
        }
        val model = currentModel()
        val effort = effortLabel(turnOptions.effort.ifBlank { defaultEffort(model) })
        modelButton.text = "${model.label} · $effort"
        modelButton.icon = AllIcons.General.ArrowDown
        modelButton.toolTipText = ui("模型 {0} · 推理强度 {1}", model.label, effort)
        val inheritedTier = if (model.id == session.modelDefault || session.modelDefault.isBlank())
            session.tierDefault.ifBlank { model.definition.str("defaultServiceTier") } else model.definition.str("defaultServiceTier")
        fastButton.isEnabled = !modelLoad.active && (availableFast != null || modelsVersion.isEmpty())
        fastButton.isSelected = if (modelsVersion.isEmpty()) turnOptions.serviceTier in setOf("fast", "priority")
            else availableFast != null && turnOptions.serviceTier.ifBlank { inheritedTier } == availableFast
        fastButton.toolTipText = if (fastButton.isEnabled) ui("为下一轮启用 Fast 模式，可能增加额度消耗")
            else ui("当前模型未提供 Fast 模式")
    }

    private fun currentModel(id: String = turnOptions.model.ifBlank { session.modelDefault }): ModelOption {
        return availableModels.firstOrNull { it.id == id && id.isNotBlank() }
            ?: if (id.isNotBlank()) ModelOption(id, id) else
                availableModels.firstOrNull { it.definition.flag("isDefault") && it.id.isNotBlank() } ?: availableModels.first()
    }

    private fun defaultEffort(model: ModelOption): String =
        if (model.id == session.modelDefault || session.modelDefault.isBlank() && turnOptions.model.isBlank())
            session.effortDefault.ifBlank { model.definition.str("defaultReasoningEffort") }
        else model.definition.str("defaultReasoningEffort")

    private fun submit(steer: Boolean, executableChecked: Boolean = false) {
        // 快捷键也必须在改动草稿、移除附件之前检查当前对话能否写入。
        if (!session.canSendToThread || session.revertingPatch || pendingAttachmentImports > 0) return
        var prompt = composer.text.trim()
        if (prompt.isBlank() && attachments.isEmpty()) return
        if (COMMANDS.contains(prompt)) {
            executeCommand(prompt)
            return
        }
        if (prompt.startsWith("/plan ")) {
            selectMode(ChatMode.PLAN)
            prompt = prompt.removePrefix("/plan ").trimStart()
        }
        if (CURRENT_TOKEN.containsMatchIn(prompt)) currentAttachment(project)?.let {
            addAttachment(it)
            prompt = CURRENT_TOKEN.replace(prompt, "").trim()
        }
        if (steer && session.running && !session.canSteer) {
            status.text = ui("当前操作只支持排队，草稿已保留")
            return
        }
        val modelId = if (steer && session.running) session.activeModel else currentModel().id
        if (attachments.values.any { it.audio } && session.modelCatalog.isEmpty()) {
            withModels { status.text = ui("已读取模型列表，请确认后发送。") }
            return
        }
        if (attachments.values.any { it.audio } && !session.modelAcceptsAudio(modelId)) {
            status.text = ui("当前模型不支持音频，请切换模型后发送。")
            return
        }
        if (containsLikelyCredential(prompt) || attachments.values.any {
                isSensitiveCodexPath(it.path) || containsLikelyCredential(it.selection.orEmpty())
            }) {
            status.text = ui("检测到可能的凭据。请移除敏感内容后再发送，草稿已保留。")
            return
        }
        if (!session.connected && !executableChecked) {
            if (checkingBeforeSend) return
            val originalText = composer.text
            val originalAttachments = attachments.toMap()
            checkingBeforeSend = true
            scope.launch {
                try {
                    val location = withContext(Dispatchers.IO) { codexLocation() }
                    setCodexProblem(location.problem)
                    if (location.path != null && composer.text == originalText && attachments == originalAttachments) {
                        submit(steer, executableChecked = true)
                    }
                } finally {
                    checkingBeforeSend = false
                }
            }
            return
        }
        if (!confirmCodexData(project)) return
        // 已提交的图片仍供排队、失败恢复和历史查看使用。
        val currentAttachments = attachments.values.map { if (it.clipboardCopy) it.copy(clipboardCopy = false) else it }
        val draft = Submission(prompt, composeInput(prompt, currentAttachments, session.cwd), turnOptions, currentAttachments)
        composer.text = ""
        suggestions.clearSelection()
        hideSuggestions()
        attachments.clear()
        renderAttachments()
        session.submit(draft, steer)
        renderMessages(languageChanged = false)
        renderStatus()
    }

    private fun executeCommand(command: String) {
        if (session.busy && command in setOf("/new", "/review", "/compact", "/fork")) {
            status.text = ui("请等待本轮结束")
            return
        }
        composer.text = ""
        when (command) {
            "/new" -> session.newChat()
            "/review" -> session.review(turnOptions)
            "/compact" -> session.compact(turnOptions)
            "/fork" -> session.fork()
            "/plan" -> selectMode(ChatMode.PLAN)
            "/skills" -> showContextPicker(skills = true)
            "/mcp" -> showMcp()
        }
    }

    private fun showHistory() {
        if (session.busy || session.queued.isNotEmpty() || !confirmCodexData(project)) return
        // 只切换当前项目工作台里的页面，不让 IDE 按全局焦点决定历史窗口的位置。
        composer.dismissSuggestion()
        val opening = !historyPage.isVisible
        pages.show(root, "history")
        historyPage.startLoading(opening)
        historyRequest?.cancel()
        historyRequest = scope.launch {
            try {
                val threads = session.history()
                if (isActive) historyPage.display(threads)
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (isActive) historyPage.showError(errorText(error))
            }
        }
    }

    private fun showChat() {
        if (!historyPage.isVisible) return
        historyRequest?.cancel()
        pages.show(root, "chat")
        composer.requestFocusInWindow()
    }

    private fun showMcp() {
        if (mcpPopup?.isVisible == true) return
        if (!confirmCodexData(project)) return
        val details = JBTextArea(ui("正在读取 MCP 服务器状态…")).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            border = JBUI.Borders.empty(10, 12)
        }
        val scroll = JBScrollPane(details).apply {
            preferredSize = JBUI.size(420, 160)
        }
        val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(scroll, details)
            .setTitle("Codex MCP")
            .setRequestFocus(true)
            .setResizable(true)
            .createPopup()
        mcpPopup = popup
        popup.showInFocusCenter()

        scope.launch {
            val text = try {
                session.mcpServers().joinToString("\n") { server ->
                    val count = server.obj("tools").size()
                    val auth = when (val status = server.str("authStatus")) {
                        "unsupported" -> ui("不支持登录认证")
                        "bearerToken" -> ui("令牌认证")
                        "oAuth" -> "OAuth"
                        "notLoggedIn" -> ui("未登录")
                        else -> status.ifBlank { ui("未知") }
                    }
                    ui("{0}  ·  {1} 个工具  ·  {2}", server.str("name"), count, auth)
                }.ifBlank { ui("Codex 当前没有配置 MCP 服务器。") }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                ui("无法读取 MCP 服务器状态。 {0}", errorText(error))
            }
            if (!popup.isVisible) return@launch
            details.text = text
            details.caretPosition = 0
        }
    }

    private fun signIn() {
        scope.launch {
            val location = withContext(Dispatchers.IO) { codexLocation() }
            setCodexProblem(location.problem)
            if (location.path == null) return@launch
            if (confirmCodexData(project)) session.signIn { url -> if (safeWebUrl(url)) BrowserUtil.browse(url) }
        }
    }

    private fun chatMenu(anchor: JButton) = menu(anchor,
        ui("重命名任务…") to {
            Messages.showInputDialog(project, ui("输入任务名称"), ui("重命名任务"), null, session.title, null)?.let(session::rename)
        },
        ui("从此任务建立分支") to session::fork,
        ui("归档任务") to session::archive,
        ui("审阅工作区改动") to { session.review(turnOptions) },
        ui("压缩上下文") to { session.compact(turnOptions) },
        ui("刷新任务状态") to session::refreshStatus,
        ui("技能…") to { showContextPicker(skills = true) },
        ui("MCP 连接…") to { showMcp() },
        ui("项目数据授权…") to session::manageDataConsent,
        ui("使用 ChatGPT 登录…") to ::signIn,
        ui("清理旧的本地截图…") to {
            if (Messages.showYesNoDialog(project,
                    ui("删除本次 IDE 启动前由工作台保存的剪贴板截图？涉及这些截图的历史预览可能失效。"),
                    ui("清理旧的本地截图…"), ui("清理截图"), ui("取消"), Messages.getQuestionIcon()) == Messages.YES) {
                scope.launch {
                    try {
                        val count = withContext(Dispatchers.IO) { clearPreviousClipboardImages() }
                        status.text = ui("已清理 {0} 张旧的本地截图", count)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        status.text = ui("清理截图失败。 {0}", errorText(error))
                    }
                }
            }
        },
        ui("设置…") to {
            openCodexSettings()
            if (session.hasThread) session.initialize()
        },
    )

    private fun renderControls() {
        if (session.busy || !session.hasThread || !session.canSendToThread || pendingAttachmentImports > 0 ||
            session.composerError != null) composer.dismissSuggestion()
        val heading = if (session.historyLoading) session.status else session.title
        if (header.text != heading) {
            header.text = heading
            header.toolTipText = heading
        }
        notice.update(session.historyIssue, session.composerError, session.historyLoading)
        emptyTaskActions.isVisible = !session.hasThread && session.canSendToThread && !session.running
        loginFirst.isVisible = session.needsLogin && codexProblem == null
        account.text = session.accounts
        renderStatus()
        if (session.running && !waitTimer.isRunning) waitTimer.start()
        if (!session.running) waitTimer.stop()
        usage.text = session.tokenUsage
        newChat.isEnabled = !session.busy && session.queued.isEmpty()
        history.isEnabled = !session.busy && session.queued.isEmpty()
        if (!history.isEnabled && historyPage.isVisible) showChat()
        val busyHint = if (session.running) ui("当前轮次正在运行") else ui("新任务")
        newChat.toolTipText = busyHint
        history.toolTipText = if (session.running) ui("当前轮次正在运行，完成后可切换历史任务") else ui("任务历史")
        updateSendButton()
    }

    private fun renderStatus() {
        val summary = when {
            session.firstApproval != null -> ui("Codex 正在等待你的确认")
            pendingAttachmentImports > 0 -> ui("正在添加附件…")
            !session.connected && codexProblem != null -> ui(checkNotNull(codexProblem))
            modelLoad.active -> ui("正在读取模型列表…")
            else -> session.status
        }
        val elapsed = session.elapsedSeconds
        val label = if (session.running && elapsed > 0) "$summary · %d:%02d".format(elapsed / 60, elapsed % 60) else summary
        status.text = label.take(96)
        status.toolTipText = label
    }

    private fun render(languageChanged: Boolean = false) {
        renderControls()
        if (languageChanged || session.modelCatalog != modelsVersion) {
            modelsVersion = session.modelCatalog
            availableModels = buildList {
                add(ModelOption(ui("默认模型"), "", modelsVersion.firstOrNull { it.flag("isDefault") } ?: JsonObject()))
                for (model in modelsVersion) {
                    val id = model.str("model").ifBlank { model.str("id") }
                    if (id.isBlank()) continue
                    add(ModelOption(model.str("displayName").ifBlank { id }, id, model))
                }
            }
            updateModelSettings()
        }
        val defaults = Triple(session.modelDefault, session.effortDefault, session.tierDefault)
        if (shownThreadOptions != defaults) {
            shownThreadOptions = defaults
            updateModelSettings()
        }
        renderMessages(languageChanged)
        val approval = session.firstApproval
        val nextApproval = approval?.id?.toString().orEmpty()
        if (approvalKey != nextApproval) {
            approvalKey = nextApproval
            approvalArea.removeAll()
            if (approval != null) approvalArea.add(ApprovalResponses.panel(approval) { session.answer(approval, it) })
            approvalArea.revalidate()
            approvalArea.repaint()
        } else if (languageChanged) ApprovalResponses.refreshLanguage(approvalArea.components.firstOrNull() as? JComponent)
        approvalArea.isVisible = approval != null
        renderQueue(languageChanged)
        if (currentPlan != session.plan) {
            currentPlan = session.plan
            planArea.removeAll()
            if (currentPlan.isNotBlank()) {
                planArea.add(JBTextArea(currentPlan, currentPlan.lines().size.coerceAtMost(5), 24).apply {
                    isEditable = false
                    background = UIUtil.getPanelBackground()
                    useWorkbenchFont()
                    lineWrap = true
                    wrapStyleWord = true
                    border = JBUI.Borders.empty(4, 8)
                })
            }
            planArea.isVisible = currentPlan.isNotBlank()
            planArea.revalidate()
            planArea.repaint()
        }
    }

    private fun updateModelSettings() {
        val selected = currentModel()
        availableEfforts = listOf(ui("默认") to "") + selected.definition.arr("supportedReasoningEfforts").objects()
            .map { it.str("reasoningEffort") }.filter(String::isNotBlank).distinct().map { effortLabel(it) to it }
        availableFast = fastTier(selected.definition)
        // 临时换到能力不同的模型时只调整本轮，恢复原模型后继续使用用户的选择。
        turnOptions = turnOptions.copy(
            effort = optionStore.getValue("local.codexChat.effort").orEmpty(),
            serviceTier = optionStore.getValue("local.codexChat.tier").orEmpty(),
        ).forModel(selected.definition)
        updateOptionLabels()
    }

    private val showStopAsPrimary: Boolean
        get() = session.running && composer.text.isBlank() && attachments.isEmpty() && pendingAttachmentImports == 0

    private fun updateSendButton() {
        val primaryStop = showStopAsPrimary
        send.icon = if (session.running) null else sendIcon
        send.text = when {
            primaryStop -> ui("停止")
            !session.running -> ""
            ctrlDown && session.canSteer -> ui("插入本轮")
            else -> ui("排队")
        }
        send.toolTipText = when {
            !session.canSendToThread -> if (session.historyLoading) session.status else session.historyIssue?.message.toString()
            primaryStop -> ui("停止 Codex")
            session.canSteer -> ui("Enter 排队 · Ctrl+Enter 插入本轮 · Shift+Enter 换行")
            session.running -> ui("Enter 排队 · Shift+Enter 换行")
            else -> ui("Enter 发送 · Shift+Enter 换行")
        }
        send.accessibleContext.accessibleName = send.text.ifEmpty { ui("发送") }
        insert.isVisible = session.canInsertNow && !ctrlDown && !primaryStop
        send.isEnabled = if (primaryStop) session.canStop
            else session.canSendToThread && !session.revertingPatch && pendingAttachmentImports == 0
        insert.isEnabled = pendingAttachmentImports == 0
        stop.isVisible = session.running && !primaryStop
        stop.isEnabled = session.canStop
    }

    private fun renderMessages(languageChanged: Boolean) {
        val entries = session.entries
        questionJump.isVisible = entries.any { it.question != null }
        if (!languageChanged && !questionJump.isVisible && entries == renderedEntries &&
            renderedReviews === session.reviewDiffs && renderedBusy == session.busy) return
        renderedEntries = entries
        renderedReviews = session.reviewDiffs
        renderedBusy = session.busy
        val retained = HashSet<String>()
        var layoutChanged = false
        var showSentMessage = false
        var row = 1 // 空任务入口固定在消息流顶部。
        fun card(key: String, create: () -> JComponent): JComponent {
            retained.add(key)
            val widget = cardViews.getOrPut(key) {
                layoutChanged = true
                create().also { cards.add(it, row) }
            }
            if (cards.getComponentZOrder(widget) != row) {
                cards.setComponentZOrder(widget, row)
                layoutChanged = true
            }
            row++
            return widget
        }
        var index = 0
        while (index < entries.size) {
            val entry = entries[index]
            val question = entry.question
            if (question != null) {
                val widget = card("questions:${entry.id}") {
                    QuestionCard(question, session.running) { request, answers, inTurn ->
                        if (confirmCodexData(project)) session.answerQuestion(request, answers, turnOptions, inTurn)
                    }
                } as QuestionCard
                val enabled = session.canSendToThread && !session.revertingPatch && (!session.running || session.canInsertNow)
                if (widget.update(question, session.running, enabled, languageChanged)) layoutChanged = true
                index++
                continue
            }
            if (entry.kind == "command") {
                var end = index + 1
                while (end < entries.size && entries[end].kind == "command") end++
                val widget = card("commands:${entry.id}") { TerminalActivityCard() } as TerminalActivityCard
                if (widget.update(entries.subList(index, end), languageChanged)) layoutChanged = true
                index = end
                continue
            }
            val widget = card(entry.id) {
                if (entry.kind == "user" && entry.id.startsWith("local:")) showSentMessage = true
                when (entry.kind) {
                    "changes" -> ChangedFilesCard(project, scope, session::reversePatch, session::reverseFile)
                    "tool" -> ToolOutputCard()
                    else -> MessageCard(entry, project, scope, ::refreshTranscript, ::showSnippet)
                }
            }
            val updated = when (widget) {
                is ChangedFilesCard -> widget.update(entry, session.reviewDiffs[entry.id], !session.busy, languageChanged)
                is ToolOutputCard -> widget.update(entry, languageChanged)
                is MessageCard -> widget.update(entry, languageChanged)
                else -> false
            }
            if (updated) layoutChanged = true
            index++
        }
        for (key in cardViews.keys - retained) {
            cardViews.remove(key)?.let {
                (it as? MessageCard)?.cancelRendering()
                cards.remove(it)
                layoutChanged = true
            }
        }
        if (layoutChanged) refreshTranscript(showSentMessage)
    }

    private fun refreshTranscript(showSentMessage: Boolean = false) {
        val bar = transcript.verticalScrollBar
        val nearBottom = bar.maximum - bar.value - bar.visibleAmount < JBUI.scale(60)
        cards.revalidate()
        cards.repaint()
        if ((nearBottom || showSentMessage) && !bar.valueIsAdjusting && !scrollPosted) {
            scrollPosted = true
            SwingUtilities.invokeLater {
                scrollPosted = false
                if (!bar.valueIsAdjusting) bar.value = bar.maximum
            }
        }
    }

    private fun renderQueue(languageChanged: Boolean) {
        val items = session.queued
        val failed = session.failedDraft
        val inserting = session.insertingQueuedId
        val canInsert = session.canInsertQueuedNow
        val audioSupported = items.none { item -> item.attachments.any { it.audio } } || session.modelAcceptsAudio(session.activeModel)
        val signature = items.joinToString { it.id } + "|${failed?.id}|${session.queuePaused}|$inserting|$canInsert|$audioSupported"
        if (!languageChanged && queueSignature == signature) return
        queueSignature = signature
        queueArea.removeAll()
        if (items.isNotEmpty() || failed != null) {
            val queue = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
            for ((index, item) in items.withIndex()) {
                val label = item.prompt.lineSequence().firstOrNull().orEmpty().ifBlank { ui("附件消息") }
                val preview = JBLabel("${index + 1}. ${label.take(300)}").apply {
                    putClientProperty("html.disable", true)
                    useWorkbenchFont()
                    preferredSize = Dimension(0, preferredSize.height.coerceAtLeast(JBUI.scale(28)))
                    toolTipText = label.take(300)
                }
                val pending = item.id == inserting
                val canSendAudio = audioSupported || item.attachments.none { it.audio }
                val insertButton = chatButton(if (pending) ui("正在插入…") else ui("插入本轮"), hint = when {
                    pending -> ui("正在插入本轮")
                    !canInsert -> ui("有可插入的轮次时可用")
                    !canSendAudio -> ui("本轮模型不支持音频，此消息仍可排队。")
                    else -> ui("将这条排队消息插入当前轮")
                }).apply {
                    isEnabled = canInsert && canSendAudio
                    addActionListener { session.insertQueued(item.id) }
                }
                val edit = chatButton(ui("编辑")).apply {
                    isEnabled = !pending
                    addActionListener { session.takeQueued(item.id)?.let(::restore) }
                }
                val remove = chatButton(ui("移除")).apply {
                    isEnabled = !pending
                    addActionListener { session.takeQueued(item.id) }
                }
                queue.add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.emptyLeft(4)
                    add(preview, BorderLayout.CENTER)
                    add(row(insertButton, edit, remove), BorderLayout.EAST)
                })
            }
            if (failed != null) queue.add(row(chatButton(ui("恢复待确认消息")).apply { addActionListener { session.takeFailed()?.let(::restore) } }))
            if (session.queuePaused && items.isNotEmpty()) queue.add(row(chatButton(ui("继续发送队列")).apply {
                addActionListener { session.resumeQueue() }
            }))
            queueArea.add(JBScrollPane(queue).apply {
                border = JBUI.Borders.empty()
                preferredSize = Dimension(JBUI.scale(350), (queue.preferredSize.height + JBUI.scale(4)).coerceAtMost(JBUI.scale(112)))
            })
        }
        queueArea.isVisible = items.isNotEmpty() || failed != null
        queueArea.revalidate()
        queueArea.repaint()
    }

    private fun restore(draft: Submission) {
        if (composer.text.isBlank() && attachments.isEmpty()) {
            composer.text = draft.prompt
        } else {
            composer.append("\n\n${draft.prompt}")
        }
        draft.attachments.forEach(::addAttachment)
        composer.requestFocusInWindow()
    }

    private fun showSnippet(text: String) {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor
        if (editor == null) {
            copyWorkbenchText(text)
            status.text = ui("未打开编辑器，代码已复制")
            return
        }
        if (Messages.showYesNoDialog(project, ui("将此代码块应用到当前编辑器的选区或光标位置？"),
                ui("应用代码块"), ui("应用"), ui("取消"), Messages.getQuestionIcon()) != Messages.YES) return
        val caret = editor.caretModel.primaryCaret
        val start = if (caret.hasSelection()) caret.selectionStart else caret.offset
        val end = if (caret.hasSelection()) caret.selectionEnd else caret.offset
        WriteCommandAction.runWriteCommandAction(project) { editor.document.replaceString(start, end, text) }
    }

    private fun menu(anchor: JComponent, vararg items: Pair<String, () -> Unit>) {
        JPopupMenu().apply {
            for ((name, action) in items) add(JMenuItem(name).apply { addActionListener { action() } })
            show(anchor, 0, anchor.height)
        }
    }

    override fun dispose() {
        contextPopup?.cancel()
        mcpPopup?.cancel()
        waitTimer.stop()
        composer.dismissSuggestion()
        renderTimer.stop()
        scope.cancel()
        imageButtons.clear()
        attachments.values.forEach(::discardClipboardCopy)
        if (session.view === this) {
            session.view = null
            session.windowVisibilityChanged(false)
        }
    }

    companion object {
        private const val ATTACHMENT_LIMIT = 40
        private val MENTION = Regex("(?<!\\S)@([^\\s@]*)$")
        private val CURRENT_TOKEN = Regex("(?<!\\S)@(?:current|当前文件)(?!\\S)", RegexOption.IGNORE_CASE)
        private val COMMANDS = setOf("/plan", "/review", "/compact", "/new", "/fork", "/skills", "/mcp")
    }
}

internal class ComposerNotice(retry: () -> Unit, fork: () -> Unit, configure: () -> Unit) : JPanel(BorderLayout(JBUI.scale(7), 0)) {
    private val message = JBTextArea().apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        useWorkbenchFont()
        border = JBUI.Borders.empty()
    }
    private val reconnect = chatButton().apply { addActionListener { retry() } }
    private val branch = chatButton().apply { addActionListener { fork() } }
    private val setup = chatButton().apply { addActionListener { configure() } }
    private val actions = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
        isOpaque = false
        add(reconnect)
        add(branch)
        add(setup)
    }

    init {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.compound(JBUI.Borders.customLine(chatOutline, 0, 0, 1, 0), JBUI.Borders.empty(5, 7, 5, 7))
        add(JBLabel(AllIcons.General.Warning).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
        add(message, BorderLayout.CENTER)
        add(actions, BorderLayout.SOUTH)
    }

    fun update(issue: HistoryIssue?, error: WorkbenchText?, loading: Boolean) {
        val text = (error ?: issue?.message)?.toString()
        isVisible = text != null && !loading
        if (text == null || loading) return
        if (message.text != text) message.text = text
        message.foreground = if (error == null && issue?.readOnly == true) JBColor(0x805709, 0xF2C774)
            else JBColor(0xAF2525, 0xFF9999)
        actions.isVisible = issue != null
        reconnect.text = if (issue?.readOnly == true) ui("重试连接") else ui("重试")
        branch.text = ui("在新分支中继续")
        branch.isVisible = issue?.readOnly == true
        setup.text = ui("配置 Codex CLI")
        setup.isVisible = issue?.needsCliSetup == true
    }
}

internal fun composerButton(icon: Icon? = null, primary: Boolean = false) = chatButton(icon = icon, primary = primary).apply {
    border = JBUI.Borders.empty(2, if (primary) 6 else 3)
    iconTextGap = JBUI.scale(3)
}

internal class ImageAttachmentChip(private val preview: JButton, private val remove: JButton) : JPanel(null) {
    init {
        isOpaque = false
        preview.border = JBUI.Borders.empty(2, 1)
        remove.border = JBUI.Borders.empty()
        remove.icon = ThumbnailCloseIcon
        // 删除按钮在最上层，单独接收鼠标和键盘操作。
        add(remove)
        add(preview)
    }

    override fun isOptimizedDrawingEnabled() = false

    override fun getPreferredSize(): Dimension {
        val size = preview.preferredSize
        if (!preview.text.isNullOrEmpty()) size.width += JBUI.scale(18)
        return size
    }

    override fun doLayout() {
        val side = JBUI.scale(18)
        val reserve = if (preview.text.isNullOrEmpty()) 0 else side
        preview.setBounds(0, 0, width - reserve, height)
        remove.setBounds(width - side, 0, side, side)
    }
}

private object ThumbnailCloseIcon : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = iconWidth

    override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
        val graphics = g.create() as Graphics2D
        try {
            graphics.translate(x, y)
            graphics.scale(iconWidth / 16.0, iconHeight / 16.0)
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.color = if (c is JButton && (c.model.isRollover || c.isFocusOwner)) Color(0x624C9B) else Color(0, 0, 0, 175)
            graphics.fillOval(1, 1, 14, 14)
            graphics.color = Color.WHITE
            graphics.stroke = BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            graphics.drawLine(5, 5, 11, 11)
            graphics.drawLine(11, 5, 5, 11)
        } finally {
            graphics.dispose()
        }
    }
}

internal class ComposerAttachmentStrip(private val row: JPanel) :
    JBScrollPane(row, VERTICAL_SCROLLBAR_NEVER, HORIZONTAL_SCROLLBAR_AS_NEEDED) {
    init {
        border = JBUI.Borders.empty()
        viewport.background = chatSurface
    }

    override fun getPreferredSize(): Dimension {
        val content = row.preferredSize
        val available = parent?.let { it.width - it.insets.left - it.insets.right } ?: width
        // Studio 的悬浮滚动条会在布局后给附件行追加下边距，首次测量时也要留出这段高度。
        val scrollHeight = if (available > 0 && content.width > available) horizontalScrollBar.preferredSize.height else 0
        return Dimension(content.width, content.height - row.insets.bottom + scrollHeight)
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
}

internal class ComposerControls(
    private val frame: ChatSurface,
    private val actions: ComposerActions,
    private val options: ComposerActions,
) : JPanel() {
    init {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(4, 10, 4, 10)
    }

    fun refreshFrameLayout() {
        // 滚动面板只会重新布局内部内容，输入框和底栏的两层 BoxLayout 也需要重新测量高度。
        frame.invalidate()
        revalidate()
        repaint()
    }

    override fun getPreferredSize(): Dimension {
        // BorderLayout 先分配底栏宽度，再询问高度。让两层 BoxLayout 在本次布局就用新宽度计算行数。
        val innerWidth = width - insets.left - insets.right
        val actionWidth = innerWidth - frame.insets.left - frame.insets.right
        if (actionWidth > 0 && (actions.width != actionWidth || options.width != innerWidth)) {
            frame.setSize(innerWidth, frame.height)
            actions.setSize(actionWidth, actions.height)
            options.setSize(innerWidth, options.height)
            (frame.layout as BoxLayout).invalidateLayout(frame)
            (layout as BoxLayout).invalidateLayout(this)
        }
        return super.getPreferredSize()
    }
}

internal class ComposerActions(
    private val leading: List<JComponent>,
    vararg actions: JButton,
) : JPanel(null) {
    init {
        isOpaque = false
        leading.forEach(::add)
        actions.forEach(::add)
    }

    override fun getPreferredSize() = arrange(place = false)
    override fun getMinimumSize() = Dimension(0, preferredSize.height)
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun doLayout() {
        arrange(place = true)
    }

    private fun arrange(place: Boolean): Dimension {
        val gap = JBUI.scale(3)
        val padding = JBUI.scale(2)
        val items = components.filter { it.isVisible }
        // 按内容测量，避免主题给图标按钮套用对话框按钮的最小宽度。
        val sizes = items.map { it.preferredSize }
        val natural = sizes.sumOf { it.width + gap } + gap
        val available = ((width.takeIf { it > 0 } ?: natural) - gap * 2).coerceAtLeast(1)
        val split = leading.count { it.isVisible }
        val actionWidth = sizes.drop(split).sumOf { it.width + gap } - gap
        var y = padding
        var start = 0
        while (start < items.size) {
            var end = start
            var rowWidth = 0
            var rowHeight = 0
            while (end < items.size) {
                val size = sizes[end]
                // 插入、停止、排队优先一起换行，只有整行都放不下才拆开。
                val required = if (end == split) actionWidth else size.width
                if (end > start && rowWidth + required > available) break
                rowWidth += size.width + gap
                rowHeight = maxOf(rowHeight, size.height)
                end++
            }
            if (place) {
                val rightWidth = if (start < split) actionWidth else rowWidth - gap
                var x = gap
                for (i in start until end) {
                    val size = sizes[i]
                    val w = minOf(size.width, available)
                    if (i == maxOf(start, split)) x = gap + maxOf(0, available - rightWidth)
                    items[i].setBounds(x, y + (rowHeight - size.height) / 2, w, size.height)
                    x += w + gap
                }
            }
            y += rowHeight + padding
            start = end
        }
        return Dimension(natural, y)
    }
}

private fun row(vararg components: JComponent) = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
    isOpaque = false
    components.forEach(::add)
    alignmentX = Component.LEFT_ALIGNMENT
}

internal val chatBackground = JBColor(0xFDFDFE, 0x1D1E23)
internal val chatSurface = JBColor(0xFAF9FD, 0x27252D)
internal val chatSelection = JBColor(0xECE7F8, 0x3C354D)
internal val chatOutline = JBColor(0xDED9E7, 0x403D49)

internal fun gitColor(mark: GitMark): Color = when (mark.label) {
    "M" -> JBColor(0x1F579D, 0x9ABCF8)
    "A" -> JBColor(0x26764C, 0x91CEA6)
    "?" -> JBColor(0x886225, 0xE3BE7F)
    else -> mark.color ?: JBColor.foreground()
}

internal fun chatButton(text: String = "", icon: Icon? = null, hint: String? = null, primary: Boolean = false): JButton =
    object : JButton(text, icon) {
        init {
            putClientProperty("html.disable", true)
            isContentAreaFilled = false
            isBorderPainted = false
            isRolloverEnabled = true
            useWorkbenchFont()
            border = JBUI.Borders.empty(4, if (primary) 12 else 7)
            iconTextGap = JBUI.scale(4)
            toolTipText = hint
            if (hint != null) getAccessibleContext().accessibleName = hint
            if (primary) foreground = Color.WHITE
        }

        override fun getPreferredSize(): Dimension {
            val label = getText().orEmpty()
            val glyph = getIcon()
            val gap = if (glyph != null && label.isNotEmpty()) iconTextGap else 0
            val contentWidth = getFontMetrics(font).stringWidth(label) + (glyph?.iconWidth ?: 0) + gap
            val width = contentWidth + insets.left + insets.right + JBUI.scale(2)
            val height = maxOf(if (label.isEmpty()) 0 else getFontMetrics(font).height, glyph?.iconHeight ?: 0)
            return Dimension(width.coerceAtLeast(JBUI.scale(28)), maxOf(JBUI.scale(28), height + insets.top + insets.bottom))
        }

        override fun paintComponent(g: Graphics) {
            if (isEnabled && (primary || model.isRollover || isFocusOwner || model.isPressed)) {
                val graphics = g.create() as Graphics2D
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                graphics.color = when {
                    !primary -> chatSelection
                    model.isRollover -> JBColor(0x5B41B0, 0x7059AD)
                    else -> JBColor(0x654DBB, 0x624C9B)
                }
                graphics.fillRoundRect(1, 1, width - 2, height - 2, JBUI.scale(12), JBUI.scale(12))
                graphics.dispose()
            }
            super.paintComponent(g)
        }
    }

internal class ChatSurface(private val fill: Color = chatSurface, private val outlined: Boolean = true) : JPanel() {
    init { isOpaque = false }

    override fun paintComponent(g: Graphics) {
        val graphics = g.create() as Graphics2D
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val radius = JBUI.scale(14)
        graphics.color = fill
        graphics.fillRoundRect(0, 0, width, height, radius, radius)
        if (outlined) {
            graphics.color = chatOutline
            graphics.drawRoundRect(0, 0, width - 1, height - 1, radius, radius)
        }
        graphics.dispose()
    }
}

internal class Transcript : JPanel(), Scrollable {
    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(6, 10)
        background = chatBackground
    }

    private fun fitMessages(viewWidth: Int) {
        val availableWidth = viewWidth - insets.left - insets.right
        if (availableWidth <= 0) return
        var widthChanged = false
        for (component in components) {
            if (component is MessageCard && component.fitMessageWidth(availableWidth)) widthChanged = true
            if (component is QuestionCard && component.fitMessageWidth(availableWidth)) widthChanged = true
        }
        if (widthChanged) (layout as BoxLayout).invalidateLayout(this)
    }

    override fun getPreferredSize(): Dimension {
        // 滚动面板先查询内容高度，再分配实际宽度。用本次视口宽度提前测量换行。
        fitMessages((parent as? javax.swing.JViewport)?.extentSize?.width ?: width)
        return super.getPreferredSize()
    }

    override fun doLayout() {
        fitMessages(width)
        super.doLayout()
    }

    override fun getPreferredScrollableViewportSize() = JBUI.size(410, 360)
    override fun getScrollableUnitIncrement(visibleRect: java.awt.Rectangle, orientation: Int, direction: Int) = JBUI.scale(18)
    override fun getScrollableBlockIncrement(visibleRect: java.awt.Rectangle, orientation: Int, direction: Int) =
        (visibleRect.height - JBUI.scale(32)).coerceAtLeast(1)
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}
