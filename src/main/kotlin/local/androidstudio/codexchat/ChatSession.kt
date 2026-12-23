package local.androidstudio.codexchat

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.nio.file.Path
import java.util.UUID
import javax.swing.Timer

internal data class Submission(val prompt: String, val input: JsonArray, val options: TurnOptions, val attachments: List<Attachment> = emptyList()) {
    val id: String = UUID.randomUUID().toString()
}

internal data class ChatEntry(
    val id: String,
    val kind: String,
    val heading: WorkbenchText,
    val text: String,
    val done: Boolean = true,
    val attachments: List<Attachment> = emptyList(),
    val changedFiles: List<ChangedFile> = emptyList(),
    val question: QuestionRequest? = null,
) {
    val title: String get() = heading.toString()

    constructor(id: String, kind: String, title: String, text: String, done: Boolean = true) :
        this(id, kind, WorkbenchText(title), text, done)
}

internal data class ReviewDiff(
    val entryId: String,
    val patch: String,
    val canReverse: Boolean,
    val remaining: List<RestoreFilePatch>,
    val historicalSteps: Map<String, List<RestoreFilePatch>> = emptyMap(),
    val original: List<RestoreFilePatch> = remaining,
)

internal data class HistoryIssue(val threadId: String, val message: WorkbenchText, val readOnly: Boolean,
    val needsCliSetup: Boolean = false)
internal data class ThreadHistory(val response: JsonObject, val readOnly: Boolean)
private const val HISTORY_TURN_LIMIT = 60

internal suspend fun CodexClient.loadThreadHistory(id: String): ThreadHistory {
    var readOnly = false
    suspend fun fetch(includeTurns: Boolean): JsonObject {
        if (!readOnly) {
            try {
                return request("thread/resume", json("threadId" to id, "excludeTurns" to !includeTurns))
            } catch (error: CodexRpcException) {
                // 另一个客户端持有写入权时仍可读取记录，不接管它的轮次或审批。
                if (error.message?.contains("already has an active writer", ignoreCase = true) != true) throw error
                readOnly = true
            }
        }
        return request("thread/read", json("threadId" to id, "includeTurns" to includeTurns))
    }

    var result = fetch(false)
    val thread = result.obj("thread")
    check(thread.str("id") == id) { ui("返回的任务与所选任务不匹配") }
    if (thread.arr("turns").isEmpty) {
        // 可写的活动任务必须用同一次响应还原轮次与运行状态。
        val active = !readOnly && thread.obj("status").str("type") == "active"
        val turns = if (active) null else try {
            val page = json("threadId" to id, "sortDirection" to "desc",
                "limit" to HISTORY_TURN_LIMIT, "itemsView" to "full")
            result.str("turnsBackwardsCursor").takeIf(String::isNotBlank)?.let { page.addProperty("cursor", it) }
            request("thread/turns/list", page).arr("data").objects()
        } catch (error: CodexRpcException) {
            if (error.code != -32601 && error.code != -32602) throw error
            null
        }
        if (turns == null || (readOnly && turns.isEmpty())) {
            result = fetch(true)
            check(result.obj("thread").str("id") == id) { ui("返回的任务与所选任务不匹配") }
        } else {
            thread.add("turns", JsonArray().apply { turns.asReversed().forEach(::add) })
        }
    }
    return ThreadHistory(result, readOnly)
}

private enum class TurnOutcome(val title: WorkbenchText) {
    COMPLETED(localizedText("本轮完成")), INTERRUPTED(localizedText("本轮已停止")),
    FAILED(localizedText("本轮失败")), UNCONFIRMED(localizedText("本轮已结束"));

    companion object {
        fun from(status: String) = when (status) {
            "completed" -> COMPLETED
            "interrupted" -> INTERRUPTED
            "failed" -> FAILED
            else -> UNCONFIRMED
        }
    }
}

internal class TurnReference {
    private var eventId: String? = null
    private var replyId: String? = null
    private var waitingForReply = false
    private var earlyCompletion: JsonObject? = null
    private var finishedIds = emptySet<String>()
    val activeId: String? get() = eventId ?: replyId

    fun matches(id: String): Boolean = id.isNotBlank() && (id == eventId || id == replyId)

    fun requestSent() {
        waitingForReply = true
        earlyCompletion = null
    }

    fun started(id: String): Boolean {
        if (id.isBlank() || id in finishedIds || id == eventId) return false
        eventId = id
        return true
    }

    fun acknowledged(turn: JsonObject): JsonObject? {
        val id = turn.str("id")
        if (!waitingForReply || id.isBlank() || id in finishedIds) return null
        waitingForReply = false
        // 旧版 Codex 的内联审阅可能用另一个编号发出 turn/started，结束时仍使用响应编号。
        replyId = id
        return earlyCompletion?.takeIf { it.str("id") == id }.also { earlyCompletion = null }
    }

    fun isCurrentCompletion(turn: JsonObject): Boolean {
        val id = turn.str("id")
        if (id.isBlank() || id in finishedIds) return false
        if (matches(id)) return true
        if (waitingForReply) earlyCompletion = turn
        return false
    }

    fun requestFinished() {
        waitingForReply = false
        earlyCompletion = null
    }

    fun finish() {
        if (activeId != null) finishedIds = listOfNotNull(eventId, replyId).toSet()
        eventId = null
        replyId = null
        requestFinished()
    }

    fun reset() {
        finish()
        finishedIds = emptySet()
    }
}

@Service(Service.Level.PROJECT)
internal class ChatSession(private val project: Project, private val scope: CoroutineScope) : Disposable {
    val cwd: Path? get() = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
    private val properties = PropertiesComponent.getInstance(project)
    private val connectionMutex = Mutex()
    private val steerMutex = Mutex()
    private var client: CodexClient? = null
    private var clientPath: Path? = null
    private var workbenchVisible = false
    private var modelRequest: Job? = null
    private var prediction: NextMessageRequest? = null
    private var signingIn = false
    private val idleTimer = Timer(CODEX_IDLE_TIMEOUT_MS) { releaseIdleClient() }.apply { isRepeats = false }
    private var threadId: String? = null
    private val turn = TurnReference()
    private val turnId: String? get() = turn.activeId
    private var starting = false
    private var stopping = false
    private var interruptSent = false
    private var serverActive = false
    private var nonSteerable = false
    private var turnRevision = 0L
    private var statusRefresh: Job? = null
    var historyLoading = false
        private set
    var historyIssue: HistoryIssue? = null
        private set
    val canSendToThread: Boolean get() = !historyLoading && historyIssue == null
    private var holdQueue = false
    private var submittedModel = ""
    var modelDefault = ""
        private set
    var effortDefault = ""
        private set
    var tierDefault = ""
        private set
    @Volatile var foregroundTaskRunning = false
        private set
    private var turnStartedNanos = 0L
    private var receivedWork = false
    private val messages = LinkedHashMap<String, ChatEntry>()
    private val turnEdits = LinkedHashMap<String, List<ChangedFile>>()
    private var turnDiff: String? = null
    private val outgoing = ArrayDeque<Submission>()
    private val pendingSteers = ArrayDeque<Submission>()
    var insertingQueuedId: String? = null
        private set
    private val approvals = LinkedHashMap<String, ServerMessage>()
    var view: ChatPanel? = null
    private var account = WorkbenchText("")
    val accounts: String get() = account.toString()
    var modelCatalog: List<JsonObject> = emptyList()
        private set
    var tokenUsage = ""
        private set
    var plan = ""
        private set
    var reviewDiffs = emptyMap<String, ReviewDiff>()
        private set
    var revertingPatch = false
        private set
    var failedDraft: Submission? = null
        private set
    private var threadTitle = ""
    val title: String get() = threadTitle.ifBlank { ui("新任务") }
    private var statusText = localizedText("使用时自动连接 Codex")
    val status: String get() = statusText.toString()
    var composerError: WorkbenchText? = null
        private set

