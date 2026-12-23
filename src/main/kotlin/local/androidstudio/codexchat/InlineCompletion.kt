package local.androidstudio.codexchat

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSingleSuggestion
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSuggestion
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

class CodexInlineCompletion : InlineCompletionProvider {
    override val id = InlineCompletionProviderID("Local Codex Chat")

    override fun isEnabled(event: InlineCompletionEvent): Boolean =
        (event is InlineCompletionEvent.DocumentChange || event is InlineCompletionEvent.DirectCall) &&
            PropertiesComponent.getInstance().run {
                getBoolean(INLINE_KEY, false) && getBoolean(INLINE_DATA_CONSENT, false)
            }

    override suspend fun getSuggestion(request: InlineCompletionRequest): InlineCompletionSuggestion =
        InlineCompletionSingleSuggestion.build(elements = flow {
            if (request.event is InlineCompletionEvent.DocumentChange) delay(850)
            val editor = request.editor
            val project = editor.project ?: return@flow
            if (!canConnectCodex(project)) return@flow
            if (project.getServiceIfCreated(ChatWorkspace::class.java)?.foregroundTaskRunning == true) return@flow
            val context = readAction {
                val file = request.file.virtualFile ?: return@readAction null
                if (!file.isInLocalFileSystem || !ProjectFileIndex.getInstance(project).isInContent(file) ||
                    file.fileType.isBinary || request.startOffset != request.endOffset ||
                    isSensitiveCodexPath(file.path)) return@readAction null
                val extension = file.extension?.lowercase()
                if (extension !in CODE_EXTENSIONS) return@readAction null
                val doc = request.document
                val offset = request.endOffset.coerceIn(0, doc.textLength)
                val text = doc.immutableCharSequence
                val prefix = text.subSequence((offset - 4500).coerceAtLeast(0), offset)
                val suffix = text.subSequence(offset, (offset + 1600).coerceAtMost(text.length))
                if (prefix.isBlank()) return@readAction null
                val prompt = "File: ${file.name}\n<before-caret>\n$prefix\n</before-caret>\n<after-caret>\n$suffix\n</after-caret>"
                if (containsLikelyCredential(prompt)) return@readAction null
                prompt to doc.modificationStamp
            } ?: return@flow
            if (!canConnectCodex(project) || !isEnabled(request.event)) return@flow
            val answer = project.getService(InlineCodexSession::class.java).suggest(context.first)
            if (answer.isNotEmpty() && !editor.isDisposed && request.document.modificationStamp == context.second) {
                emit(InlineCompletionGrayTextElement(answer))
            }
        })

    companion object {
        private val CODE_EXTENSIONS = setOf("kt", "kts", "java", "xml", "gradle", "c", "h", "cc", "cpp", "hpp",
            "js", "ts", "tsx", "jsx", "py", "go", "rs", "dart", "swift", "sql", "sh")
    }
}

@Service(Service.Level.PROJECT)
internal class InlineCodexSession(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val lock = Mutex()
    private val request = AtomicReference<Job?>()
    @Volatile private var client: CodexClient? = null
    private var idleRelease: Job? = null

    suspend fun suggest(prompt: String): String = lock.withLock {
        idleRelease?.cancel()
        coroutineScope {
            val job = currentCoroutineContext().job
            request.set(job)
            try {
                if (project.getServiceIfCreated(ChatWorkspace::class.java)?.foregroundTaskRunning == true) ""
                else complete(prompt)
            } finally {
                request.compareAndSet(job, null)
                // 续写进程独立于聊天窗口，只在连续输入期间复用。
                val idle = client
                if (idle != null) idleRelease = scope.launch {
                    delay(CODEX_IDLE_TIMEOUT_MS.toLong())
                    lock.withLock {
                        if (client === idle) {
                            client = null
                            idle.close()
                        }
                    }
                }
            }
        }
    }

    fun cancelSuggestion() { request.get()?.cancel() }

    private suspend fun complete(prompt: String): String {
        val cwd = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() } ?: return ""
        return try {
            withTimeout(16_000) {
                val rpc = client?.takeIf { it.alive } ?: run {
                    val path = withContext(Dispatchers.IO) { findCodex() } ?: return@withTimeout ""
                    CodexClient.open(path, cwd).also { client = it }
                }
                val options = TurnOptions(ChatMode.CHAT, AccessMode.READ_ONLY)
                val params = options.threadParams(cwd.toString()).apply {
                    addProperty("ephemeral", true)
                    addProperty("developerInstructions",
                        "Provide a code completion at the caret. Only predict the missing text, keep the existing prefix and suffix intact, and use no tools. Return a JSON completion field. An empty string is valid.")
                    add("config", json("mcp_servers" to JsonObject()))
                }
                val result = rpc.request("thread/start", params)
                val thread = result.obj("thread").str("id")
                if (thread.isBlank()) return@withTimeout ""
                val turn = options.turnParams(thread, cwd.toString(), composeInput(prompt, emptyList()), result.str("model"), "low")
                turn.add("outputSchema", json("type" to "object",
                    "properties" to json("completion" to json("type" to "string")),
                    "required" to listOf("completion"), "additionalProperties" to false))
                rpc.request("turn/start", turn)
                while (true) {
                    val event = rpc.events.receiveCatching().getOrNull() ?: return@withTimeout ""
                    if (event.id != null) rpc.reject(event.id, -32601, "Inline completion is read-only and non-interactive.")
                    if (event.method != "turn/completed" || event.params.str("threadId") != thread) continue
                    val final = event.params.obj("turn")
                    if (final.str("status") != "completed") return@withTimeout ""
                    val answer = final.arr("items").objects().lastOrNull { it.str("type") == "agentMessage" }?.str("text").orEmpty()
                    runCatching { rpc.request("thread/unsubscribe", json("threadId" to thread), 2_000) }
                    return@withTimeout runCatching {
                        JsonParser.parseString(answer).asJsonObject.str("completion").take(5000)
                    }.getOrDefault("")
                }
                @Suppress("UNREACHABLE_CODE") ""
            }
        } catch (error: Exception) {
            client?.close()
            client = null
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            ""
        }
    }

    override fun dispose() {
        idleRelease?.cancel()
        cancelSuggestion()
        client?.close()
        client = null
    }
}
