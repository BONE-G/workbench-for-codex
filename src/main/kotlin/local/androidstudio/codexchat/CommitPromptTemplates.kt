package local.androidstudio.codexchat

import com.google.gson.JsonParser
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel

private const val TEMPLATES_KEY = "local.codexChat.commitPromptTemplates"
private const val LEGACY_PROMPT_KEY = "local.codexChat.commitPrompt"

internal data class CommitPromptTemplates(val selected: String, val prompts: Map<String, String>) {
    val activePrompt: String get() = prompts[selected].orEmpty()

    fun save(settings: PropertiesComponent) {
        settings.setValue(TEMPLATES_KEY, json("selected" to selected, "prompts" to prompts).toString())
    }

    companion object {
        fun read(settings: PropertiesComponent): CommitPromptTemplates {
            val saved = settings.getValue(TEMPLATES_KEY)?.let {
                runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
            }
            val prompts = linkedMapOf<String, String>()
            saved?.obj("prompts")?.entrySet()?.forEach { (name, value) ->
                if (name.isNotBlank() && value.isJsonPrimitive && value.asJsonPrimitive.isString) prompts[name] = value.asString
            }
            if (prompts.isNotEmpty()) {
                val selected = saved?.str("selected").orEmpty()
                return CommitPromptTemplates(selected.takeIf { it in prompts } ?: prompts.keys.first(), prompts)
            }

            prompts["默认"] = ""
            prompts["中文简洁提交"] = "使用简体中文。标题简洁，概括最主要的改动。只有必要时添加正文，最多三条。"
            prompts["Conventional"] = "Use Conventional Commits: type(scope): description. Omit the scope when it adds no value. Use an imperative subject and mark breaking changes when supported by the diff."
            val legacy = settings.getValue(LEGACY_PROMPT_KEY).orEmpty()
            if (legacy.isNotBlank()) {
                prompts["原有提示词"] = legacy
                return CommitPromptTemplates("原有提示词", prompts)
            }
            return CommitPromptTemplates(prompts.keys.first(), prompts)
        }
    }
}

internal class CommitPromptSettings : JPanel(BorderLayout(0, JBUI.scale(4))) {
    val editor = JBTextArea(5, 38).apply {
        lineWrap = true
        wrapStyleWord = true
        enableInputMethods(true)
    }
    private val selector = ComboBox<String>()
    private val label = JBLabel().apply { labelFor = selector }
    private val saveAs = JButton()
    private val remove = JButton()
    private val prompts = linkedMapOf<String, String>()
    private var selected = ""
    private var updatingSelection = false

    init {
        add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            add(label)
            add(selector)
            add(saveAs)
            add(remove)
        }, BorderLayout.NORTH)
        add(JBScrollPane(editor), BorderLayout.CENTER)
        selector.addActionListener {
            if (updatingSelection) return@addActionListener
            val next = selector.selectedItem as? String ?: return@addActionListener
            if (next == selected) return@addActionListener
            prompts[selected] = editor.text
            selected = next
            editor.text = prompts.getValue(next)
        }
        saveAs.addActionListener {
            val name = Messages.showInputDialog(this, ui("输入提示词名称"), ui("另存提示词"), null)
                ?.trim()?.takeIf(String::isNotEmpty) ?: return@addActionListener
            if (prompts.keys.any { it.equals(name, ignoreCase = true) }) {
                Messages.showWarningDialog(this, ui("已有同名提示词。"), ui("另存提示词"))
                return@addActionListener
            }
            prompts[selected] = editor.text
            prompts[name] = editor.text
            select(name)
        }
        remove.addActionListener {
            if (prompts.size <= 1) return@addActionListener
            prompts.remove(selected)
            select(prompts.keys.first())
        }
        refreshLabels()
    }

    fun refreshLabels() {
        label.text = ui("提交信息提示词")
        saveAs.text = ui("另存为…")
        remove.text = ui("删除模板")
    }

    fun restore(templates: CommitPromptTemplates) {
        prompts.clear()
        prompts.putAll(templates.prompts)
        select(templates.selected)
    }

    fun snapshot(): CommitPromptTemplates =
        CommitPromptTemplates(selected, prompts + (selected to editor.text))

    private fun select(name: String) {
        updatingSelection = true
        try {
            selected = name
            selector.model = DefaultComboBoxModel(prompts.keys.toTypedArray())
            selector.selectedItem = name
            editor.text = prompts.getValue(name)
            editor.caretPosition = 0
            remove.isEnabled = prompts.size > 1
        } finally {
            updatingSelection = false
        }
    }
}
