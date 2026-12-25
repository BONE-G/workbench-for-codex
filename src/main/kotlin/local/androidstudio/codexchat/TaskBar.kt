package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.ide.ui.UISettingsListener
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

internal class TaskBar(
    private val workspace: ChatWorkspace,
    private val select: (ChatSession) -> Unit,
    private val close: (ChatSession) -> Unit,
    newTask: () -> Unit,
    history: () -> Unit,
) : JPanel(null), UISettingsListener {
    private val tabs = linkedMapOf<ChatSession, TaskTab>()
    val dropdown = OpenTasks({ select(it.session) }, { dismiss(true) }, history)
    private val count = composerButton(AllIcons.General.ArrowDown).apply {
        horizontalTextPosition = JButton.LEFT
        border = JBUI.Borders.empty(2, 7)
        dropdown.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                icon = if (dropdown.isShowing) AllIcons.General.ArrowUp else AllIcons.General.ArrowDown
            }
        }
        addActionListener {
            if (dropdown.isVisible) dismiss(true) else dropdown.open(tabs.values.toList().asReversed())
        }
    }
    private val reminder = JBLabel(TaskState.INPUT)
    private val create = composerButton(AllIcons.General.Add).apply { addActionListener { newTask() } }
    private val clock = composerButton(AllIcons.Vcs.History).apply { addActionListener { dismiss(); history() } }
    private val more = composerButton(AllIcons.Actions.More).apply {
        addActionListener { dismiss(); workspace.active.view?.chatMenu(this) }
    }
    val editor = JBTextField().apply {
        useWorkbenchFont()
        isVisible = false
        addActionListener {
            val name = text.trim()
            if (name.isNotBlank() && editingId == workspace.active.taskId && name != workspace.active.title) {
                workspace.active.rename(name)
            }
            dismiss(true)
        }
    }
    private var editingId: String? = null
    private val save = composerButton(AllIcons.Actions.Checked).apply { addActionListener { editor.postActionEvent() } }
    private val cancel = composerButton(AllIcons.General.Close).apply { addActionListener { dismiss(true) } }
    private val buttons = listOf(more, clock, create, count, cancel, save)

    init {
        background = chatBackground
        useWorkbenchFont()
        border = JBUI.Borders.customLine(chatOutline, 0, 0, 1, 0)
        add(reminder)
        for (button in buttons) add(button)
        add(editor)
        editor.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancelRename")
        editor.actionMap.put("cancelRename", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = dismiss(true)
        })
        refreshLanguage()
        sync()
    }

    fun sync() {
        for (session in tabs.keys.toList()) {
            if (session !in workspace.sessions) remove(tabs.remove(session))
        }
        for (session in workspace.sessions) {
            if (session !in tabs) {
                val tab = TaskTab(session, { select(session) }, { close(session) }, ::rename)
                tabs[session] = tab
                add(tab)
            }
        }
        // 最近使用顺序决定显示哪些任务，标签的位置仍按打开顺序排列。
        val active = workspace.active
        tabs[active] = checkNotNull(tabs.remove(active))
        for (tab in tabs.values) tab.refresh(force = true)
        count.text = tabs.size.toString()
        refreshCount()
        revalidate()
        repaint()
    }

    fun update(session: ChatSession) {
        val tab = tabs[session] ?: return
        val previous = tab.state
        if (!tab.refresh()) return
        if (tab.state != previous) refreshCount()
        if (dropdown.isVisible) dropdown.update(tab)
    }

    private fun refreshCount() {
        val pending = tabs.values.count { !it.active && it.state == TaskState.INPUT }
        count.toolTipText = if (pending == 0) ui("已打开 {0} 个任务", tabs.size)
            else ui("已打开 {0} 个任务，{1} 个后台任务待确认", tabs.size, pending)
        count.accessibleContext.accessibleName = count.toolTipText
        reminder.isVisible = pending > 0 && !editor.isVisible
    }

    fun refreshLanguage() {
        for ((button, key) in listOf(create to "新任务", clock to "任务历史", more to "任务操作",
            save to "重命名任务", cancel to "取消")) {
            button.toolTipText = ui(key)
            button.accessibleContext.accessibleName = button.toolTipText
        }
        editor.accessibleContext.accessibleName = ui("输入任务名称")
        tabs.values.forEach { it.refresh(force = true) }
        refreshCount()
        dropdown.refreshLanguage()
    }

    override fun uiSettingsChanged(uiSettings: UISettings) = refreshFonts(workbenchFont())

    fun refreshFonts(base: Font) {
        refreshWorkbenchFonts(this, base)
        refreshWorkbenchFonts(dropdown, base)
        revalidate()
        repaint()
    }

    fun rename() {
        val task = workspace.active
        if (!task.hasThread || !task.canSendToThread) return
        dropdown.hideList()
        editingId = task.taskId
        editor.text = task.title
        editor.isVisible = true
        reminder.isVisible = false
        revalidate()
        repaint()
        editor.selectAll()
        editor.requestFocusInWindow()
    }

    fun dismiss(focusComposer: Boolean = false) {
        dropdown.hideList()
        if (editor.isVisible) {
            editingId = null
            editor.isVisible = false
            editor.text = ""
            refreshCount()
            revalidate()
            repaint()
        }
        if (focusComposer) workspace.active.view?.composer?.requestFocusInWindow()
    }

    override fun getPreferredSize() = Dimension(JBUI.scale(240),
        maxOf(JBUI.scale(34), getFontMetrics(font).height + JBUI.scale(12), editor.preferredSize.height + JBUI.scale(4)))

    override fun doLayout() {
        val editing = editor.isVisible
        var right = width - JBUI.scale(4)
        val inset = JBUI.scale(2)
        for (button in buttons) {
            button.isVisible = when (button) {
                save, cancel -> editing
                count -> !editing && tabs.size > 1
                else -> !editing
            }
            if (!button.isVisible) continue
            val w = button.preferredSize.width
            right -= w
            button.setBounds(right, inset, w, height - 2 * inset)
        }
        val dot = TaskState.INPUT.iconWidth
        reminder.setBounds(count.x + count.width - dot, inset, dot, dot)
        val left = JBUI.scale(5)
        val available = (right - 2 * left).coerceAtLeast(0)
        if (editing) editor.setBounds(left, inset, available, height - 2 * inset)
        val tabWidth = maxOf(JBUI.scale(108), 7 * font.size + JBUI.scale(19))
        val capacity = if (editing) 0 else (available / tabWidth).coerceAtLeast(1)
        val shortcuts = tabs.values.toList().takeLast(capacity)
        var index = 0
        for (session in workspace.sessions) {
            val tab = tabs[session] ?: continue
            tab.isVisible = tab in shortcuts
            if (!tab.isVisible) continue
            val start = index * available / shortcuts.size
            val end = ++index * available / shortcuts.size
            tab.setBounds(left + start, 0, end - start, height - insets.bottom)
        }
    }
}

