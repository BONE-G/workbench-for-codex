package local.androidstudio.codexchat

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.AbstractAction
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal fun projectMatches(cwd: Path, thread: JsonObject): Boolean {
    val path = thread.str("cwd")
    if (path.isBlank()) return false
    // 按所在系统的路径规则精确比较，不接受同名前缀、子项目或缺少来源的记录。
    return runCatching { Path.of(path).normalize() == cwd }.getOrDefault(false)
}

internal suspend fun CodexClient.belongsToProject(id: String, cwd: Path): Boolean {
    val header = request("thread/read", json("threadId" to id, "includeTurns" to false)).obj("thread")
    return header.str("id") == id && projectMatches(cwd, header)
}

internal suspend fun CodexClient.loadProjectHistory(
    cwd: Path,
    verify: Boolean = true,
    preview: ((List<JsonObject>) -> Unit)? = null,
): List<JsonObject> {
    suspend fun list(indexed: Boolean): List<JsonObject> {
        val params = json("cwd" to cwd.toString(), "limit" to 75, "archived" to false)
        if (indexed) params.addProperty("useStateDbOnly", true)
        return request("thread/list", params).arr("data").objects().filter { projectMatches(cwd, it) }
    }

    val indexed = try {
        list(true)
    } catch (error: CodexRpcException) {
        if (error.code != -32602) throw error
        return list(false)
    }
    if (indexed.isNotEmpty()) {
        if (!verify) return indexed
        preview?.invoke(indexed)
    }

    // 首次及手动刷新时让 CLI 修复索引。旧记录的工作目录可能已改变，
    // 两份列表不一致时重新按当前索引取归属，避免把旧项目的任务带回来。
    val scanned = list(false)
    if (indexed.map { it.str("id") } == scanned.map { it.str("id") }) return scanned
    val repaired = list(true)
    if (repaired.isNotEmpty() || scanned.isEmpty()) return repaired
    // 索引尚未建立时，只显示可用任务头确认属于本项目的记录。
    return scanned.filter { row ->
        try {
            belongsToProject(row.str("id"), cwd)
        } catch (_: CodexRpcException) {
            false
        }
    }
}

// 工作台内的已打开任务和历史任务共用搜索、键盘导航和鼠标命中规则。
internal fun <T> bindTaskSearch(search: JBTextField, list: JBList<T>, filter: () -> Unit, open: (T) -> Unit) {
    search.document.addDocumentListener(object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = filter()
        override fun removeUpdate(e: DocumentEvent) = filter()
        override fun changedUpdate(e: DocumentEvent) = filter()
    })
    list.addMouseListener(object : MouseAdapter() {
        override fun mouseClicked(e: MouseEvent) {
            if (!SwingUtilities.isLeftMouseButton(e) || e.clickCount != 1) return
            val index = list.locationToIndex(e.point)
            if (index >= 0 && list.getCellBounds(index, index)?.contains(e.point) == true) {
                open(list.model.getElementAt(index))
            }
        }
    })
    search.addActionListener { list.selectedValue?.let(open) }
    for ((key, step) in listOf(KeyEvent.VK_UP to -1, KeyEvent.VK_DOWN to 1)) {
        search.inputMap.put(KeyStroke.getKeyStroke(key, 0), key)
        search.actionMap.put(key, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                if (list.model.size == 0) return
                list.selectedIndex = (list.selectedIndex + step).coerceIn(0, list.model.size - 1)
                list.ensureIndexIsVisible(list.selectedIndex)
            }
        })
    }
}