    private var visibleStart: Submission? = null
    private val awaitingEcho = linkedMapOf<String, JsonArray>()
    private val confirmedInputKeys = mutableMapOf<String, String>()
    val entries: List<ChatEntry>
        get() = messages.values.toList().let { visible ->
            if (visibleStart != null && running && !receivedWork && !stopping) {
                visible + ChatEntry("local:send-status", "progress", "Codex", status, done = false)
            } else visible
        }
    val activeModel: String get() = submittedModel.ifBlank { modelDefault }
    val queued: List<Submission> get() = outgoing.toList()
    val firstApproval: ServerMessage? get() = approvals.values.firstOrNull()
    val running: Boolean get() = starting || serverActive || turnId != null
    val elapsedSeconds: Long get() = if (running && turnStartedNanos != 0L) {
        (System.nanoTime() - turnStartedNanos) / 1_000_000_000L
    } else 0
    val busy: Boolean get() = running || historyLoading || revertingPatch || insertingQueuedId != null
    val hasThread: Boolean get() = threadId != null
    val canSteer: Boolean get() = running && !stopping && !nonSteerable
    val canInsertNow: Boolean get() = canSteer && turnId != null
    val canInsertQueuedNow: Boolean get() = canInsertNow && threadId != null && insertingQueuedId == null
    val canStop: Boolean get() = running && !stopping
    val queuePaused: Boolean get() = holdQueue
    val connected: Boolean get() = client?.alive == true
    val needsLogin: Boolean get() = account.value == "Codex 尚未登录"
    val lastThreadId: String? get() = properties.getValue(RECENT_THREAD)

    fun windowVisibilityChanged(visible: Boolean) {
        if (visible == workbenchVisible || project.isDisposed) return
        workbenchVisible = visible
        if (!visible) view?.composer?.dismissSuggestion()
        updateIdleTimer()
        if (!visible || connected || busy || historyIssue?.readOnly == false) return
        // 只在窗口实际显示时恢复会话。空白工作台在首次操作时再启动进程。
        val id = threadId ?: lastThreadId ?: return
        if (canConnectCodex(project)) resume(id, threadTitle)
    }

    private val hasActiveWork: Boolean
        get() = busy || stopping || signingIn || approvals.isNotEmpty() || outgoing.isNotEmpty() || pendingSteers.isNotEmpty()

    val preventsUnload: Boolean
        get() = hasActiveWork || failedDraft != null || view?.hasDraft == true

    private val canReleaseClient: Boolean
        get() = !workbenchVisible && client != null && !hasActiveWork

    private fun updateIdleTimer() {
        if (!canReleaseClient) {
            if (idleTimer.isRunning) idleTimer.stop()
        } else if (!idleTimer.isRunning) idleTimer.start()
    }

    private fun releaseIdleClient() {
        if (project.isDisposed || !canReleaseClient) return
        val rpc = client ?: return
        if (connectionMutex.isLocked || steerMutex.isLocked || rpc.hasPendingRequests) {
            idleTimer.restart()
            return
        }
        // 在事件循环收到关闭事件前解绑，保留已显示的消息、草稿和最近会话。
        client = null
        clientPath = null
        account = WorkbenchText("")
        rpc.close()
        if (composerError == null && historyIssue == null) setStatus(localizedText("使用时自动连接 Codex"))
    }

    suspend fun ensureModels(refresh: Boolean = false) {
        val active = client?.takeIf { it.alive }
        val rpc = if (active == null || refresh) connect() else active
        if (active === rpc && (refresh || modelCatalog.isEmpty()) && modelRequest?.isActive != true) requestModels(rpc)
        modelRequest?.join()
    }

    fun modelAcceptsAudio(modelId: String): Boolean {
        val model = modelCatalog.firstOrNull {
            if (modelId.isBlank()) it.flag("isDefault") else it.str("model").ifBlank { it.str("id") } == modelId
        }
        return model?.arr("inputModalities")?.any { it.isJsonPrimitive && it.asString == "audio" } == true
    }

    fun initialize() = perform(localizedText("连接 Codex")) {
        if (!canConnectCodex(project)) {
            setStatus(localizedText("使用 Codex 前请确认数据发送权限"))
            return@perform
        }
        val previousId = lastThreadId
        if (!workbenchVisible || (!connected && threadId == null && previousId == null)) {
            setStatus(localizedText("使用时自动连接 Codex"))
            return@perform
        }
        connect()
        if (threadId == null && previousId != null && !busy && messages.isEmpty()) {
            resume(previousId, "")
        }
    }

    suspend fun predictNextMessage(exchange: CompletedExchange, model: String): String? {
        val rpc = client?.takeIf { it.alive } ?: return null
        if (busy || !workbenchVisible || !canSendToThread || !canConnectCodex(project) ||
            PredictionMode.read() != PredictionMode.MODEL) return null
        val request = NextMessageRequest()
        prediction = request
        return try {
            request.predict(rpc, cwdString(), model, exchange)
        } finally {
            if (prediction === request) prediction = null
        }
    }

    fun submit(draft: Submission, steer: Boolean) {
        if (!canConnectCodex(project)) {
            failedDraft = draft
            setStatus(localizedText("使用 Codex 前请确认数据发送权限"))
            return
        }
        if (!canSendToThread || revertingPatch) {
            failedDraft = draft
            setStatus(historyIssue?.message ?: if (revertingPatch) localizedText("本轮补丁正在还原，已保留消息") else localizedText("任务正在载入，请稍后发送"))
            return
        }
        if (steer && canSteer) {
            val current = turnId
            if (current == null) {
                showSubmission(draft)
                pendingSteers.addLast(draft)
                setStatus(localizedText("等待 Codex 开始本轮"))
            } else {
                insertAll(listOf(draft), current)
            }
            return
        }
        if (!busy && holdQueue) {
            startTurn(draft)
            return
        }
        outgoing.addLast(draft)
        if (!running && !holdQueue) sendNext()
        else if (stopping) refreshStatus(automatic = true)
        changed()
    }

    fun takeQueued(id: String): Submission? {
        if (id == insertingQueuedId) return null
        val draft = removeQueued(id) ?: return null
        changed()
        return draft
    }

