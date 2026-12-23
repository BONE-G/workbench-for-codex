package local.androidstudio.codexchat

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private val gson = Gson()
private const val CLIENT_VERSION = "0.7.2"
internal const val CODEX_IDLE_TIMEOUT_MS = 2 * 60 * 1000

internal fun json(vararg values: Pair<String, Any?>): JsonObject = JsonObject().apply {
    for ((key, value) in values) {
        add(key, if (value is JsonElement) value else gson.toJsonTree(value))
    }
}

internal fun JsonObject.obj(key: String): JsonObject = get(key)?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
internal fun JsonObject.arr(key: String): JsonArray = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
internal fun JsonObject.str(key: String): String = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
internal fun JsonObject.flag(key: String): Boolean = get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean == true
internal fun JsonObject.number(key: String): Long = get(key)?.takeIf { it.isJsonPrimitive }?.asLong ?: 0
internal fun JsonArray.objects(): List<JsonObject> = mapNotNull { if (it.isJsonObject) it.asJsonObject else null }

internal data class ServerMessage(val method: String, val params: JsonObject, val id: JsonElement?)

internal class CodexRpcException(message: String, val code: Int) : IOException(message)

/** 一个项目使用一个 stdio 连接。输出由同一读取线程按顺序分发。 */
internal class CodexClient private constructor(private val process: Process) : AutoCloseable {
    private val writer: BufferedWriter = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val nextId = AtomicLong(0)
    private val closed = AtomicBoolean(false)
    private val requests = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val incoming = Channel<ServerMessage>(Channel.UNLIMITED)
    val events = incoming
    val alive: Boolean get() = process.isAlive && !closed.get()
    val hasPendingRequests: Boolean get() = requests.isNotEmpty()

    init {
        thread(name = "Codex chat protocol", isDaemon = true) {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach(::receive)
                }
                finish(IOException(ui("Codex 进程已退出")))
            } catch (error: IOException) {
                finish(error)
            }
        }
        thread(name = "Codex chat diagnostics", isDaemon = true) {
            // 持续排空 stderr，协议正文、用户提示词和账号数据均不写入 IDE 日志。
            runCatching {
                process.errorStream.use { stream ->
                    val buffer = ByteArray(4096)
                    while (stream.read(buffer) >= 0) {
                        // stderr 由原生进程使用，插件只需要防止缓冲区堵塞。
                    }
                }
            }
        }
    }

    private fun receive(line: String) {
        val message = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return
        val method = message.str("method")
        val id = message.get("id")?.takeUnless { it.isJsonNull }
        if (method.isNotEmpty()) {
            incoming.trySend(ServerMessage(method, message.obj("params"), id))
            return
        }
        if (id == null) return
        val result = requests.remove(id.asString) ?: return
        if (message.has("error")) {
            val error = message.obj("error")
            result.completeExceptionally(CodexRpcException(error.str("message").ifBlank { ui("Codex 请求失败") }, error.number("code").toInt()))
        } else {
            result.complete(message.obj("result"))
        }
    }

    suspend fun request(method: String, params: JsonObject = JsonObject(), timeoutMs: Long = 20_000): JsonObject {
        val id = nextId.incrementAndGet()
        val result = CompletableDeferred<JsonObject>()
        requests[id.toString()] = result
        try {
            write(json("id" to id, "method" to method, "params" to params))
            return withTimeout(timeoutMs) { result.await() }
        } finally {
            requests.remove(id.toString())
        }
    }

    suspend fun respond(id: JsonElement, result: JsonObject) {
        write(json("id" to id, "result" to result))
    }

    suspend fun reject(id: JsonElement, code: Int, reason: String) {
        write(json("id" to id, "error" to json("code" to code, "message" to reason)))
    }

    private suspend fun write(message: JsonObject) = withContext(Dispatchers.IO) {
        synchronized(writer) {
            check(alive) { ui("Codex 连接已关闭") }
            writer.write(gson.toJson(message))
            writer.newLine()
            writer.flush()
        }
    }

    private fun finish(error: IOException) {
        if (!closed.compareAndSet(false, true)) return
        requests.values.forEach { it.completeExceptionally(error) }
        requests.clear()
        incoming.close()
        process.destroy()
    }

    override fun close() {
        finish(IOException(ui("Codex 连接已关闭")))
    }

    companion object {
        suspend fun open(executable: Path, cwd: Path): CodexClient {
            // A Finder-launched IDE may inherit a minimal PATH. npm's Codex launcher needs node.
            // Keep the user's PATH precedence, ignoring relative entries and never running shell profiles.
            val environment = if (SystemInfo.isMac) {
                val inherited = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparatorChar)
                    .filter { runCatching { Path.of(it).isAbsolute }.getOrDefault(false) }
                val dirs = inherited + listOfNotNull(executable.parent?.toString()) +
                    macCodexBinDirs(System.getProperty("user.home")).map(Path::toString) + listOf("/usr/bin", "/bin")
                mapOf("PATH" to dirs.distinct().joinToString(java.io.File.pathSeparator))
            } else emptyMap()
            return connect(appServerCommand(executable), cwd, environment)
        }

        internal fun appServerCommand(executable: Path, windows: Boolean = SystemInfo.isWindows): List<String> =
            if (windows) listOf(executable.toString(), "-c", "features.prefer_mxc=true", "app-server")
            else listOf(executable.toString(), "app-server")

        internal suspend fun connect(
            command: List<String>,
            cwd: Path,
            environment: Map<String, String> = emptyMap(),
        ): CodexClient {
            // 卸载插件时，协程可能在进程启动后、切回调用线程前取消。
            var started: CodexClient? = null
            try {
                val client = withContext(Dispatchers.IO) {
                    val builder = ProcessBuilder(command).directory(cwd.toFile())
                    builder.environment().putAll(environment)
                    CodexClient(builder.start()).also { started = it }
                }
                client.request(
                    "initialize",
                    json(
                        "clientInfo" to json("name" to "codex_chat_for_studio", "title" to WORKBENCH_NAME, "version" to CLIENT_VERSION),
                        "capabilities" to json("experimentalApi" to true),
                    ),
                )
                client.write(json("method" to "initialized"))
                return client
            } catch (error: Exception) {
                started?.close()
                throw error
            }
        }
    }
}