internal class TaskHistoryPanel(
    projectName: String,
    back: () -> Unit,
    refresh: () -> Unit,
    private val openTask: (String, String) -> Unit,
) : JPanel(BorderLayout()) {
    private data class Task(val id: String, val name: String, val time: String) {
        override fun toString() = name.ifBlank { ui("未命名任务") }
    }

    private var tasks = emptyList<Task>()
    private var loading = false
    private var failure: String? = null
    private val title = JBLabel().apply { useWorkbenchFont(WorkbenchFontStyle.BOLD) }
    private val backButton = chatButton(icon = AllIcons.General.ArrowLeft)
    private val refreshButton = chatButton(icon = AllIcons.Actions.Refresh)
    private val clear = chatButton(icon = AllIcons.General.Close)
    val search = JBTextField().apply {
        useWorkbenchFont()
        border = JBUI.Borders.empty(6, 2)
        isOpaque = false
    }
    private val feedback = JBLabel().apply {
        putClientProperty("html.disable", true)
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(6, 6, 0, 6)
    }
    private val items = DefaultListModel<Task>()
    private val list = object : JBList<Task>(items) {
        override fun getScrollableTracksViewportWidth() = true
    }.apply {
        isFocusable = false
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        setExpandableItemsEnabled(false)
        useWorkbenchFont()
        cellRenderer = TaskRenderer()
    }

    init {
        isOpaque = false
        list.background = chatBackground
        val toolbar = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(6, 0, 8, 0)
            add(backButton, BorderLayout.WEST)
            add(JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
                isOpaque = false
                add(title, BorderLayout.WEST)
                add(JBLabel().apply {
                    putClientProperty("html.disable", true)
                    text = projectName
                    foreground = UIUtil.getContextHelpForeground()
                }, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
            add(refreshButton, BorderLayout.EAST)
        }
        val filter = ChatSurface().apply {
            layout = BorderLayout(JBUI.scale(6), 0)
            border = JBUI.Borders.empty(3, 10, 3, 3)
            add(JBLabel(AllIcons.Actions.Search), BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
            add(clear, BorderLayout.EAST)
        }
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 10, 6, 10)
            add(toolbar, BorderLayout.NORTH)
            add(filter, BorderLayout.CENTER)
            add(feedback, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBScrollPane(list, JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = JBUI.Borders.empty(0, 6, 6, 6)
            viewport.background = chatBackground
            isOpaque = false
        }, BorderLayout.CENTER)

        backButton.addActionListener { back() }
        refreshButton.addActionListener { refresh() }
        clear.addActionListener { search.text = ""; search.requestFocusInWindow() }
        bindTaskSearch(search, list, ::filterTasks) { task -> openTask(task.id, task.toString()) }
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "back")
        actionMap.put("back", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = back()
        })
        refreshLanguage()
    }

    fun refreshLanguage() {
        title.text = ui("任务历史")
        backButton.toolTipText = ui("返回")
        refreshButton.toolTipText = ui("刷新历史")
        clear.toolTipText = ui("清空搜索")
        for (button in listOf(backButton, refreshButton, clear)) button.accessibleContext.accessibleName = button.toolTipText
        search.emptyText.text = ui("搜索历史任务")
        search.accessibleContext.accessibleName = ui("搜索历史任务")
        list.accessibleContext.accessibleName = title.text
        filterTasks()
    }

    fun startLoading(opening: Boolean, refreshing: Boolean = true) {
        loading = refreshing
        failure = null
        if (opening && search.text.isNotEmpty()) search.text = "" else filterTasks()
        search.requestFocusInWindow()
    }

    fun display(threads: List<JsonObject>, refreshing: Boolean = false) {
        val today = LocalDate.now()
        tasks = threads.mapNotNull { thread ->
            val id = thread.str("id").ifBlank { return@mapNotNull null }
            val line = thread.str("name").ifBlank { thread.str("preview") }.trimStart().lineSequence().firstOrNull().orEmpty()
            val name = fileLink.replace(line.take(1024), "$1").trim().take(200)
            // Codex 返回 Unix 秒。旧记录缺少时间或超出四位年份时只显示标题。
            val timestamp = thread.str("updatedAt").toLongOrNull()
            val time = if (timestamp != null && timestamp in 1..253_402_300_799L) {
                val local = Instant.ofEpochSecond(timestamp).atZone(ZoneId.systemDefault())
                if (local.toLocalDate() == today) local.format(clock) else local.toLocalDate().toString()
            } else ""
            Task(id, name, time)
        }
        loading = refreshing
        failure = null
        filterTasks()
    }

    fun showError(details: String) {
        loading = false
        failure = details
        filterTasks()
    }

    private fun filterTasks() {
        val query = search.text.trim()
        val filtered = if (query.isEmpty()) tasks else tasks.filter { it.toString().contains(query, ignoreCase = true) }
        clear.isVisible = search.text.isNotEmpty()
        refreshButton.isEnabled = !loading
        feedback.text = when {
            loading && tasks.isEmpty() -> ui("正在读取任务历史")
            failure != null -> ui("{0}失败。 {1}", ui("读取历史"), failure)
            else -> ""
        }
        feedback.isVisible = feedback.text.isNotBlank()
        list.emptyText.text = when {
            filtered.isNotEmpty() || (tasks.isEmpty() && feedback.isVisible) -> ""
            tasks.isEmpty() -> ui("当前项目没有已保存的 Codex 任务")
            else -> ui("没有匹配的任务")
        }
        // 刷新时保留正在看的任务，防止新任务插到首行后按 Enter 打开另一条。
        val selected = list.selectedValue?.id
        if (items.size() != filtered.size || filtered.indices.any { items[it] != filtered[it] }) {
            items.clear()
            items.addAll(filtered)
            if (filtered.isNotEmpty()) {
                list.selectedIndex = filtered.indexOfFirst { it.id == selected }.coerceAtLeast(0)
                list.ensureIndexIsVisible(list.selectedIndex)
            }
        }
        list.repaint()
    }

    private class TaskRenderer : JPanel(BorderLayout(JBUI.scale(10), 0)), ListCellRenderer<Task> {
        private val caption = JBLabel().apply {
            putClientProperty("html.disable", true)
        }
        private val time = JBLabel().apply {
            foreground = UIUtil.getContextHelpForeground()
        }

        init {
            border = JBUI.Borders.empty(8, 10)
            add(caption, BorderLayout.CENTER)
            add(time, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(list: JList<out Task>, value: Task, index: Int,
                                                  selected: Boolean, focus: Boolean): Component {
            caption.font = list.font
            time.font = WorkbenchFontStyle.SMALL.from(list.font)
            caption.text = value.toString()
            time.text = value.time
            time.isVisible = value.time.isNotEmpty()
            background = if (selected) chatSelection else list.background
            return this
        }
    }

    companion object {
        private val clock = DateTimeFormatter.ofPattern("HH:mm")
        private val fileLink = Regex("""@?\[([^\]]+)]\(<?(?:file:/|[A-Za-z]:[/\\])[^)]+\)""", RegexOption.IGNORE_CASE)
    }
}
