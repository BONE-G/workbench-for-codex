package local.androidstudio.codexchat

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.net.URI
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextField

internal data class ApprovalChoice(val labelKey: String, val response: JsonObject)

internal object ApprovalResponses {
    private const val COMMAND = "item/commandExecution/requestApproval"
    private const val FILE = "item/fileChange/requestApproval"
    private const val PERMISSIONS = "item/permissions/requestApproval"
    private const val QUESTION = "item/tool/requestUserInput"
    private const val MCP = "mcpServer/elicitation/request"
    private const val LANGUAGE_REFRESH = "codex.approval.languageRefresh"

    fun supported(method: String) = method in setOf(COMMAND, FILE, PERMISSIONS, QUESTION, MCP)

    fun reviewEntry(params: JsonObject): ChatEntry? {
        val id = params.str("reviewId")
        if (id.isBlank()) return null
        val review = params.obj("review")
        val status = review.str("status")
        val label = when (status) {
            "inProgress" -> localizedText("自动审批 · 审核中")
            "approved" -> localizedText("自动审批 · 已允许")
            "denied" -> localizedText("自动审批 · 已拒绝")
            "timedOut" -> localizedText("自动审批 · 超时")
            "aborted" -> localizedText("自动审批 · 已取消")
            else -> localizedText("自动审批")
        }
        val action = params.obj("action")
        val target = listOf("command", "program", "host", "toolTitle", "toolName", "reason")
            .firstNotNullOfOrNull { action.str(it).takeIf(String::isNotBlank) }.orEmpty().take(500)
        val details = listOf(target, review.str("rationale").take(2000)).filter(String::isNotBlank).joinToString("\n")
        return ChatEntry("auto-review:$id", "tool", label, details, status != "inProgress")
    }

    fun choices(request: ServerMessage): List<ApprovalChoice> {
        val p = request.params
        if (request.method == PERMISSIONS) return listOf(
            ApprovalChoice("仅本轮", json("scope" to "turn", "permissions" to p.obj("permissions"))),
            ApprovalChoice("本对话", json("scope" to "session", "permissions" to p.obj("permissions"))),
            ApprovalChoice("拒绝", json("scope" to "turn", "permissions" to JsonObject())),
        )
        if (request.method !in setOf(COMMAND, FILE)) return emptyList()
        val fromServer = p.arr("availableDecisions")
        val decisions = if (fromServer.size() > 0) fromServer.toList()
        else listOf("accept", "acceptForSession", "decline", "cancel").map { json("value" to it).get("value") }
        return decisions.mapNotNull { decision ->
            val label = when {
                decision.isJsonPrimitive -> when (decision.asString) {
                    "accept" -> "允许一次"
                    "acceptForSession" -> "本对话允许"
                    "decline" -> "拒绝"
                    "cancel" -> "停止本轮"
                    else -> null
                }
                decision.isJsonObject && decision.asJsonObject.has("acceptWithExecpolicyAmendment") -> "记住此命令规则"
                else -> null
            }
            label?.let { ApprovalChoice(it, json("decision" to decision)) }
        }
    }

    fun refreshLanguage(panel: JComponent?) { (panel?.getClientProperty(LANGUAGE_REFRESH) as? Runnable)?.run() }