internal enum class TaskState(val key: String, val color: Color) : Icon {
    INPUT("待确认", JBColor(0xC26908, 0xFFB355)),
    RUNNING("运行中", JBColor(0x2571D8, 0x69A7FF)),
    LOADING("载入中", RUNNING.color),
    ERROR("需处理", JBColor(0xC03F48, 0xF17882)),
    DONE("已完成，未查看", JBColor(0x288456, 0x67C893)),
    DRAFT("草稿", JBColor(0x7E6AB7, 0xB298F4)),
    IDLE("空闲", JBColor(0x9398A1, 0x80838F));

    override fun getIconWidth() = JBUI.scale(8)
    override fun getIconHeight() = iconWidth
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val canvas = g.create() as Graphics2D
        canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        canvas.color = color
        canvas.fillOval(x, y, iconWidth, iconHeight)
        canvas.dispose()
    }
}

internal class TaskTab(
    val session: ChatSession,
    select: () -> Unit,
    close: () -> Unit,
    rename: () -> Unit,
) : JPanel(BorderLayout()) {
    private val name = chatButton().apply {
        horizontalAlignment = JButton.LEADING
        iconTextGap = JBUI.scale(6)
        addActionListener { select() }
    }
    private val remove = composerButton(AllIcons.General.Close).apply {
        isVisible = false
        addActionListener { close() }
    }
    val active get() = session === session.workspace.active
    val title: String get() = name.text
    var state = TaskState.IDLE
        private set

    init {
        isOpaque = false
        add(name, BorderLayout.CENTER)
        add(remove, BorderLayout.EAST)
        val hover = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                remove.isVisible = session.workspace.sessions.size > 1
            }
            override fun mouseExited(e: MouseEvent) {
                if (!contains(SwingUtilities.convertPoint(e.component, e.point, this@TaskTab))) remove.isVisible = false
            }
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isMiddleMouseButton(e) && remove.isEnabled) close()
                if (e.component === name && e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e) && active) rename()
            }
        }
        addMouseListener(hover)
        name.addMouseListener(hover)
        remove.addMouseListener(hover)
    }

    fun refresh(force: Boolean = false): Boolean {
        val draft = if (session.taskId == null && !session.running) session.view?.draftTitle.orEmpty() else ""
        val label = draft.ifBlank { session.title }
        val next = when {
            session.needsAnswer -> TaskState.INPUT
            session.historyLoading -> TaskState.LOADING
            session.running -> TaskState.RUNNING
            session.historyIssue != null || session.composerError != null -> TaskState.ERROR
            session.unreadCompletion -> TaskState.DONE
            session.failedDraft != null || session.view?.hasDraft == true -> TaskState.DRAFT
            else -> TaskState.IDLE
        }
        val multiple = session.workspace.sessions.size > 1
        val canClose = multiple && !session.preventsUnload
        if (!force && next == state && label == title && remove.isEnabled == canClose) return false
        state = next
        name.text = label
        name.icon = if (multiple || state != TaskState.IDLE) state else null
        val hint = if (session.hasThread && session.canSendToThread) " · " + ui("双击重命名") else ""
        name.toolTipText = ui(state.key) + " · " + label + hint
        name.accessibleContext.accessibleName = name.toolTipText
        name.foreground = if (active) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        if (force) {
            name.useWorkbenchFont(if (active) WorkbenchFontStyle.BOLD else WorkbenchFontStyle.TEXT)
            val line = if (active && multiple) JBColor(0x7651C6, 0xA78BFA) else chatBackground
            border = JBUI.Borders.customLine(line, 0, 0, 2, 0)
        }
        if (!multiple) remove.isVisible = false
        remove.isEnabled = canClose
        remove.toolTipText = if (canClose) ui("关闭标签，保留历史") else ui("请先处理未完成的任务或草稿")
        remove.accessibleContext.accessibleName = remove.toolTipText
        return true
    }
}