enum class ChatMode(private val label: String) {
    CHAT("问答"), AGENT("编码"), PLAN("计划");
    override fun toString() = ui(label)
}

internal enum class AccessMode(private val label: String) {
    WORKSPACE("手动审批"), AUTO_REVIEW("自动审批"), READ_ONLY("只读"), FULL_ACCESS("完整访问");
    override fun toString() = ui(label)
}

internal fun fastTier(model: JsonObject): String? =
    model.arr("serviceTiers").objects().firstOrNull {
        it.str("id").isNotBlank() && (it.str("id").equals("fast", true) || it.str("name").equals("fast", true))
    }?.str("id") ?: model.arr("additionalSpeedTiers").firstOrNull {
        it.isJsonPrimitive && it.asString.equals("fast", true)
    }?.asString

internal data class TurnOptions(
    val mode: ChatMode,
    val access: AccessMode,
    val model: String = "",
    val effort: String = "",
    val serviceTier: String = "",
) {
    val effectiveAccess: AccessMode
        get() = if (mode == ChatMode.CHAT || mode == ChatMode.PLAN) AccessMode.READ_ONLY else access

    fun threadParams(cwd: String): JsonObject {
        val access = effectiveAccess
        val sandbox = when (access) {
            AccessMode.READ_ONLY -> "read-only"
            AccessMode.FULL_ACCESS -> "danger-full-access"
            else -> "workspace-write"
        }
        return json("cwd" to cwd, "sandbox" to sandbox, "approvalPolicy" to approvalPolicy(access)).apply {
            if (access == AccessMode.AUTO_REVIEW) addProperty("approvalsReviewer", "auto_review")
            if (model.isNotBlank()) addProperty("model", model)
        }
    }

    fun turnParams(threadId: String, cwd: String, input: JsonArray, defaultModel: String, defaultEffort: String): JsonObject {
        val access = effectiveAccess
        val sandbox = when (access) {
            AccessMode.READ_ONLY -> json("type" to "readOnly", "networkAccess" to false)
            AccessMode.FULL_ACCESS -> json("type" to "dangerFullAccess")
            else -> json("type" to "workspaceWrite", "writableRoots" to listOf(cwd), "networkAccess" to false,
                "excludeTmpdirEnvVar" to false, "excludeSlashTmp" to false)
        }
        val selectedModel = model.ifBlank { defaultModel }
        val selectedEffort = effort.ifBlank { if (model.isBlank() || model == defaultModel) defaultEffort else "" }
        return json("threadId" to threadId, "input" to input, "cwd" to cwd, "sandboxPolicy" to sandbox,
            "approvalPolicy" to approvalPolicy(access),
            "approvalsReviewer" to if (access == AccessMode.AUTO_REVIEW) "auto_review" else "user").apply {
            if (selectedModel.isNotBlank()) addProperty("model", selectedModel)
            if (selectedEffort.isNotBlank()) addProperty("effort", selectedEffort)
            if (serviceTier.isNotBlank()) addProperty("serviceTierForTurn", serviceTier)
            if (selectedModel.isNotBlank()) {
                // 切回编码模式时也发送 default，避免沿用上一轮的计划模式。
                add("collaborationMode", json("mode" to if (mode == ChatMode.PLAN) "plan" else "default",
                    "settings" to json("model" to selectedModel,
                        "reasoning_effort" to selectedEffort.ifBlank { null }, "developer_instructions" to JsonNull.INSTANCE)))
            }
        }
    }

    private fun approvalPolicy(access: AccessMode): String =
        if (access == AccessMode.READ_ONLY || access == AccessMode.FULL_ACCESS) "never" else "on-request"
}