    private fun removeQueued(id: String): Submission? {
        val index = outgoing.indexOfFirst { it.id == id }
        if (index < 0) return null
        val draft = outgoing.removeAt(index)
        if (outgoing.isEmpty()) holdQueue = false
        return draft
    }

    fun insertQueued(id: String) {
        if (!canInsertQueuedNow) return
        val active = turnId ?: return
        val draft = outgoing.firstOrNull { it.id == id } ?: return
        if (draft.attachments.any { it.audio } && !modelAcceptsAudio(activeModel)) return
        // 等 Codex 确认后才移除，避免收到轮次结束事件时重复发送。
        insertingQueuedId = id
        insertAll(listOf(draft), active, queuedId = id)
    }

    fun takeFailed(): Submission? {
        val draft = failedDraft
        failedDraft = null
        if (draft != null) {
            val key = "local:${draft.id}"
            awaitingEcho.remove(key)
            if (key !in confirmedInputKeys.values) messages.remove(key)
        }
        changed()
        return draft
    }

    fun resumeQueue() {
        holdQueue = false
        sendNext()
        changed()
    }

    private fun sendNext() {
        if (busy || historyIssue != null || holdQueue || outgoing.isEmpty()) return
        startTurn(outgoing.removeFirst())
    }

    // 上下文压缩期间，turn/steer 可以先返回，稍后才收到 userMessage。先用本地编号显示原文和附件。
    private fun showSubmission(draft: Submission, answer: Boolean = false): String {
        val key = "local:${draft.id}"
        val heading = if (answer) localizedText("你的回答") else localizedText("你")
        awaitingEcho[key] = draft.input
        putEntry(ChatEntry(key, "user", heading, draft.prompt, done = false, attachments = draft.attachments))
        return key
    }

    private fun confirmSubmission(draft: Submission, inserted: Boolean) {
        val key = "local:${draft.id}"
        val entry = messages[key] ?: return
        if (entry.done) return
        val heading = if (inserted) localizedText("你 · 已加入当前轮") else entry.heading
        messages[key] = entry.copy(heading = heading, done = true)
        changed()
    }

    private fun startTurn(draft: Submission) {
        clearQuestions()
        visibleStart = draft
        val localId = showSubmission(draft)
        starting = true
        submittedModel = draft.options.model
        stopping = false
        interruptSent = false
        nonSteerable = false
        turnRevision++
        turnStartedNanos = System.nanoTime()
        receivedWork = false
        plan = ""
        turnEdits.clear()
        turnDiff = null
        setStatus(if (connected) localizedText("正在提交任务") else localizedText("启动 Codex"))
        scope.launch(Dispatchers.EDT) {
            try {
                val rpc = connect()
                if (stopping) {
                    failedDraft = draft
                    markUnconfirmed(localId, "发送已取消")
                    setStatus(localizedText("发送已取消，消息已保留"))
                    return@launch
                }
                val id = threadId ?: adoptThread(rpc.request("thread/start", draft.options.threadParams(cwdString())), false)
                if (stopping) {
                    failedDraft = draft
                    markUnconfirmed(localId, "发送已取消")
                    setStatus(localizedText("发送已取消，消息已保留"))
                    return@launch
                }
                val params = draft.options.turnParams(id, cwdString(), draft.input, modelDefault, effortDefault)
                submittedModel = params.str("model")
                params.addProperty("clientUserMessageId", draft.id)
                turn.requestSent()
                val started = rpc.request("turn/start", params).obj("turn")
                if (started.str("id").isBlank()) error(ui("Codex 未返回本轮编号"))
                acceptTurnResponse(started)
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                holdQueue = outgoing.isNotEmpty()
                if (turnId == null) {
                    failedDraft = draft
                    markUnconfirmed(localId, "发送未确认")
                    setStatus(localizedText("发送需要确认。 {0}", errorText(error)), failed = true)
                } else {
                    setStatus(localizedText("Codex 已开始本轮"))
                }
            } finally {
                finishStartRequest()
            }
        }
    }

    private fun markUnconfirmed(id: String, label: String) {
        val message = messages[id] ?: return
        if (!message.done) messages[id] = message.copy(heading = localizedText(label), done = true)
    }

    private fun beginTurn(id: String) {
        if (!turn.started(id)) return
        notifyTurnStarted()
    }

    private fun acceptTurnResponse(response: JsonObject) {
        val completed = turn.acknowledged(response)
        when {
            completed != null -> completeTurn(completed)
            response.str("status") in FINAL_STATUSES -> completeTurn(response)
            turnId != null -> notifyTurnStarted()
        }
    }

    private fun notifyTurnStarted() {
        val active = turnId ?: return
        clearQuestions(exceptTurn = active)
        visibleStart?.let { confirmSubmission(it, inserted = false) }
        if (turnStartedNanos == 0L) turnStartedNanos = System.nanoTime()
        if (stopping) {
            interrupt(active)
            return
        }
        if (!receivedWork) setStatus(localizedText("已送达，等待 Codex 回复"))
        if (pendingSteers.isNotEmpty()) {
            val drafts = pendingSteers.toList()
            pendingSteers.clear()
            insertAll(drafts, active)
        }
    }

    private fun finishStartRequest() {
        turn.requestFinished()
        starting = false
        if (!running) {
            stopping = false
            nonSteerable = false
            preserveUnsentSteers()
            sendNext()
        }
        changed()
    }

    fun answerQuestion(request: QuestionRequest, answers: List<String>, options: TurnOptions, inTurn: Boolean) {
        val entry = messages[request.itemId] ?: return
        if (entry.question !== request || request.sending || !canSendToThread || revertingPatch) return
        if (inTurn != running || (inTurn && (!canInsertNow || turnId != request.turnId)) || !canConnectCodex(project)) {
            setStatus(localizedText("任务状态已变化，请重新确认答案。"), failed = true)
            return
        }
        val reply = request.reply(answers)
        if (containsLikelyCredential(reply)) {
            setStatus(localizedText("检测到可能的凭据。请移除敏感内容后再发送，草稿已保留。"), failed = true)
            return
        }
        // 答案单独提交，不能带上输入框里的未发送文字和附件，也不能自动排到另一轮。
        val draft = Submission(answers.joinToString("\n"), composeInput(reply, emptyList()), options)
        if (inTurn) {
            messages[entry.id] = entry.copy(question = request.copy(sending = true))
            insertAll(listOf(draft), request.turnId, question = request)
        } else {
            startTurn(draft)
        }
    }

    private fun clearQuestions(exceptTurn: String? = null) {
        for ((id, entry) in messages) {
            if (entry.question != null && entry.question.turnId != exceptTurn) messages[id] = entry.copy(question = null)
        }
    }

