package local.androidstudio.codexchat

import com.intellij.DynamicBundle
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.messages.Topic
import java.text.MessageFormat
import java.util.Locale
import java.util.ResourceBundle

private const val LANGUAGE_KEY = "local.codexChat.language"

internal enum class WorkbenchLanguage(val id: String, val locale: Locale?) {
    STUDIO("studio", null), CHINESE("zh-CN", Locale.SIMPLIFIED_CHINESE), ENGLISH("en", Locale.ENGLISH);

    override fun toString() = when (this) {
        STUDIO -> ui("跟随 Android Studio")
        CHINESE -> "简体中文"
        ENGLISH -> "English"
    }

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: STUDIO
    }
}

internal fun interface WorkbenchLanguageListener {
    fun languageChanged()

    companion object {
        val TOPIC = Topic.create("Codex Workbench language", WorkbenchLanguageListener::class.java)
    }
}

internal fun workbenchLanguage(): WorkbenchLanguage = WorkbenchLanguage.fromId(
    ApplicationManager.getApplication()?.getService(PropertiesComponent::class.java)?.getValue(LANGUAGE_KEY),
)

internal fun applyWorkbenchLanguage(language: WorkbenchLanguage) {
    if (workbenchLanguage() == language) return
    PropertiesComponent.getInstance().setValue(LANGUAGE_KEY, language.id, WorkbenchLanguage.STUDIO.id)
    ApplicationManager.getApplication().messageBus.syncPublisher(WorkbenchLanguageListener.TOPIC).languageChanged()
}

private fun workbenchBundle(locale: Locale): ResourceBundle =
    ResourceBundle.getBundle("messages.CodexWorkbenchBundle", locale,
        object {}.javaClass.classLoader, ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES))

private val englishMessages by lazy { workbenchBundle(Locale.ROOT) }
private val chineseNames by lazy { workbenchBundle(Locale.SIMPLIFIED_CHINESE) }
internal fun workbenchLocale() = workbenchLanguage().locale ?: DynamicBundle.getLocale()

internal fun workbenchActionName(key: String): String =
    (if (workbenchLocale().language == Locale.CHINESE.language) chineseNames else englishMessages).getString(key)

// 中文原文兼作资源键，新增翻译时可以直接从调用处找到完整提示。
internal fun ui(text: String, vararg arguments: Any?): String =
    workbenchMessage(workbenchLocale(), text, *arguments)

// 会话保存消息键和参数，切换语言时可以重新显示插件文字。
internal data class WorkbenchText(val value: String, val arguments: List<Any?> = emptyList(), val localized: Boolean = false) {
    override fun toString(): String = if (localized) ui(value, *arguments.map { if (it is WorkbenchText) it.toString() else it }.toTypedArray()) else value
}

internal fun localizedText(key: String, vararg arguments: Any?) = WorkbenchText(key, arguments.toList(), localized = true)

internal fun workbenchMessage(locale: Locale, text: String, vararg arguments: Any?): String {
    val message = if (locale.language == Locale.CHINESE.language || !englishMessages.containsKey(text)) text
        else englishMessages.getString(text)
    return if (arguments.isEmpty()) message else MessageFormat(message, locale).format(arguments)
}

internal fun effortLabel(effort: String): String = when (effort.lowercase(Locale.ROOT)) {
    "none" -> ui("无")
    "minimal" -> ui("最低")
    "low" -> ui("低")
    "medium" -> ui("中")
    "high" -> ui("高")
    "xhigh" -> ui("极高")
    "max" -> "Max"
    "ultra" -> "Ultra"
    "" -> ui("默认")
    else -> effort
}