    fun panel(request: ServerMessage, reply: (JsonObject) -> Unit): JComponent {
        val params = request.params
        val heading = when (request.method) {
            COMMAND -> if (params.obj("networkApprovalContext").has("host")) localizedText("Codex 请求网络访问") else localizedText("Codex 请求执行命令")
            FILE -> localizedText("Codex 请求修改文件")
            PERMISSIONS -> localizedText("Codex 请求额外权限")
            QUESTION -> localizedText("Codex 需要你的输入")
            else -> localizedText("{0} 需要你的输入", params.str("serverName"))
        }
        val languageUpdates = mutableListOf<() -> Unit>()
        val body = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        val choices = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
        fun localizedButton(key: String, action: () -> Unit) {
            choices.add(JButton(ui(key)).apply {
                languageUpdates.add { text = ui(key) }
                addActionListener { action() }
            })
        }
        fun button(key: String, action: () -> JsonObject?) {
            localizedButton(key) {
                val result = action() ?: return@localizedButton
                choices.components.forEach { it.isEnabled = false }
                reply(result)
            }
        }
        val explanation = listOfNotNull(
            params.str("reason").takeIf { it.isNotBlank() },
            params.str("cwd").takeIf { it.isNotBlank() },
            params.str("command").takeIf { it.isNotBlank() },
            params.str("grantRoot").takeIf { it.isNotBlank() },
            params.obj("networkApprovalContext").str("host").takeIf { it.isNotBlank() },
            if (request.method == PERMISSIONS) params.obj("permissions").toString() else null,
            params.str("message").takeIf { it.isNotBlank() },
        ).joinToString("\n")
        if (explanation.isNotBlank()) {
            body.add(JBScrollPane(JBTextArea(explanation, explanation.lines().size.coerceIn(2, 5), 30).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                caretPosition = 0
            }))
        }
        when (request.method) {
            QUESTION -> {
                val answers = LinkedHashMap<String, () -> String>()
                for (question in params.arr("questions").objects()) {
                    body.add(JBLabel(question.str("question").ifBlank { question.str("header") }))
                    val options = question.arr("options").objects().map { it.str("label") }
                    if (options.isNotEmpty()) {
                        val other = JBTextField()
                        val otherOption = object { override fun toString() = ui("其他…") }
                        val select = ComboBox((options + if (question.flag("isOther")) listOf(otherOption) else emptyList()).toTypedArray())
                        body.add(select)
                        languageUpdates.add { select.repaint() }
                        if (question.flag("isOther")) {
                            body.add(other)
                            other.isVisible = false
                            select.addActionListener { other.isVisible = select.selectedItem === otherOption }
                        }
                        answers[question.str("id")] = {
                            if (select.selectedItem === otherOption) other.text else select.selectedItem?.toString().orEmpty()
                        }
                    } else {
                        val field = if (question.flag("isSecret")) JPasswordField() else JBTextField()
                        body.add(field)
                        answers[question.str("id")] = {
                            if (field is JPasswordField) String(field.password) else field.text
                        }
                    }
                }
                button("发送答案") {
                    val result = JsonObject()
                    answers.forEach { (key, read) -> result.add(key, json("answers" to read().takeIf { it.isNotBlank() }?.let(::listOf).orEmpty())) }
                    json("answers" to result)
                }
                button("跳过") { json("answers" to JsonObject()) }
            }
            MCP -> {
                val fields = linkedMapOf<String, () -> JsonElement?>()
                for ((name, entry) in params.obj("requestedSchema").obj("properties").entrySet()) {
                    if (!entry.isJsonObject) continue
                    val definition = entry.asJsonObject
                    val label = definition.str("title").ifBlank { name }
                    val type = definition.str("type")
                    if (type == "boolean") {
                        val box = JBCheckBox(label)
                        body.add(box)
                        fields[name] = { json("value" to box.isSelected).get("value") }
                    } else {
                        val options = definition.arr("enum").filter { it.isJsonPrimitive }
                        if (options.isNotEmpty()) {
                            val selector = ComboBox(options.map { it.asString }.toTypedArray())
                            body.add(JBLabel(label))
                            body.add(selector)
                            fields[name] = { options.getOrNull(selector.selectedIndex) }
                        } else {
                            val field = JBTextField()
                            body.add(JBLabel(label))
                            body.add(field)
                            fields[name] = {
                                val value: Any? = when (type) {
                                    "number" -> field.text.toDoubleOrNull()
                                    "integer" -> field.text.toLongOrNull()
                                    else -> field.text
                                }
                                value?.let { json("value" to it).get("value") }
                            }
                        }
                    }
                }
                val url = params.str("url")
                if (safeWebUrl(url)) {
                    localizedButton("查看网页") { BrowserUtil.browse(url) }
                }
                button("提交") {
                    val content = JsonObject()
                    fields.forEach { (key, read) -> read()?.let { content.add(key, it) } }
                    json("action" to "accept", "content" to content)
                }
                button("拒绝") { json("action" to "decline") }
                button("取消") { json("action" to "cancel") }
            }
            else -> choices(request).forEach { choice -> button(choice.labelKey) { choice.response } }
        }
        return JPanel(BorderLayout(0, JBUI.scale(5))).apply {
            val approvalBorder = com.intellij.ui.JBColor(java.awt.Color(0x5A86B8), java.awt.Color(0x658AB7))
            border = JBUI.Borders.compound(JBUI.Borders.customLine(approvalBorder),
                JBUI.Borders.empty(7))
            add(JBLabel(heading.toString()).apply { languageUpdates.add { text = heading.toString() } }, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
            add(choices, BorderLayout.SOUTH)
            putClientProperty(LANGUAGE_REFRESH, Runnable {
                languageUpdates.forEach { it() }
                revalidate()
                repaint()
            })
        }
    }
}

internal fun safeWebUrl(url: String): Boolean = runCatching {
    val uri = URI(url)
    uri.scheme?.lowercase() == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null
}.getOrDefault(false)