    private fun insertAll(drafts: List<Submission>, activeTurn: String, queuedId: String? = null,
        question: QuestionRequest? = null) {
        val id = threadId ?: return
        for (draft in drafts) showSubmission(draft, answer = question != null)
        if (turnId == activeTurn) setStatus(localizedText("正在插入本轮"))
        scope.launch(Dispatchers.EDT) {
            var sent = 0
            var requested = false
            try {
                steerMutex.withLock {
                    val rpc = client?.takeIf { it.alive } ?: error(ui("Codex 连接已断开"))
                    for (draft in drafts) {
                        if (turnId != activeTurn || threadId != id || !canSteer) error(ui("原轮次已经结束"))
                        requested = true
                        rpc.request("turn/steer", json("threadId" to id, "expectedTurnId" to activeTurn,
                            "clientUserMessageId" to draft.id, "input" to draft.input))
                        sent++
                        confirmSubmission(draft, inserted = question == null)
                    }
                }
                if (queuedId != null) removeQueued(queuedId)
                if (question != null && threadId == id) {
                    val entry = messages[question.itemId]
                    if (entry?.question?.sending == true) {
                        messages[entry.id] = entry.copy(question = null)
                        changed()
                    }
                }
                if (turnId == activeTurn) setStatus(localizedText("消息已加入当前轮"))
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (threadId != id || sent >= drafts.size) return@launch
                val failed = drafts[sent]
                val key = "local:${failed.id}"
                // 若回显先于 RPC 错误到达，已收到的消息不能再进入重发列表。
                val unsent = drafts.drop(sent + 1)
                if (unsent.isNotEmpty()) returnToQueue(unsent)
                if (key in confirmedInputKeys.values) {
                    if (queuedId != null) removeQueued(queuedId)
                    if (turnId == activeTurn) setStatus(localizedText("消息已加入当前轮"))
                    return@launch
                }
                if (question != null || queuedId != null || !requested || error is CodexRpcException) awaitingEcho.remove(key)
                if (question != null || queuedId != null) messages.remove(key)
                if (question != null) {
                    val entry = messages[question.itemId]
                    if (entry?.question?.sending == true) {
                        messages[entry.id] = entry.copy(question = question)
                        setStatus(localizedText("插入未确认。 {0}", errorText(error)), failed = true)
                    }
                } else if (queuedId != null) {
                    // 请求发出后断线或超时，当前轮可能已收到，先暂停自动重发。
                    if (requested && error !is CodexRpcException) holdQueue = true
                    setStatus(localizedText("插入未确认，消息仍在队列中。 {0}", errorText(error)), failed = true)
                } else {
                    failedDraft?.let { returnToQueue(listOf(it)) }
                    failedDraft = failed
                    markUnconfirmed(key, "发送未确认")
                    setStatus(localizedText("插入未确认。 {0}", errorText(error)), failed = true)
                }
            } finally {
                if (queuedId != null) {
                    insertingQueuedId = null
                    sendNext()
                    changed()
                }
            }
        }
    }

    fun stop() {
        if (!canStop) return
        stopping = true
        holdQueue = true
        setStatus(localizedText("正在停止本轮"))
        turnId?.let(::interrupt)
    }

    private fun interrupt(activeTurn: String) {
        val id = threadId ?: return
        val revision = turnRevision
        if (interruptSent) return
        interruptSent = true
        perform(localizedText("停止本轮")) {
            try {
                client?.request("turn/interrupt", json("threadId" to id, "turnId" to activeTurn))
            } catch (error: Exception) {
                if (revision != turnRevision) return@perform
                stopping = false
                interruptSent = false
                throw error
            } finally {
                if (revision == turnRevision && running) refreshStatus(automatic = true)
                changed()
            }
        }
    }

    fun refreshStatus() {
        val issue = historyIssue
        if (issue != null) resume(issue.threadId, "") else refreshStatus(automatic = false)
    }

