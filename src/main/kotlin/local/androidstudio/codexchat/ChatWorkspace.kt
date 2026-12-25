package local.androidstudio.codexchat

import com.google.gson.JsonObject
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.nio.file.Path
import javax.swing.Timer

/** 同一项目只启一个工作台连接。标签各自管理轮次、消息、草稿和审批。 */
@Service(Service.Level.PROJECT)
internal class ChatWorkspace(val project: Project, val scope: CoroutineScope) : Disposable {
    val cwd: Path? get() = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
    private val properties = PropertiesComponent.getInstance(project)
    private val connectionMutex = Mutex()
    private var clientPath: Path? = null
    var client: CodexClient? = null
        private set
    var visible = false
        private set
    private var modelRequest: Job? = null
    var signingIn = false
    private val idleTimer = Timer(CODEX_IDLE_TIMEOUT_MS) { releaseIdleClient() }.apply { isRepeats = false }
    private var account = WorkbenchText("")
    val accounts: String get() = account.toString()
    val needsLogin: Boolean get() = account.value == "Codex 尚未登录"
    var modelCatalog: List<JsonObject> = emptyList()
        private set
    @Volatile var foregroundTaskRunning = false
        private set
    val sessions = mutableListOf(ChatSession(this))
    var active = sessions.first()
        private set
    var historyRevision = 0L
    val preventsUnload: Boolean get() = signingIn || sessions.any { it.preventsUnload }
    val lastThreadId: String? get() {
        val location = properties.getValue(RECENT_PROJECT)
        if (location != null && location != project.locationHash) return null
        return properties.getValue(RECENT_THREAD)
    }

    fun remember(session: ChatSession) {
        if (session !== active) return
        val id = session.taskId
        if (id == null) {
            properties.unsetValue(RECENT_THREAD)
            properties.unsetValue(RECENT_PROJECT)
        } else {
            properties.setValue(RECENT_THREAD, id)
            properties.setValue(RECENT_PROJECT, project.locationHash)
        }
    }

    fun open(id: String? = null): ChatSession {
        val existing = id?.let { target -> sessions.firstOrNull { it.taskId == target } }
        val next = existing ?: active.takeIf { it.isBlankTask } ?: ChatSession(this).also(sessions::add)
        select(next)
        return next
    }

    fun select(session: ChatSession) {
        require(session in sessions)
        if (session !== active) active.view?.onHidden()
        active = session
        session.unreadCompletion = false
        remember(session)
    }

    fun close(session: ChatSession): Boolean {
        val index = sessions.indexOf(session)
        if (index < 0 || sessions.size == 1 || session.preventsUnload) return false
        sessions.removeAt(index)
        if (active === session) select(sessions[index.coerceAtMost(sessions.lastIndex)])
        val id = session.taskId
        if (id != null && session.attached) unsubscribe(id)
        session.dispose()
        updateState()
        return true
    }

    private val releasing = mutableMapOf<String, Job>()
    fun unsubscribe(id: String) {
        val rpc = client?.takeIf { it.alive } ?: return
        if (id in releasing) return
        val job = scope.launch(Dispatchers.EDT, start = CoroutineStart.LAZY) {
            try {
                runCatching { rpc.request("thread/unsubscribe", json("threadId" to id), 4_000) }
            } finally {
                releasing.remove(id)
            }
        }
        releasing[id] = job
        job.start()
    }

    suspend fun awaitRelease(id: String) {
        releasing[id]?.join()
    }

    fun windowVisibilityChanged(showing: Boolean) {
        if (visible == showing || project.isDisposed) return
        visible = showing
        updateIdleTimer()
        if (!showing) {
            active.view?.composer?.dismissSuggestion()
            return
        }
        if (active.busy || active.historyIssue != null || active.attached) return
        val id = active.taskId ?: lastThreadId ?: return
        if (canConnectCodex(project)) active.resume(id, "")
    }

    fun updateState() {
        updateIdleTimer()
        val running = sessions.any { it.running }
        if (foregroundTaskRunning != running) {
            foregroundTaskRunning = running
            if (running) project.getServiceIfCreated(InlineCodexSession::class.java)?.cancelSuggestion()
        }
    }

    private val canReleaseClient: Boolean
        get() = !visible && client != null && !signingIn && sessions.none { it.hasActiveWork }

    private fun updateIdleTimer() {
        if (!canReleaseClient) {
            if (idleTimer.isRunning) idleTimer.stop()
        } else if (!idleTimer.isRunning) idleTimer.start()
    }

    private fun releaseIdleClient() {
        if (project.isDisposed || !canReleaseClient) return
        val rpc = client ?: return
        if (connectionMutex.isLocked || rpc.hasPendingRequests) {
            idleTimer.restart()
            return
        }
        disconnect(idle = true)
    }

    fun revokeAccess() {
        properties.unsetValue(PROJECT_DATA_CONSENT)
        project.getServiceIfCreated(InlineCodexSession::class.java)?.cancelSuggestion()
        active.view?.clearHistory()
        sessions.forEach { it.view?.composer?.dismissSuggestion() }
        disconnect(idle = true)
    }

