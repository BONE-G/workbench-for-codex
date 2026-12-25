package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel

/** 下拉层留在工作台内，展开时不替换聊天组件，也不请求历史记录。 */
internal class OpenTasks(select: (TaskTab) -> Unit, dismiss: () -> Unit, history: () -> Unit) : JPanel(null) {
    private var tabs = emptyList<TaskTab>()
    val search = JBTextField().apply {
        useWorkbenchFont()
        border = JBUI.Borders.empty(6, 2)
        isOpaque = false
        emptyText.setFont(font)
        addPropertyChangeListener("font") { emptyText.setFont(font) }
    }
    private val items = DefaultListModel<TaskTab>()
    val list = object : JBList<TaskTab>(items) {
        override fun getScrollableTracksViewportWidth() = true

        override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
            if (width > 0 && width != fixedCellWidth) fixedCellWidth = width
            super.setBounds(x, y, width, height)
        }
    }.apply {
        useWorkbenchFont()
        background = chatSurface
        isFocusable = false
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        setExpandableItemsEnabled(false)
        cellRenderer = TaskRenderer()
    }
    private val footer = chatButton(icon = AllIcons.Vcs.History).apply {
        addActionListener { hideList(); history() }
    }
    private val panel = JPanel(BorderLayout()).apply {
        background = chatSurface
        border = JBUI.Borders.customLine(chatOutline, 1)
        add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(3, 10, 3, 6)
            add(JBLabel(AllIcons.Actions.Search), BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(JBScrollPane(list, JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = JBUI.Borders.customLine(chatOutline, 1, 0, 1, 0)
            viewport.background = chatSurface
        }, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)
    }

    init {
        isOpaque = false
        isVisible = false
        add(panel)
        bindTaskSearch(search, list, ::filter, select)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!panel.bounds.contains(e.point)) dismiss()
            }
        })
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "dismiss")
        actionMap.put("dismiss", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = dismiss()
        })
    }

    fun refreshLanguage() {
        footer.toolTipText = ui("查看全部历史任务")
        search.accessibleContext.accessibleName = ui("搜索已打开的任务")
        list.accessibleContext.accessibleName = ui("已打开的任务")
        list.emptyText.text = ui("没有匹配的任务")
        if (isVisible) filter()
    }

    fun open(tasks: List<TaskTab>) {
        tabs = tasks
        isVisible = true
        filter()
        search.requestFocusInWindow()
    }

    fun hideList() {
        if (!isVisible) return
        isVisible = false
        tabs = emptyList()
        items.clear()
        search.text = ""
    }

    fun update(tab: TaskTab) {
        if (search.text.isNotBlank()) {
            filter()
            return
        }
        // 后台任务的状态变化只更新对应行，不把滚动位置拉回当前任务。
        val index = items.indexOf(tab)
        if (index >= 0) items.set(index, tab)
    }

    private fun filter() {
        val query = search.text.trim()
        val selected = list.selectedValue
        val matches = tabs.filter { it.title.contains(query, ignoreCase = true) }
        items.clear()
        items.addAll(matches)
        if (matches.isNotEmpty()) {
            list.selectedIndex = matches.indexOf(selected).coerceAtLeast(0)
            list.ensureIndexIsVisible(list.selectedIndex)
        }
        revalidate()
        repaint()
    }

    override fun doLayout() {
        val gap = JBUI.scale(5)
        val w = (width - 2 * gap).coerceIn(0, JBUI.scale(520))
        val available = w - JBUI.scale(44)
        val hint = ui("搜索已打开的任务")
        val prompt = if (search.getFontMetrics(search.font).stringWidth(hint) <= available) hint else ui("搜索")
        if (search.emptyText.text != prompt) search.emptyText.text = prompt
        val full = ui("查看全部历史任务")
        val text = if (footer.getFontMetrics(footer.font).stringWidth(full) <= available) full else ui("任务历史")
        if (footer.text != text) footer.text = text
        val h = minOf(height, JBUI.scale(420), maxOf(JBUI.scale(134), list.preferredSize.height +
            search.parent.preferredSize.height + footer.preferredSize.height + JBUI.scale(6)))
        panel.setBounds(width - gap - w, 0, w, h)
    }

    private class TaskRenderer : JPanel(BorderLayout(JBUI.scale(8), 0)), ListCellRenderer<TaskTab> {
        private val dot = JBLabel()
        private val title = JBTextArea().apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = JBUI.Borders.empty()
        }
        private val status = JBLabel().apply { horizontalTextPosition = JBLabel.LEFT }
        private var stacked = false

        init {
            border = JBUI.Borders.empty(7, 10)
            add(dot, BorderLayout.WEST)
            add(title, BorderLayout.CENTER)
            add(status, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(list: JList<out TaskTab>, value: TaskTab, index: Int,
                                                  selected: Boolean, focus: Boolean): Component {
            background = if (selected) chatSelection else list.background
            dot.icon = value.state
            status.icon = if (value.active) AllIcons.Actions.Checked else null
            status.font = WorkbenchFontStyle.SMALL.from(list.font)
            status.foreground = if (value.state == TaskState.IDLE) UIUtil.getContextHelpForeground() else value.state.color
            status.text = ui(value.state.key)
            title.font = if (value.active) WorkbenchFontStyle.BOLD.from(list.font) else list.font
            title.foreground = UIUtil.getLabelForeground()
            title.text = value.title
            val width = list.fixedCellWidth.takeIf { it > 0 } ?: JBUI.scale(360)
            // 窄窗口或大字号下把状态移到第二行，给标题留出足够的换行宽度。
            val inlineWidth = width - JBUI.scale(44) - status.preferredSize.width
            val below = inlineWidth < list.font.size * 7
            if (below != stacked) {
                stacked = below
                remove(status)
                add(status, if (below) BorderLayout.SOUTH else BorderLayout.EAST)
            }
            if (below && value.state == TaskState.DONE) status.text = ui("未读")
            title.fitTextWidth((if (below) width - JBUI.scale(36) else inlineWidth).coerceAtLeast(1))
            getAccessibleContext().accessibleName = value.title + " · " + status.text
            return this
        }
    }
}