    private fun refreshStatus(automatic: Boolean) {
        val id = threadId ?: return
        val rpc = client?.takeIf { it.alive } ?: return
        val revision = turnRevision
        if (statusRefresh?.isActive == true) return
        statusRefresh = scope.launch(Dispatchers.EDT) {
            if (automatic) delay(240) // 正常情况下 idle 后面紧跟同一轮的结束事件。
            if (client !== rpc || threadId != id || turnRevision != revision || starting) return@launch
            if (automatic && !running && !stopping && outgoing.isEmpty()) return@launch
            try {
                val state = rpc.request("thread/read", json("threadId" to id, "includeTurns" to false), 4_000)
                    .obj("thread").obj("status").str("type")
                if (client !== rpc || threadId != id || turnRevision != revision || starting) return@launch
                when (state) {
                    "idle" -> {
                        val outcome = if (stopping) TurnOutcome.INTERRUPTED else TurnOutcome.UNCONFIRMED
                        finishActiveTurn(turnId, outcome, if (stopping) outcome.title else localizedText("准备就绪"))
                    }
                    "active" -> {
                        serverActive = true
                        if (!automatic) setStatus(if (stopping) localizedText("正在停止本轮") else localizedText("Codex 正在工作"))
                        changed()
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (!automatic && turnRevision == revision) setStatus(localizedText("无法刷新状态。 {0}", errorText(error)))
            }
        }
    }

    fun newChat() {
        if (busy || outgoing.isNotEmpty()) return
        threadId = null
        threadTitle = ""
        holdQueue = false
        properties.unsetValue(RECENT_THREAD)
        resetView()
        setStatus(if (connected) localizedText("准备就绪") else localizedText("使用时自动连接 Codex"))
    }

    suspend fun history(): List<JsonObject> {
        val rpc = client?.takeIf { it.alive } ?: connect()
        return rpc.request("thread/list", json("cwd" to cwdString(), "limit" to 75, "archived" to false))
            .arr("data").objects()
    }

    suspend fun mcpServers(): List<JsonObject> {
        val rpc = client?.takeIf { it.alive } ?: connect()
        return rpc.request("mcpServerStatus/list", json("limit" to 50)).arr("data").objects()
    }

    fun resume(id: String, name: String) {
        if (busy || outgoing.isNotEmpty() || (id == threadId && historyIssue == null && connected)) return
        if (!confirmCodexData(project)) return
        historyLoading = true
        setStatus(if (name.isBlank()) localizedText("正在载入任务…") else localizedText("正在载入任务 {0}", name))
        perform(localizedText("载入任务")) {
            try {
                val history = (client?.takeIf { it.alive } ?: connect()).loadThreadHistory(id)
                adoptThread(history.response, true, history.readOnly)
                if (threadTitle.isBlank()) threadTitle = name.ifBlank { ui("未命名任务") }
                if (!running) setStatus(if (history.readOnly) localizedText("只读查看") else localizedText("准备就绪"))
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                // 切换失败时不能把新草稿发给仍显示的上一个任务。
                val detail = if (error is CodexUnavailable) localizedText(error.messageKey) else errorText(error)
                val message = localizedText("{0}失败。 {1}", localizedText("载入任务"), detail)
                historyIssue = HistoryIssue(id, message, readOnly = false, needsCliSetup = error is CodexUnavailable)
                setStatus(message)
            } finally {
                historyLoading = false
                changed(updateControls = true)
            }
        }
    }

    fun fork() {
        val id = threadId ?: return
        if (busy || outgoing.isNotEmpty() || historyIssue?.readOnly == false || !confirmCodexData(project)) return
        historyLoading = true
        setStatus(localizedText("正在建立任务分支…"))
        perform(localizedText("建立任务分支")) {
            try {
                val result = connect().request("thread/fork", json("threadId" to id, "excludeTurns" to false))
                check(result.obj("thread").str("id") != id) { ui("未能创建独立分支") }
                adoptThread(result, true)
                setStatus(localizedText("已建立任务分支"))
            } finally {
                historyLoading = false
                changed()
            }
        }
    }

    fun rename(name: String) {
        val id = threadId ?: return
        if (!canSendToThread || name.isBlank()) return
        perform(localizedText("重命名任务")) {
            connect().request("thread/name/set", json("threadId" to id, "name" to name))
            if (threadId == id) threadTitle = name
            changed()
        }
    }

    fun archive() {
        val id = threadId ?: return
        if (busy || historyIssue != null || outgoing.isNotEmpty()) return
        perform(localizedText("归档任务")) {
            connect().request("thread/archive", json("threadId" to id))
            if (threadId == id) newChat()
        }
    }

    fun review(options: TurnOptions) {
        val changes = ChangeListManager.getInstance(project)
        if (changes.allChanges.any { change ->
                listOfNotNull(change.beforeRevision, change.afterRevision).any { isSensitiveCodexPath(it.file.path) }
            } || changes.unversionedFilesPaths.any { isSensitiveCodexPath(it.path) }) {
            setStatus(localizedText("未提交的改动包含敏感文件，已阻止整仓审阅。"))
            return
        }
        runTurnCommand("review/start", options, localizedText("代码审阅"),
            json("target" to json("type" to "uncommittedChanges"), "delivery" to "inline"))
    }

    fun compact(options: TurnOptions) = runTurnCommand("thread/compact/start", options, localizedText("压缩上下文"))

    fun manageDataConsent() {
        if (!canConnectCodex(project)) {
            if (confirmCodexData(project)) initialize()
            return
        }
        if (busy) {
            setStatus(localizedText("请先停止当前任务，再撤回数据授权。"))
            return
        }
        if (Messages.showYesNoDialog(project,
                ui("撤回此项目的数据发送授权并断开 Codex？"), ui("Codex 数据与隐私"),
                ui("撤回授权"), ui("取消"), Messages.getQuestionIcon()) != Messages.YES) return
        view?.composer?.dismissSuggestion()
        properties.unsetValue(PROJECT_DATA_CONSENT)
        project.getServiceIfCreated(InlineCodexSession::class.java)?.cancelSuggestion()
        val previous = client
        previous?.close()
        setStatus(localizedText("使用 Codex 前请确认数据发送权限"))
    }

    private fun runTurnCommand(method: String, options: TurnOptions, label: WorkbenchText, params: JsonObject = JsonObject()) {
        if (busy || historyIssue != null || outgoing.isNotEmpty()) return
        if (!confirmCodexData(project)) return
        visibleStart = null
        starting = true
        stopping = false
        interruptSent = false
        nonSteerable = true
        turnRevision++
        turnStartedNanos = System.nanoTime()
        receivedWork = false
        turnEdits.clear()
        turnDiff = null
        setStatus(label)
        perform(label) {
            try {
                val rpc = connect()
                if (stopping) {
                    setStatus(localizedText("已取消"))
                    return@perform
                }
                val id = threadId ?: adoptThread(rpc.request("thread/start", options.threadParams(cwdString())), false)
                if (stopping) {
                    setStatus(localizedText("已取消"))
                    return@perform
                }
                params.addProperty("threadId", id)
                nonSteerable = true
                turn.requestSent()
                val started = rpc.request(method, params).obj("turn")
                if (started.str("id").isNotBlank()) acceptTurnResponse(started)
            } finally {
                finishStartRequest()
            }
        }
    }

    fun getInformation(method: String, params: JsonObject = JsonObject(), onFailure: (() -> Unit)? = null,
                       show: (JsonObject) -> Unit) =
        perform(localizedText("读取 Codex 配置"), onFailure) { show(connect().request(method, params)) }

    fun reversePatch(diff: ReviewDiff) {
        if (busy || reviewDiffs[diff.entryId] !== diff || !diff.canReverse || diff.remaining.isEmpty() ||
            !verifySavedFiles(project)) return
        if (Messages.showYesNoDialog(project, ui("恢复此轮中剩余的 Codex 改动？"), ui("还原本轮"),
                ui("还原本轮"), ui("取消"), Messages.getQuestionIcon()) != Messages.YES) return
        applyRestore(diff, diff.remaining.joinToString("") { it.text() }, emptyList(), diff.remaining)
    }

    fun reverseFile(diff: ReviewDiff, path: String) {
        val base = cwd ?: return
        if (busy || reviewDiffs[diff.entryId] !== diff) return
        val key = reviewPath(path, base)
        val file = diff.remaining.firstOrNull { it.path == key }
        if (file != null) {
            confirmFileRestore(base, diff, file)
            return
        }
        val steps = diff.historicalSteps[key] ?: return
        if (!verifySavedFiles(project, setOf(base.resolve(key).normalize()))) return
        setStatus(localizedText("正在比对文件的历史改动"))
        perform(localizedText("比对历史改动")) {
            val combined = withContext(Dispatchers.IO) { compareHistoricalEdits(base, steps) }
            if (busy || reviewDiffs[diff.entryId] !== diff) return@perform
            val prepared = diff.copy(
                patch = diff.patch + combined.text(),
                remaining = diff.remaining + combined,
                historicalSteps = diff.historicalSteps - key,
            )
            reviewDiffs = reviewDiffs + (diff.entryId to prepared)
            setStatus(localizedText("已生成文件恢复预览"))
            confirmFileRestore(base, prepared, combined)
        }
    }

    private fun confirmFileRestore(base: Path, diff: ReviewDiff, file: RestoreFilePatch) {
        val paths = listOfNotNull(file.path, file.previousPath).mapTo(HashSet()) { base.resolve(it).normalize() }
        val dialog = FileRestoreDialog(project, file)
        if (!dialog.showAndGet() || !verifySavedFiles(project, paths)) return
        val text = file.text(dialog.selection).takeIf(String::isNotBlank) ?: return
        val remaining = diff.remaining.flatMap { candidate ->
            if (candidate !== file) listOf(candidate)
            else if (!file.canSelectHunks) emptyList()
            else file.hunks.filterNot { it.id in dialog.selection }.takeIf { it.isNotEmpty() }
                ?.let { listOf(file.copy(hunks = it)) }.orEmpty()
        }
        applyRestore(diff, text, remaining, listOf(file))
    }

    private fun applyRestore(diff: ReviewDiff, patch: String, remaining: List<RestoreFilePatch>, targets: List<RestoreFilePatch>) {
        val base = cwd ?: return
        if (busy || reviewDiffs[diff.entryId] !== diff) return
        revertingPatch = true
        setStatus(localizedText("正在恢复所选改动"))
        perform(localizedText("恢复改动")) {
            try {
                withContext(Dispatchers.IO) { applyReversePatch(base, patch, targets) }
                reviewDiffs = reviewDiffs + (diff.entryId to diff.copy(remaining = remaining))
                LocalFileSystem.getInstance().refresh(true)
                setStatus(localizedText("已恢复所选改动"))
            } finally {
                revertingPatch = false
                sendNext()
                changed()
            }
        }
    }

    fun signIn(open: (String) -> Unit) = perform(localizedText("登录 Codex")) {
        val result = connect().request("account/login/start", json("type" to "chatgpt"))
        val url = result.str("authUrl")
        if (url.isBlank()) error(ui("Codex 未提供登录地址"))
        open(url)
        signingIn = true
        setStatus(localizedText("请在浏览器中完成 ChatGPT 登录"))
    }

    fun answer(request: ServerMessage, result: JsonObject) {
        val id = request.id ?: return
        if (!approvals.containsKey(id.toString())) return
        perform(localizedText("回复 Codex")) {
            val activeClient = client ?: error(ui("Codex 连接已断开"))
            activeClient.respond(id, result)
            approvals.remove(id.toString())
            changed()
        }
    }

    private suspend fun connect(): CodexClient = connectionMutex.withLock {
        check(canConnectCodex(project)) { ui("使用 Codex 前请确认数据发送权限") }
        val existing = client?.takeIf { it.alive }
        val projectPath = cwd ?: error(ui("请打开本地项目"))
        val path = withContext(Dispatchers.IO) { codexLocation().requirePath() }
        if (existing != null && (running || clientPath == path)) return@withLock existing
        existing?.close()
        modelRequest?.cancel()
        modelCatalog = emptyList()
        val rpc = CodexClient.open(path, projectPath)
        client = rpc
        clientPath = path
        signingIn = false
        updateIdleTimer()
        scope.launch(Dispatchers.EDT) {
            var sliceStarted = System.nanoTime()
            for (message in rpc.events) {
                if (client !== rpc) break
                handle(rpc, message)
                // 流式回包积压时给按钮、输入与绘制事件留下处理时间。
                if (System.nanoTime() - sliceStarted >= 8_000_000L) {
                    yield()
                    sliceStarted = System.nanoTime()
                }
            }
            if (client === rpc && !project.isDisposed) {
                client = null
                signingIn = false
                if (running && outgoing.isNotEmpty()) holdQueue = true
                retainTurnChanges(turnId, TurnOutcome.UNCONFIRMED, turnEdits.values.flatten(), turnDiff)
                turnEdits.clear()
                turnDiff = null
                turn.finish()
                turnRevision++
                serverActive = false
                stopping = false
                interruptSent = false
                nonSteerable = false
                approvals.clear()
                clearQuestions()
                preserveUnsentSteers()
                setStatus(localizedText("Codex 连接已断开"))
            }
        }
        // 切换任务、重试和创建分支各自有目标，重连时不要先申请旧会话的写入权。
        if (canSendToThread) threadId?.let { id ->
            val restored = rpc.request("thread/resume", json("threadId" to id, "excludeTurns" to false))
            adoptThread(restored, true)
        }
        if (!running && !historyLoading) setStatus(localizedText("准备就绪"))
        scope.launch(Dispatchers.EDT) {
            val state = accountText(rpc)
            if (client === rpc) {
                account = state
                changed()
            }
        }
        requestModels(rpc)
        return@withLock rpc
    }

    private fun requestModels(rpc: CodexClient) {
        modelRequest = scope.launch(Dispatchers.EDT) {
            val models = runCatching { rpc.request("model/list", json("limit" to 50)).arr("data").objects() }.getOrNull()
            if (client === rpc && models != null) {
                modelCatalog = models.filterNot { it.flag("hidden") }
                commitModelIds = modelCatalog.map { it.str("model").ifBlank { it.str("id") } }
                    .filter(String::isNotBlank).distinct()
                changed()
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

    private fun adoptThread(result: JsonObject, history: Boolean, readOnly: Boolean = false): String {
        val thread = result.obj("thread")
        val id = thread.str("id")
        if (id.isBlank()) error(ui("Codex 未返回任务编号"))
        val previousReviews = if (id == threadId) reviewDiffs else emptyMap()
        if (history) {
            val unconfirmed = failedDraft?.takeIf { id == threadId }
            resetView()
            failedDraft = unconfirmed
        }
        threadId = id
        if (readOnly) historyIssue = HistoryIssue(id, localizedText("其他窗口正在使用此对话，现在只能查看。可重试连接，或在新分支中继续。"), readOnly = true)
        threadTitle = thread.str("name").ifBlank { thread.str("preview").lineSequence().firstOrNull().orEmpty().take(60) }
        modelDefault = result.str("model").ifBlank { thread.str("model") }
        effortDefault = result.str("reasoningEffort").ifBlank { thread.str("reasoningEffort") }
        tierDefault = result.str("serviceTier").ifBlank { thread.str("serviceTier") }
        properties.setValue(RECENT_THREAD, id)
        if (history) {
            val recent = thread.arr("turns").objects().takeLast(HISTORY_TURN_LIMIT)
            for (record in recent) {
                val items = record.arr("items").objects()
                val canReply = !readOnly && record === recent.last() && record.str("status") in setOf("completed", "inProgress")
                // 一轮可能包含多个独立问题。结构化回答只关闭对应问题，旧版手动输入仍作为分界。
                val lastUser = if (!canReply) items.size else items.indexOfLast {
                    it.str("type") == "userMessage" && readQuestionReply(readSentUserInput(it.arr("content")).text) == null
                }
                for ((index, item) in items.withIndex()) {
                    val questionTurn = if (index > lastUser) record.str("id") else ""
                    readItem(item, true, false, questionTurn)
                }
                if (record.str("status") in FINAL_STATUSES) {
                    val turn = record.str("id")
                    retainTurnChanges(turn, TurnOutcome.from(record.str("status")), items.flatMap(::readChangedFiles))
                    previousReviews["turn-changes:$turn"]?.let { reviewDiffs = reviewDiffs + (it.entryId to it) }
                }
            }
            serverActive = !readOnly && thread.obj("status").str("type") == "active"
            if (serverActive) {
                recent.lastOrNull()?.takeIf { it.str("status") == "inProgress" }?.let { current ->
                    val items = current.arr("items").objects()
                    nonSteerable = items.any { it.str("type") == "enteredReviewMode" }
                    for (item in items) {
                        val changes = readChangedFiles(item)
                        if (changes.isNotEmpty()) turnEdits[item.str("id")] = changes
                    }
                    beginTurn(current.str("id"))
                }
            }
        }
        changed()
        return id
    }

    private suspend fun handle(rpc: CodexClient, message: ServerMessage) {
        val p = message.params
        if (message.id != null) {
            if (historyIssue != null || p.str("threadId") != threadId || !ApprovalResponses.supported(message.method)) {
                runCatching { rpc.reject(message.id, -32601, "This client cannot display the requested interaction.") }
                return
            }
            approvals[message.id.toString()] = message
            changed()
            return
        }
        if (message.method in setOf("account/updated", "account/login/completed")) {
            if (message.method == "account/login/completed") signingIn = false
            modelRequest?.cancel()
            requestModels(rpc)
            scope.launch(Dispatchers.EDT) {
                val state = accountText(rpc)
                if (client === rpc) {
                    account = state
                    changed()
                }
            }
            return
        }
        // 预测与聊天复用连接，临时会话的事件不能改变当前任务状态。
        if (message.method == "turn/completed") prediction?.receive(p)
        if (historyIssue != null || (p.str("threadId").isNotBlank() && p.str("threadId") != threadId)) return
        when (message.method) {
            "turn/started" -> beginTurn(p.obj("turn").str("id"))
            "turn/completed" -> completeTurn(p.obj("turn"))
            "thread/status/changed" -> when (p.obj("status").str("type")) {
                "active" -> serverActive = true
                "idle" -> if (running || stopping) refreshStatus(automatic = true)
            }
            "item/started", "item/completed" -> {
                val item = p.obj("item")
                if (item.str("type") == "enteredReviewMode") nonSteerable = true
                if (turn.matches(p.str("turnId"))) when (item.str("type")) {
                    "commandExecution" -> showWork(localizedText("Codex 正在执行命令"))
                    "fileChange" -> showWork(localizedText("Codex 正在处理文件改动"))
                    "agentMessage" -> if (item.str("text").isNotBlank()) showWork(localizedText("Codex 正在回复"))
                }
                val current = turn.matches(p.str("turnId"))
                readItem(item, message.method == "item/completed", current, if (current) turnId.orEmpty() else "")
            }
            "item/agentMessage/delta" -> {
                if (turn.matches(p.str("turnId")) && p.str("delta").isNotBlank()) showWork(localizedText("Codex 正在回复"))
                delta(p, "answer", WorkbenchText("Codex"))
            }
            "item/plan/delta" -> delta(p, "plan", localizedText("计划"))
            "item/commandExecution/outputDelta" -> delta(p, "command", localizedText("终端命令"))
            "item/fileChange/outputDelta" -> delta(p, "tool", localizedText("文件变更"))
            "item/autoApprovalReview/started", "item/autoApprovalReview/completed" ->
                ApprovalResponses.reviewEntry(p)?.let { messages[it.id] = it }
            "turn/diff/updated" -> if (turn.matches(p.str("turnId"))) turnDiff = p.str("diff").takeIf(String::isNotBlank)
            "turn/plan/updated" -> plan = p.arr("plan").objects().joinToString("\n") {
                val mark = when (it.str("status")) { "completed" -> "✓"; "inProgress" -> "›"; else -> "·" }
                "$mark ${it.str("step")}"
            }
            "thread/name/updated" -> if (p.str("threadName").isNotBlank()) threadTitle = p.str("threadName")
            "thread/tokenUsage/updated" -> {
                val usage = p.obj("tokenUsage")
                val used = usage.obj("last").number("totalTokens")
                val max = usage.number("modelContextWindow")
                tokenUsage = if (max > 0) "%,d / %,d".format(used, max) else "%,d tokens".format(used)
            }
            "serverRequest/resolved" -> approvals.remove(p.get("requestId")?.toString())
            "error" -> setStatus(p.obj("error").str("message").takeIf(String::isNotBlank)?.let { WorkbenchText(it) }
                ?: localizedText("Codex 报告错误"), failed = true)
            else -> return
        }
        changed()
    }

    private fun completeTurn(completed: JsonObject) {
        if (!turn.isCurrentCompletion(completed)) return
        completed.arr("items").objects().forEach { readItem(it, true, questionTurn = completed.str("id")) }
        val outcome = TurnOutcome.from(completed.str("status"))
        val failure = completed.obj("error").str("message").takeIf { outcome == TurnOutcome.FAILED && it.isNotBlank() }
        val message = failure?.let { WorkbenchText(it) } ?: outcome.title
        val draft = visibleStart
        val model = activeModel
        val hasChanges = turnEdits.isNotEmpty() || !turnDiff.isNullOrBlank()
        val suggest = outcome == TurnOutcome.COMPLETED && !stopping && !nonSteerable && workbenchVisible &&
            outgoing.isEmpty() && pendingSteers.isEmpty() && failedDraft == null && messages.values.none { it.question != null }
        finishActiveTurn(completed.str("id"), outcome, message)
        if (!suggest || draft == null || busy || !canSendToThread) return
        val exchange = completedExchange(draft, messages.values, hasChanges) ?: return
        view?.offerNextMessage(exchange, model)
    }

    private fun finishActiveTurn(id: String?, outcome: TurnOutcome, message: WorkbenchText) {
        if (outcome != TurnOutcome.COMPLETED) clearQuestions()
        awaitingEcho.clear()
        val hadChanges = turnEdits.isNotEmpty() || turnDiff != null
        retainTurnChanges(id, outcome, turnEdits.values.flatten(), turnDiff)
        turnEdits.clear()
        turnDiff = null
        turn.finish()
        submittedModel = ""
        turnStartedNanos = 0
        receivedWork = false
        turnRevision++
        serverActive = false
        stopping = false
        interruptSent = false
        nonSteerable = false
        approvals.clear()
        preserveUnsentSteers()
        if (outgoing.isEmpty()) holdQueue = false
        setStatus(message, failed = outcome == TurnOutcome.FAILED)
        if (hadChanges) LocalFileSystem.getInstance().refresh(true)
        sendNext()
    }

    private fun preserveUnsentSteers() {
        if (pendingSteers.isNotEmpty()) {
            returnToQueue(pendingSteers)
            pendingSteers.clear()
        }
    }

    private fun returnToQueue(drafts: Collection<Submission>) {
        for (draft in drafts) {
            val key = "local:${draft.id}"
            awaitingEcho.remove(key)
            messages.remove(key)
        }
        outgoing.addAll(0, drafts)
        holdQueue = true
    }

    private fun delta(data: JsonObject, kind: String, fallbackTitle: WorkbenchText) {
        val id = data.str("itemId")
        if (id.isBlank()) return
        val old = messages[id] ?: ChatEntry(id, kind, fallbackTitle, "", false)
        messages[id] = old.copy(text = (old.text + data.str("delta")).takeLast(MAX_TEXT), done = false)
    }

    private fun readItem(item: JsonObject, done: Boolean, includeChanges: Boolean = true, questionTurn: String = "") {
        val serverId = item.str("id")
        if (serverId.isBlank()) return
        val id = if (item.str("type") == "userMessage") {
            val clientId = item.str("clientId")
            // 同一条消息可能多次回传。旧 CLI 缺少 clientId 时，按提交顺序只匹配尚未回显的输入。
            val optimisticKey = confirmedInputKeys[serverId] ?: when {
                serverId in messages -> null
                clientId.isNotBlank() -> "local:$clientId".takeIf { it in messages }
                else -> awaitingEcho.entries.firstOrNull { (_, input) -> input == item.arr("content") }?.key
            }
            if (optimisticKey != null) {
                awaitingEcho.remove(optimisticKey)
                confirmedInputKeys[serverId] = optimisticKey
                if (failedDraft?.let { "local:${it.id}" } == optimisticKey) failedDraft = null
            }
            optimisticKey ?: serverId
        } else serverId
        val previous = messages[id]?.text.orEmpty()
        val entry = when (item.str("type")) {
            "userMessage" -> {
                val (rawText, attachments) = readSentUserInput(item.arr("content"))
                val reply = readQuestionReply(rawText)
                if (reply != null) {
                    val prompt = messages[reply.itemId]
                    if (prompt?.question != null) messages[prompt.id] = prompt.copy(question = null)
                }
                val text = reply?.text ?: rawText
                if (threadTitle.isBlank()) threadTitle = text.lineSequence().firstOrNull().orEmpty().take(60)
                val heading = if (reply != null) localizedText("你的回答") else localizedText("你")
                val local = messages[id]?.takeIf { id.startsWith("local:") }
                ChatEntry(id, "user", heading, local?.text ?: text, attachments = local?.attachments ?: attachments)
            }
            "agentMessage" -> {
                // turn/completed 可能重放同一条问题，不能重置选择或重新启用已回答的问题。
                val old = messages[id]
                val question = if (done && old?.done != true) readQuestions(item, questionTurn) else old?.question
                ChatEntry(id, "answer", WorkbenchText("Codex"), item.str("text").ifBlank { previous }, done, question = question)
            }
            "plan" -> ChatEntry(id, "plan", localizedText("计划"), item.str("text").ifBlank { previous }, done)
            "commandExecution" -> {
                val output = item.str("aggregatedOutput").ifBlank { previous }
                val detail = if (done && output.contains("CreateProcessAsUserW failed: 740")) {
                    ui("Windows 沙箱无法启动这条命令（错误 740）。\n{0}", output)
                } else output
                ChatEntry(id, "command", item.str("command"), detail, done)
            }
            "fileChange" -> {
                val edits = item.arr("changes").objects()
                if (done && includeChanges) {
                    val changes = readChangedFiles(item)
                    if (changes.isNotEmpty()) turnEdits[id] = changes
                }
                ChatEntry(id, "tool", localizedText("文件变更"), edits.joinToString("\n") { it.str("path") }.ifBlank { previous }, done)
            }
            "mcpToolCall" -> ChatEntry(id, "tool", "${item.str("server")} / ${item.str("tool")}",
                item.str("status"), done)
            "webSearch" -> ChatEntry(id, "tool", localizedText("搜索"), item.str("query"), done)
            "contextCompaction" -> ChatEntry(id, "tool", localizedText("上下文已压缩"), "", done)
            "exitedReviewMode" -> ChatEntry(id, "answer", localizedText("代码审阅"), item.str("review"), done)
            else -> return
        }
        putEntry(entry.copy(text = entry.text.takeLast(MAX_TEXT)))
    }

    private fun retainTurnChanges(id: String?, outcome: TurnOutcome, files: List<ChangedFile>, diff: String? = null) {
        if (files.isEmpty() && diff == null) return
        val summary = summarizeChanges(files, diff, cwd)
        val entryId = "turn-changes:${id?.ifBlank { null } ?: turnRevision}"
        if (summary.files.isNotEmpty()) {
            putEntry(ChatEntry(entryId, "changes", outcome.title, "", changedFiles = summary.files))
        }
        val base = cwd
        val historical = if (outcome == TurnOutcome.UNCONFIRMED || diff != null) emptyMap()
        else files.groupBy { reviewPath(it.path, base) }.mapNotNull { (path, updates) ->
            val verified = updates.mapNotNull { restoreFromHistory(it, base) }
            if (verified.size != updates.size || verified.any { it.path != path }) null else path to verified
        }.toMap()
        val restorable = when {
            outcome == TurnOutcome.UNCONFIRMED -> emptyList()
            diff != null -> splitRestorePatch(diff)
            else -> historical.values.mapNotNull { it.singleOrNull() }
        }
        val steps = historical.filter { (path, records) ->
            records.size > 1 && records.all { it.previousPath == null || it.previousPath == path }
        }
        if (diff != null || restorable.isNotEmpty() || steps.isNotEmpty()) {
            val patch = diff ?: restorable.joinToString("") { it.text() }
            val covered = restorable.mapTo(HashSet()) { it.path }
            val all = restorable.isNotEmpty() && summary.files.all { reviewPath(it.path, base) in covered } &&
                (diff == null || summary.canReverse && restorable.joinToString("") { it.text() } == diff)
            reviewDiffs = reviewDiffs + (entryId to ReviewDiff(entryId, patch, all, restorable, steps))
            if (summary.files.isEmpty()) putEntry(ChatEntry(entryId, "changes", outcome.title, ""))
        }
    }

    private fun putEntry(entry: ChatEntry) {
        messages[entry.id] = entry
        while (messages.size > 240) {
            val removed = messages.values.firstOrNull { it.question == null && it.id !in awaitingEcho }?.id ?: messages.keys.first()
            messages.remove(removed)
            awaitingEcho.remove(removed)
            confirmedInputKeys.values.remove(removed)
            if (removed in reviewDiffs) reviewDiffs = reviewDiffs - removed
        }
    }

    private fun resetView() {
        historyIssue = null
        visibleStart = null
        awaitingEcho.clear()
        confirmedInputKeys.clear()
        messages.clear()
        approvals.clear()
        turnEdits.clear()
        turnDiff = null
        reviewDiffs = emptyMap()
        plan = ""
        tokenUsage = ""
        failedDraft = null
        turn.reset()
        submittedModel = ""
        turnRevision++
        turnStartedNanos = 0
        receivedWork = false
        serverActive = false
        nonSteerable = false
    }

    private fun perform(label: WorkbenchText, onFailure: (() -> Unit)? = null, block: suspend () -> Unit) {
        scope.launch(Dispatchers.EDT) {
            try {
                block()
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                setStatus(localizedText("{0}失败。 {1}", label, errorText(error)), failed = true)
                onFailure?.invoke()
            }
        }
    }

    private fun setStatus(value: WorkbenchText, failed: Boolean = false) {
        statusText = value
        composerError = if (failed) value else null
        changed(updateControls = true)
    }

    private fun showWork(value: WorkbenchText) {
        if (stopping) return
        receivedWork = true
        if (statusText != value) setStatus(value)
    }

    private fun changed(updateControls: Boolean = false) {
        if (project.isDisposed) return
        updateIdleTimer()
        val active = running
        if (foregroundTaskRunning != active) {
            foregroundTaskRunning = active
            if (active) project.getServiceIfCreated(InlineCodexSession::class.java)?.cancelSuggestion()
        }
        view?.scheduleRender(updateControls)
    }

    private fun cwdString() = cwd?.toString() ?: error(ui("没有本地项目目录"))

    override fun dispose() {
        idleTimer.stop()
        client?.close()
        view = null
    }

    companion object {
        private const val RECENT_THREAD = "local.codexChat.lastThread"
        private const val MAX_TEXT = 240_000
        private val FINAL_STATUSES = setOf("completed", "interrupted", "failed")
    }
}

internal fun errorText(error: Exception): String =
    if (error is TimeoutCancellationException) ui("等待 Codex 响应超时")
    else error.message.orEmpty().trim().ifBlank { ui("未知错误") }.take(500)
