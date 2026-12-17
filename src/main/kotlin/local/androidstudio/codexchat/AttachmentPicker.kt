package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal class AttachmentPicker(
    private val project: Project,
    private val session: ChatSession,
    private val anchor: JComponent,
    width: Int,
    height: Int,
    private val pasteScreenshot: () -> Unit,
    private val attach: (Attachment) -> Unit,
) : Disposable {
    private enum class Page(private val key: String) {
        HOME(""), FILES("文件和目录"), CHANGES("Git 改动"), SKILLS("技能");

        val title get() = ui(key)
    }
    private enum class Browse { FILES, IMAGES, AUDIO }

    private data class Item(
        val title: String,
        val detail: String = "",
        val icon: Icon? = null,
        val file: VirtualFile? = null,
        val hint: String = "",
        val section: Boolean = false,
        val activate: (() -> Unit)? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val active = activeFile(project)
    private val recent = (listOfNotNull(active) + EditorHistoryManager.getInstance(project).fileList.asReversed() +
        FileEditorManager.getInstance(project).openFiles).distinct().filter { it.isValid && it.isInLocalFileSystem }
    private val roots = ProjectRootManager.getInstance(project).contentRoots.filter { it.isInLocalFileSystem }

    private val items = DefaultListModel<Item>()
    private val list = JBList(items).apply {
        name = "contextResults"
        isFocusable = false
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        accessibleContext.accessibleName = ui("上下文搜索结果")
        cellRenderer = PickerRenderer()
    }
    private val search = JBTextField().apply {
        name = "contextSearch"
        accessibleContext.accessibleName = ui("搜索上下文")
        border = JBUI.Borders.empty(6, 4)
        isOpaque = false
    }
    private val pageTitle = JBLabel()
    private val breadcrumb = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 0, 3, 8)
        add(chatButton(icon = AllIcons.General.ArrowLeft, hint = ui("返回")).apply {
            addActionListener { back() }
        }, BorderLayout.WEST)
        add(pageTitle, BorderLayout.CENTER)
    }
    internal val content = JPanel(BorderLayout()).apply {
        name = "contextPicker"
        preferredSize = java.awt.Dimension(width, height)
        border = JBUI.Borders.empty(8)
        background = chatSurface
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLine(chatOutline, 0, 0, 1, 0), JBUI.Borders.empty(0, 0, 5, 0))
            add(breadcrumb, BorderLayout.NORTH)
            add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(0, 7)
                add(JBLabel(AllIcons.Actions.Search), BorderLayout.WEST)
                add(search, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }
        add(header, BorderLayout.NORTH)
        add(JBScrollPane(list, JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = JBUI.Borders.empty(4, 0, 0, 0)
            viewport.background = chatSurface
        }, BorderLayout.CENTER)
    }
    private var page = Page.HOME
    private var popup: JBPopup? = null
    private var searchJob: Job? = null
    private var skills: List<Attachment>? = null
    private var loadingSkills = false
    private var skillError = false
    private var disposed = false

    init {
        list.background = chatSurface
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = updateResults()
            override fun removeUpdate(e: DocumentEvent) = updateResults()
            override fun changedUpdate(e: DocumentEvent) = updateResults()
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.clickCount != 1) return
                val row = list.locationToIndex(e.point)
                if (row >= 0 && list.getCellBounds(row, row)?.contains(e.point) == true) items[row].activate?.invoke()
            }
        })
        bind(KeyEvent.VK_ENTER, 0, "attachSelected") { list.selectedValue?.activate?.invoke() }
        bind(KeyEvent.VK_DOWN, 0, "nextContext") { moveSelection(1) }
        bind(KeyEvent.VK_UP, 0, "previousContext") { moveSelection(-1) }
        bind(KeyEvent.VK_LEFT, KeyEvent.ALT_DOWN_MASK, "contextBack") { back() }
        navigate(Page.HOME)
    }

    fun show(startInSkills: Boolean, onClosed: () -> Unit): JBPopup {
        if (startInSkills) navigate(Page.SKILLS)
        return JBPopupFactory.getInstance().createComponentPopupBuilder(content, search)
            .setFocusable(true)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .addListener(object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) {
                    dispose()
                    onClosed()
                }
            })
            .createPopup().also {
                popup = it
                it.show(RelativePoint(anchor, Point(0, -content.preferredSize.height)))
            }
    }

    private fun bind(key: Int, modifiers: Int, name: String, handler: () -> Unit) {
        search.inputMap.put(KeyStroke.getKeyStroke(key, modifiers), name)
        search.actionMap.put(name, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = handler()
        })
    }

    private fun back() {
        if (page != Page.HOME) navigate(if (page == Page.CHANGES) Page.FILES else Page.HOME)
    }

    private fun navigate(next: Page) {
        page = next
        pageTitle.text = page.title
        breadcrumb.isVisible = page != Page.HOME
        search.emptyText.text = when (page) {
            Page.SKILLS -> ui("搜索技能")
            Page.CHANGES -> ui("搜索 Git 改动")
            else -> ui("搜索文件名或路径")
        }
        if (search.text.isEmpty()) updateResults() else search.text = ""
        if (page == Page.SKILLS && skills == null && !loadingSkills) loadSkills()
        search.requestFocusInWindow()
    }

    private fun updateResults() {
        searchJob?.cancel()
        val input = search.text.trim()
        when {
            page == Page.SKILLS -> {
                val available = skills
                val matches = available.orEmpty().filter { it.label.contains(input, true) || it.path.contains(input, true) }
                replaceItems(when {
                    skillError -> listOf(Item(ui("技能加载失败，点击重试"), icon = AllIcons.Actions.Rerun, activate = ::loadSkills))
                    available == null -> listOf(Item(ui("正在读取项目技能…")))
                    matches.isEmpty() -> listOf(Item(if (input.isEmpty()) ui("当前项目没有可用技能") else ui("没有匹配的技能")))
                    else -> matches.map { skill ->
                        Item(skill.label, skill.path.replace('\\', '/').substringBeforeLast('/'), AllIcons.Actions.GroupBy,
                            activate = { choose(skill) })
                    }
                })
            }
            page == Page.HOME && input.isEmpty() -> {
                val rows = mutableListOf(
                    Item(ui("文件和目录"), icon = AllIcons.Nodes.Folder, hint = "›", activate = { navigate(Page.FILES) }),
                    Item(ui("技能"), icon = AllIcons.Actions.GroupBy, hint = "›", activate = { navigate(Page.SKILLS) }),
                    Item(ui("粘贴截图"), icon = AllIcons.Actions.MenuPaste, activate = {
                        popup?.cancel()
                        pasteScreenshot()
                    }),
                    Item(ui("图片…"), icon = AllIcons.FileTypes.Image, activate = { browse(Browse.IMAGES) }),
                    Item(ui("音频…"), icon = AllIcons.Actions.ListFiles, activate = { browse(Browse.AUDIO) }),
                )
                if (FileEditorManager.getInstance(project).selectedTextEditor?.selectionModel?.hasSelection() == true) {
                    rows.add(Item(ui("当前选区"), icon = AllIcons.Actions.Checked, activate = {
                        currentAttachment(project, true)?.takeIf { it.lines != null }?.let(::choose)
                    }))
                }
                if (recent.isNotEmpty()) {
                    rows.add(Item(ui("最近文件"), section = true))
                    rows.addAll(recent.take(18).map(::fileItem))
                }
                replaceItems(rows)
            }
            page == Page.FILES && input.isEmpty() -> replaceItems(buildList {
                add(browseItem())
                add(Item(ui("Git 改动"), icon = AllIcons.Actions.Diff, hint = "›", activate = { navigate(Page.CHANGES) }))
                if (roots.isNotEmpty()) {
                    add(Item(ui("项目目录"), section = true))
                    addAll(roots.take(10).map(::fileItem))
                }
                if (recent.isNotEmpty()) {
                    add(Item(ui("最近文件"), section = true))
                    addAll(recent.take(18).map(::fileItem))
                }
            })
            else -> {
                val searchingChanges = page == Page.CHANGES
                replaceItems(listOf(Item(ui("正在搜索…"))))
                searchJob = scope.launch {
                    if (input.isNotEmpty()) delay(100)
                    val query = if (searchingChanges) "git/$input" else input
                    val found = try {
                        readAction { findFiles(project, query, recent + roots) }
                    } catch (_: IndexNotReadyException) {
                        recent.filter { pathLabel(project, it.path).contains(input, true) }
                    }
                    replaceItems(buildList {
                        if (found.isEmpty()) add(Item(if (searchingChanges && input.isBlank()) ui("没有 Git 改动") else ui("没有匹配的文件或目录")))
                        else addAll(found.map(::fileItem))
                        if (!searchingChanges) add(browseItem())
                    })
                }
            }
        }
    }

    private fun loadSkills() {
        if (loadingSkills || disposed) return
        loadingSkills = true
        skillError = false
        updateResults()
        session.getInformation("skills/list", json("cwds" to listOfNotNull(session.cwd?.toString())), onFailure = {
            if (!disposed) {
                loadingSkills = false
                skillError = true
                if (page == Page.SKILLS) updateResults()
            }
        }) { result ->
            if (disposed) return@getInformation
            loadingSkills = false
            skills = result.arr("data").objects().flatMap { it.arr("skills").objects() }
                .filter { it.str("path").isNotBlank() && it.str("name").isNotBlank() && it.get("enabled")?.asBoolean != false }
                .distinctBy { it.str("path") }
                .map { Attachment(it.str("name"), it.str("path"), skill = true) }
            if (page == Page.SKILLS) updateResults()
        }
    }

    private fun fileItem(file: VirtualFile): Item {
        val relative = pathLabel(project, file.path)
        val parent = relative.replace('\\', '/').substringBeforeLast('/', "").ifEmpty { ui("项目根目录") }
        return Item(file.name.ifBlank { relative }, parent,
            if (file.isDirectory) AllIcons.Nodes.Folder else file.fileType.icon, file,
            hint = if (file == active && !file.isDirectory) ui("当前") else "",
            activate = { attachFile(project, file)?.let(::choose) })
    }

    private fun browseItem() = Item(ui("浏览文件和目录…"), icon = AllIcons.Nodes.Folder, activate = { browse() })

    private fun browse(mode: Browse = Browse.FILES) {
        popup?.cancel()
        val descriptor = when (mode) {
            Browse.FILES -> FileChooserDescriptorFactory.createAllButJarContentsDescriptor().withTitle(ui("添加文件和目录"))
            Browse.IMAGES -> FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor().withTitle(ui("添加图片")).withFileFilter(::isImageAttachment)
            Browse.AUDIO -> FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor().withTitle(ui("添加音频")).withFileFilter(::isAudioAttachment)
        }
        FileChooser.chooseFiles(descriptor, project, anchor, active) { files ->
            for (file in files) attachFile(project, file)?.let(attach)
        }
    }

    private fun choose(item: Attachment) {
        popup?.cancel()
        attach(item)
    }

    private fun replaceItems(rows: List<Item>) {
        items.clear()
        rows.forEach(items::addElement)
        list.selectedIndex = rows.indexOfFirst { it.activate != null }
        if (list.selectedIndex >= 0) list.ensureIndexIsVisible(list.selectedIndex)
        else if (rows.isNotEmpty()) list.ensureIndexIsVisible(0)
    }

    private fun moveSelection(step: Int) {
        var index = if (list.selectedIndex >= 0) list.selectedIndex + step else if (step > 0) 0 else items.size() - 1
        while (index in 0 until items.size()) {
            if (items[index].activate != null) {
                list.selectedIndex = index
                list.ensureIndexIsVisible(index)
                return
            }
            index += step
        }
    }

    override fun dispose() {
        disposed = true
        scope.cancel()
    }

    private inner class PickerRenderer : JPanel(BorderLayout(JBUI.scale(9), 0)), ListCellRenderer<Item> {
        private val icon = JBLabel()
        private val title = JBLabel().apply { putClientProperty("html.disable", true) }
        private val detail = JBLabel().apply {
            putClientProperty("html.disable", true)
            font = JBUI.Fonts.smallFont()
        }
        private val git = JBLabel().apply { font = JBUI.Fonts.smallFont().deriveFont(java.awt.Font.BOLD) }
        private val hint = JBLabel().apply { font = JBUI.Fonts.smallFont() }

        init {
            isOpaque = true
            add(icon, BorderLayout.WEST)
            add(JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(title)
                add(detail)
            }, BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                isOpaque = false
                add(git, BorderLayout.WEST)
                add(hint, BorderLayout.EAST)
            }, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(list: JList<out Item>, item: Item, index: Int,
                                                  selected: Boolean, focus: Boolean): Component {
            val mark = gitMark(project, item.file)
            icon.icon = item.icon
            icon.isVisible = item.icon != null
            title.text = item.title
            title.font = if (item.section) JBUI.Fonts.smallFont().deriveFont(java.awt.Font.BOLD) else JBUI.Fonts.label()
            title.foreground = if (item.section || item.activate == null) UIUtil.getContextHelpForeground() else JBColor.foreground()
            detail.text = item.detail
            detail.foreground = UIUtil.getContextHelpForeground()
            detail.isVisible = item.detail.isNotEmpty()
            git.text = mark?.label.orEmpty()
            git.foreground = mark?.let(::gitColor)
            git.isVisible = mark != null
            hint.text = item.hint
            hint.foreground = UIUtil.getContextHelpForeground()
            hint.isVisible = item.hint.isNotEmpty()
            border = if (item.section) JBUI.Borders.empty(9, 9, 3, 9) else JBUI.Borders.empty(5, 9)
            background = if (selected && item.activate != null) chatSelection else chatSurface
            toolTipText = listOfNotNull(item.file?.path, mark?.detail).joinToString(" · ").ifBlank { null }
            return this
        }
    }
}
