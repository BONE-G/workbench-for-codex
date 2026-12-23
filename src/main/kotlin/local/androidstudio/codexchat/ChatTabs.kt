package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.event.HierarchyEvent
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal class ChatTabs(private val workspace: ChatWorkspace) : JPanel(BorderLayout()), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val project = workspace.project
    private val strip = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        background = chatBackground
    }
    private val scroll = JBScrollPane(strip, JBScrollPane.VERTICAL_SCROLLBAR_NEVER, JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED).apply {
        border = JBUI.Borders.empty(2, 6, 0, 6)
        viewport.background = chatBackground
    }
    private val tabs = mutableMapOf<ChatSession, TaskTab>()
    private val history = TaskHistoryPanel(project.name, ::showChat, ::showHistory) { id, name ->
        val session = workspace.open(id)
        showChat()
        if (session.taskId != id) session.resume(id, name)
    }
    private var historyRequest: Job? = null
    private var verifiedAt = 0L
    private var verifiedRevision = -1L
    private var content: JComponent? = null
    val showingHistory: Boolean get() = content === history
    val preferredFocus: JComponent get() = if (showingHistory) history.search else checkNotNull(workspace.active.view).composer

    init {
        background = chatBackground
        add(scroll, BorderLayout.NORTH)
        for (session in workspace.sessions) addTab(session)
        display(checkNotNull(workspace.active.view).root)
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        connection.subscribe(WorkbenchLanguageListener.TOPIC, WorkbenchLanguageListener {
            history.refreshLanguage()
            tabs.values.forEach { it.refresh() }
        })
        connection.subscribe(WorkbenchFontListener.TOPIC, WorkbenchFontListener {
            val font = workbenchFont()
            refreshWorkbenchFonts(strip, font)
            refreshWorkbenchFonts(history, font)
        })
        // 在同一个工具窗口里换标签，不能当成隐藏工作台或重新打开上一次的对话。
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && scope.isActive) {
                workspace.windowVisibilityChanged(isShowing)
                if (isShowing) workspace.active.view?.checkFirstRun()
            }
        }
    }

    private fun display(component: JComponent) {
        if (content === component) return
        content?.let { remove(it) }
        content = component
        add(component, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    private fun addTab(session: ChatSession) {
        val panel = ChatPanel(project, session, this)
        session.view = panel
        Disposer.register(this, panel)
        val tab = TaskTab(session, {
            workspace.select(session)
            showChat()
        }, {
            if (workspace.close(session)) {
                Disposer.dispose(panel)
                strip.remove(tabs.remove(session))
                showChat()
            }
        })
        tabs[session] = tab
        strip.add(tab)
        scroll.isVisible = tabs.size > 1
    }

    fun newTask() {
        workspace.open()
        showChat()
    }

    fun showChat() {
        val session = workspace.active
        if (session !in tabs) addTab(session)
        val panel = checkNotNull(session.view)
        display(panel.root)
        scroll.isVisible = tabs.size > 1
        tabs.values.forEach { it.refresh() }
        panel.onSelected()
        val id = session.taskId
        if (id != null && !session.attached && !session.busy && session.historyIssue == null &&
            canConnectCodex(project)) session.resume(id, session.title)
        if (scroll.isVisible) SwingUtilities.invokeLater {
            if (scope.isActive && workspace.active === session) tabs[session]?.let { strip.scrollRectToVisible(it.bounds) }
        }
    }

    fun update(session: ChatSession) {
        if (tabs.size > 1) tabs[session]?.refresh()
    }

    fun clearHistory() {
        historyRequest?.cancel()
        verifiedAt = 0
        verifiedRevision = -1
        history.display(emptyList())
    }

    fun showHistory() {
        if (!confirmCodexData(project)) return
        workspace.active.view?.onHidden()
        val opening = !showingHistory
        display(history)
        val revision = workspace.historyRevision
        val fresh = opening && verifiedRevision == revision && System.nanoTime() - verifiedAt < 30_000_000_000L
        history.startLoading(opening, refreshing = !fresh)
        if (fresh || historyRequest?.isActive == true) return
        // 切回聊天时让当前查询在后台收尾，快速反复打开也只读一次。列表仅保存在本项目面板内。
        historyRequest = scope.launch {
            try {
                val cwd = workspace.cwd ?: error(ui("请打开本地项目"))
                val rpc = workspace.client?.takeIf { it.alive } ?: workspace.connect()
                val threads = rpc.loadProjectHistory(cwd, verify = !opening || verifiedAt == 0L) { rows ->
                    if (isActive && canConnectCodex(project)) history.display(rows, refreshing = true)
                }
                if (isActive && canConnectCodex(project)) {
                    verifiedAt = System.nanoTime()
                    verifiedRevision = revision
                    history.display(threads)
                }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (isActive) history.showError(errorText(error))
            }
        }
    }

    override fun dispose() {
        scope.cancel()
        workspace.windowVisibilityChanged(false)
    }
}

internal class TaskTab(
    private val session: ChatSession,
    select: () -> Unit,
    close: () -> Unit,
) : JPanel(BorderLayout()) {
    private val name = chatButton().apply { addActionListener { select() } }
    private val remove = chatButton(icon = AllIcons.General.Close).apply { addActionListener { close() } }

    init {
        add(name, BorderLayout.CENTER)
        add(remove, BorderLayout.EAST)
        refresh()
    }

    fun refresh() {
        val active = session === session.workspace.active
        val draft = if (session.taskId == null && !session.running) session.view?.draftTitle.orEmpty() else ""
        val label = draft.ifBlank { session.title }
        val state = when {
            session.needsAnswer -> ui("待确认")
            session.running -> ui("运行中")
            session.historyLoading -> ui("载入中")
            session.historyIssue != null || session.composerError != null -> ui("需处理")
            session.failedDraft != null || session.view?.hasDraft == true -> ui("草稿")
            else -> ""
        }
        val short = if (label.length > 12) label.take(11) + "…" else label
        val caption = if (state.isBlank()) short else "$state · $short"
        if (name.text != caption) name.text = caption
        name.toolTipText = label
        name.foreground = if (active) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        background = if (active) chatSelection else chatBackground
        remove.isEnabled = !session.preventsUnload
        remove.toolTipText = if (remove.isEnabled) ui("关闭标签，保留历史") else ui("请先处理未完成的任务或草稿")
        remove.accessibleContext.accessibleName = remove.toolTipText
    }
}