    private fun disconnect(idle: Boolean) {
        val previous = client
        client = null
        clientPath = null
        account = WorkbenchText("")
        signingIn = false
        modelRequest?.cancel()
        previous?.close()
        sessions.forEach { it.disconnected(idle) }
    }

    suspend fun ensureModels(refresh: Boolean = false) {
        val active = client?.takeIf { it.alive }
        val rpc = if (active == null || refresh) connect() else active
        if (active === rpc && (refresh || modelCatalog.isEmpty()) && modelRequest?.isActive != true) requestModels(rpc)
        modelRequest?.join()
    }

    suspend fun connect(): CodexClient = connectionMutex.withLock {
        check(canConnectCodex(project)) { ui("使用 Codex 前请确认数据发送权限") }
        val existing = client?.takeIf { it.alive }
        val projectPath = cwd ?: error(ui("请打开本地项目"))
        val path = withContext(Dispatchers.IO) { codexLocation().requirePath() }
        check(canConnectCodex(project)) { ui("使用 Codex 前请确认数据发送权限") }
        if (existing != null && existing.alive && (sessions.any { it.running } || clientPath == path)) return@withLock existing
        if (client != null) disconnect(idle = false)
        modelCatalog = emptyList()
        val rpc = CodexClient.open(path, projectPath)
        if (!canConnectCodex(project)) {
            rpc.close()
            error(ui("使用 Codex 前请确认数据发送权限"))
        }
        client = rpc
        clientPath = path
        signingIn = false
        updateIdleTimer()
        scope.launch(Dispatchers.EDT) {
            var sliceStarted = System.nanoTime()
            for (message in rpc.events) {
                if (client !== rpc) break
                route(rpc, message)
                // 流式回包积压时给按钮、输入与绘制事件留下处理时间。
                if (System.nanoTime() - sliceStarted >= 8_000_000L) {
                    yield()
                    sliceStarted = System.nanoTime()
                }
            }
            if (client === rpc && !project.isDisposed) disconnect(idle = false)
        }
        refreshAccount(rpc)
        return@withLock rpc
    }

    // 只按协议中的任务编号分发，不能把失去归属的审批或消息交给当前可见的标签。
    suspend fun route(rpc: CodexClient, message: ServerMessage) {
        val params = message.params
        if (message.method == "account/updated" || message.method == "account/login/completed") {
            if (message.method == "account/login/completed") signingIn = false
            historyRevision++
            refreshAccount(rpc)
            updateIdleTimer()
            return
        }
        val id = params.str("threadId")
        val owner = when {
            id.isNotBlank() -> sessions.firstOrNull { it.taskId == id }
            message.method == "serverRequest/resolved" -> sessions.firstOrNull { it.hasApproval(params) }
            else -> null
        }
        if (owner != null) {
            owner.handle(rpc, message)
        } else if (message.id != null) {
            runCatching { rpc.reject(message.id, -32601, "This client cannot display the requested interaction.") }
        } else if (message.method == "turn/completed") {
            sessions.forEach { it.prediction?.receive(params) }
        }
    }

    private fun refreshAccount(rpc: CodexClient) {
        modelRequest?.cancel()
        scope.launch(Dispatchers.EDT) {
            val state = accountText(rpc)
            if (client === rpc) {
                account = state
                sessions.forEach { it.view?.scheduleRender() }
            }
        }
        requestModels(rpc)
    }

    private fun requestModels(rpc: CodexClient) {
        modelRequest = scope.launch(Dispatchers.EDT) {
            val models = runCatching { rpc.request("model/list", json("limit" to 50)).arr("data").objects() }.getOrNull()
            if (client === rpc && models != null) {
                modelCatalog = models.filterNot { it.flag("hidden") }
                commitModelIds = modelCatalog.map { it.str("model").ifBlank { it.str("id") } }
                    .filter(String::isNotBlank).distinct()
                sessions.forEach { it.view?.scheduleRender() }
            }
        }
    }

    private suspend fun accountText(rpc: CodexClient): WorkbenchText {
        val result = runCatching { rpc.request("account/read", json("refreshToken" to false), 4_000) }.getOrNull()
            ?: return localizedText("Codex 账号由 CLI 管理")
        return when (result.obj("account").str("type")) {
            "chatgpt" -> localizedText("ChatGPT 已连接")
            "apiKey" -> localizedText("OpenAI API 已连接")
            "" -> if (result.flag("requiresOpenaiAuth")) localizedText("Codex 尚未登录") else localizedText("Codex 账号由 CLI 管理")
            else -> localizedText("Codex 已连接")
        }
    }

    override fun dispose() {
        idleTimer.stop()
        client?.close()
        client = null
        sessions.forEach { it.dispose() }
    }

    private companion object {
        const val RECENT_THREAD = "local.codexChat.lastThread"
        const val RECENT_PROJECT = "local.codexChat.lastProjectLocation"
    }
}
