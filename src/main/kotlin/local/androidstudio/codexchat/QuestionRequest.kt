package local.androidstudio.codexchat

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

private const val REPLY_START = "<send_user_message_question_reply>"
private const val REPLY_END = "</send_user_message_question_reply>"
private const val ASYNC_QUESTION = "request_user_input_async"

internal data class ChoiceQuestion(val title: String, val options: List<String>)

internal data class QuestionRequest(val itemId: String, val turnId: String, val questions: List<ChoiceQuestion>,
    val sending: Boolean = false) {
    // 异步提问不是等待 JSON-RPC 响应的审批。题号由工具名、消息 ID 和原题下标共同确定。
    fun reply(answers: List<String>): String {
        require(answers.size == questions.size && answers.none { it.isBlank() })
        val payload = JsonArray()
        for ((index, question) in questions.withIndex()) {
            val key = JsonArray().apply { add(ASYNC_QUESTION); add(itemId); add(index) }
            payload.add(json("questionItemId" to key.toString(), "question" to question.title, "answer" to answers[index]))
        }
        return "$REPLY_START\n${Gson().toJson(payload)}\n$REPLY_END"
    }
}

internal fun readQuestions(item: JsonObject, turnId: String): QuestionRequest? {
    val id = item.str("id")
    val questions = item.arr("questions")
    if (item.str("type") != "agentMessage" || item.str("delivery") != "async" ||
        id.isBlank() || turnId.isBlank() || questions.size() == 0) return null
    val result = mutableListOf<ChoiceQuestion>()
    for (raw in questions) {
        if (!raw.isJsonObject) return null
        val question = raw.asJsonObject
        val title = question.str("title")
        if (title.isBlank()) return null
        val options = question.arr("options").map {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString || it.asString.isBlank()) return null
            it.asString
        }
        result.add(ChoiceQuestion(title, options))
    }
    return QuestionRequest(id, turnId, result)
}

internal data class QuestionReply(val itemId: String, val text: String)

// 只识别完整的问题回复。普通消息、Markdown 列表和不完整的标记保留原文。
internal fun readQuestionReply(text: String): QuestionReply? {
    if (!text.startsWith(REPLY_START) || !text.endsWith(REPLY_END)) return null
    return runCatching {
        val entries = JsonParser.parseString(text.substring(REPLY_START.length, text.length - REPLY_END.length)).asJsonArray
        val answers = mutableListOf<String>()
        var itemId = ""
        for (entry in entries) {
            val answer = entry.asJsonObject
            val key = JsonParser.parseString(answer.str("questionItemId")).asJsonArray
            if (key.size() != 3 || key[0].asString != ASYNC_QUESTION || key[2].asInt != answers.size ||
                answer.str("answer").isBlank() || answer.str("question").isBlank()) return null
            if (itemId.isEmpty()) itemId = key[1].asString
            if (itemId.isBlank() || key[1].asString != itemId) return null
            answers.add(answer.str("answer"))
        }
        if (answers.isEmpty()) null else QuestionReply(itemId, answers.joinToString("\n"))
    }.getOrNull()
}
