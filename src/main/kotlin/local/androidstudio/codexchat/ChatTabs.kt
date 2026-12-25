package local.androidstudio.codexchat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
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
import javax.swing.JComponent
import javax.swing.JLayeredPane
import javax.swing.JPanel

internal class ChatTabs(private val workspace: ChatWorkspace) : JPanel(BorderLayout()), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val project = workspace.project
    val taskBar = TaskBar(workspace, ::selectTask, ::closeTask, ::newTask, ::showHistory)
    private val body = object : JLayeredPane() {
        override fun doLayout() {
            for (child in components) child.setBounds(0, 0, width, height)
        }
    }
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
    val preferredFocus: JComponent get() = when {
        showingHistory -> history.search
        taskBar.dropdown.isVisible -> taskBar.dropdown.search
        taskBar.editor.isVisible -> taskBar.editor
        else -> checkNotNull(workspace.active.view).composer
    }

    init {
        background = chatBackground
        add(taskBar, BorderLayout.NORTH)
        add(body, BorderLayout.CENTER)
        body.add(taskBar.dropdown, JLayeredPane.PALETTE_LAYER as Any)
        for (session in workspace.sessions) addPanel(session)
        display(checkNotNull(workspace.active.view).root)
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        connection.subscribe(WorkbenchLanguageListener.TOPIC, WorkbenchLanguageListener {
            history.refreshLanguage()
            taskBar.refreshLanguage()
        })
        connection.subscribe(WorkbenchFontListener.TOPIC, WorkbenchFontListener {
            val font = workbenchFont()
            taskBar.refreshFonts(font)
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
        taskBar.dismiss()
        if (content === component) return
        content?.let { body.remove(it) }
        content = component
        taskBar.isVisible = !showingHistory
        body.add(component, JLayeredPane.DEFAULT_LAYER as Any)
        revalidate()
        repaint()
    }

    private fun addPanel(session: ChatSession) {
        val panel = ChatPanel(project, session, this)
        session.view = panel
        Disposer.register(this, panel)
    }

    private fun selectTask(session: ChatSession) {
        workspace.select(session)
        showChat()
    }

    private fun closeTask(session: ChatSession) {
        val panel = session.view ?: return
        if (!workspace.close(session)) return
        Disposer.dispose(panel)
        showChat()
    }

    fun newTask() {
        workspace.open()
        showChat()
    }

    fun showChat() {
        val session = workspace.active
        if (session.view == null) addPanel(session)
        val panel = checkNotNull(session.view)
        display(panel.root)
        taskBar.sync()
        panel.onSelected()
        val id = session.taskId
        if (id != null && !session.attached && !session.busy && session.historyIssue == null &&
            canConnectCodex(project)) session.resume(id, session.title)
    }

    fun update(session: ChatSession) {
        taskBar.update(session)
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
