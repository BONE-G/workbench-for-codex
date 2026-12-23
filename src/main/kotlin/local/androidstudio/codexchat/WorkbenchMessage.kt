package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.html.ImageGeneratingProvider
import org.intellij.markdown.html.InlineLinkGeneratingProvider
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser
import org.intellij.markdown.parser.CancellationToken
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseEvent
import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.UIManager
import javax.swing.event.HyperlinkEvent
import javax.swing.text.DefaultCaret
import javax.swing.text.JTextComponent
import javax.swing.text.html.HTMLDocument
import javax.swing.text.html.HTMLEditorKit

@Service(Service.Level.APP)
internal class WorkbenchMarkdown : Disposable {
    // 布局预览等待索引时可能占满 Default，历史消息的排版不依赖项目索引。
    private val dispatcher = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "Codex Workbench Markdown").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    suspend fun render(text: String, projectRoot: String? = null) = withContext(dispatcher) {
        renderMarkdown(text, projectRoot, object : CancellationToken {
            override fun checkCancelled() { ensureActive() }
        })
    }

    override fun dispose() = dispatcher.close()
}

internal fun copyWorkbenchText(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))

// Swing 只有在扣掉上下内边距后仍有可用高度，才会按新宽度计算换行。
internal fun JTextComponent.fitTextWidth(textWidth: Int): Boolean {
    val minHeight = insets.top + insets.bottom + 1
    if (width == textWidth && height >= minHeight) return false
    setSize(textWidth, maxOf(height, minHeight))
    return true
}

internal class MessageCard(
    first: ChatEntry,
    private val project: Project,
    private val scope: CoroutineScope,
    private val layoutChanged: () -> Unit,
) : JPanel(BorderLayout()) {
    private val isUser = first.kind == "user"
    private val heading = JBLabel().apply {
        putClientProperty("html.disable", true)
        useWorkbenchFont(WorkbenchFontStyle.BOLD)
    }
    private val messageColor = UIManager.getColor("Button.foreground")
    private val plain = JBTextArea().apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        useWorkbenchFont()
        if (messageColor != null) foreground = messageColor
        border = JBUI.Borders.empty(3, 1, 2, 1)
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    private var displayed: JTextComponent = plain
    private val copyAction = chatButton(icon = AllIcons.Actions.Copy, hint = ui("复制内容")).apply {
        addActionListener { copyWorkbenchText(state?.text.orEmpty()) }
    }
    private val attachments = if (isUser) TranscriptAttachments(project) else null
    private val body = if (isUser) ChatSurface(chatSelection, outlined = false).apply {
        layout = BorderLayout()
        border = JBUI.Borders.empty(4, 10, 9, 6)
    } else JPanel(BorderLayout()).apply { isOpaque = false }
    private var state: ChatEntry? = null
    private var markdownJob: Job? = null

    init {
        alignmentX = Component.LEFT_ALIGNMENT
        isOpaque = false
        border = if (isUser) JBUI.Borders.empty(7, 35, 7, 1) else JBUI.Borders.empty(6, 4)
        body.add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(heading, BorderLayout.CENTER)
            add(copyAction, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        body.add(plain, BorderLayout.CENTER)
        if (attachments != null) body.add(attachments, BorderLayout.SOUTH)
        add(body, BorderLayout.CENTER)
        update(first)
    }

    fun fitMessageWidth(width: Int): Boolean {
        if (!displayed.isVisible) return false
        val textWidth = (width - insets.left - insets.right - body.insets.left - body.insets.right).coerceAtLeast(1)
        return displayed.fitTextWidth(textWidth)
    }

    fun update(entry: ChatEntry, languageChanged: Boolean = false): Boolean {
        val previous = state
        if (entry == previous && !languageChanged) return false
        if (entry != previous) state = entry
        heading.text = entry.title.take(110) + if (entry.done) "" else if (isUser) ui(" · 发送中") else ui(" · 进行中")
        heading.toolTipText = entry.title
        copyAction.isVisible = entry.done && entry.text.isNotBlank()
        if (languageChanged) {
            copyAction.toolTipText = ui("复制内容")
            copyAction.accessibleContext.accessibleName = copyAction.toolTipText
        }
        attachments?.update(entry.attachments, languageChanged)
        if (previous?.text == entry.text && previous.done == entry.done && previous.kind == entry.kind) return true

        markdownJob?.cancel()
        val oldText = previous?.text.orEmpty()
        if (oldText != entry.text) {
            if (oldText.isNotEmpty() && entry.text.startsWith(oldText)) plain.append(entry.text.substring(oldText.length))
            else plain.text = entry.text
        }
        showText(plain, entry.text.isNotBlank())
        if (entry.done && entry.text.isNotBlank() && (entry.kind == "answer" || entry.kind == "plan")) {
            markdownJob = scope.launch(ModalityState.any().asContextElement()) {
                val renderer = ApplicationManager.getApplication().getService(WorkbenchMarkdown::class.java)
                val rendered = renderer.render(entry.text, project.basePath) ?: return@launch
                val current = state ?: return@launch
                if (!current.done || current.text != entry.text || current.kind != entry.kind) return@launch
                val html = JEditorPane().apply {
                    editorKit = HTMLEditorKit()
                    putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
                    useWorkbenchFont()
                    if (messageColor != null) foreground = messageColor
                    isEditable = false
                    isOpaque = false
                    border = JBUI.Borders.empty(0, 1)
                    document = rendered
                    addHyperlinkListener { event ->
                        if (event.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
                        val href = event.description ?: return@addHyperlinkListener
                        if (safeWebUrl(href)) {
                            BrowserUtil.browse(href)
                        } else if (href.startsWith("file:")) {
                            openFileLink(href, event.inputEvent as? MouseEvent)
                        }
                    }
                }
                showText(html, true)
                layoutChanged()
            }
        }
        return true
    }

    private fun openFileLink(href: String, click: MouseEvent?) {
        val root = project.basePath ?: return
        scope.launch(Dispatchers.IO) {
            val target = projectFileLink(root, href)
            val file = target?.let {
                val local = LocalFileSystem.getInstance()
                local.findFileByNioFile(it.path) ?: local.refreshAndFindFileByNioFile(it.path)
            }
            withContext(Dispatchers.EDT) {
                if (project.isDisposed) return@withContext
                if (target != null && file != null && file.isValid) {
                    openWorkbenchFile(project, file, target.line, target.column)
                } else if (displayed.isShowing) {
                    val point = click?.let { RelativePoint(it) } ?: RelativePoint.getCenterOf(displayed)
                    val message = JBLabel(ui("无法打开链接，文件不存在或不在当前项目中。"))
                    JBPopupFactory.getInstance().createBalloonBuilder(message).setFadeoutTime(3500)
                        .createBalloon().show(point, Balloon.Position.above)
                }
            }
        }
    }

    private fun showText(text: JTextComponent, visible: Boolean) {
        if (displayed !== text) {
            body.remove(displayed)
            if (text === plain) plain.useWorkbenchFont()
            displayed = text
            body.add(displayed, BorderLayout.CENTER)
        }
        displayed.isVisible = visible
    }

    fun cancelRendering() { markdownJob?.cancel() }

    override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

private val windowsLink = Regex("^[a-zA-Z]:/")

// 尖括号里的本地路径或网址可能被识别为 AUTOLINK，默认生成的 href 为空。
private class WorkbenchFlavour : GFMFlavourDescriptor() {
    override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> {
        val providers = super.createHtmlGeneratingProviders(linkMap, baseURI).toMutableMap()
        // 旧版 Markdown 会过滤图片说明中的中文和标点。用原始说明构建属性，由 Jsoup 转义。
        providers[MarkdownElementTypes.IMAGE] = object : ImageGeneratingProvider(linkMap, baseURI) {
            override fun renderLink(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode, info: RenderInfo) {
                val caption = info.label.getTextInNode(text).toString().removeSurrounding("[", "]")
                val image = Element("img").attr("src", info.destination.toString()).attr("alt", caption)
                visitor.consumeHtml(image.outerHtml())
            }
        }
        providers[MarkdownElementTypes.INLINE_LINK] = object : InlineLinkGeneratingProvider(baseURI, true) {
            override fun getRenderInfo(text: String, node: ASTNode): RenderInfo? {
                val info = super.getRenderInfo(text, node) ?: return null
                if (info.destination.isNotEmpty()) return info
                val link = node.findChildOfType(MarkdownElementTypes.AUTOLINK) ?: return info
                val path = link.getTextInNode(text).toString().removeSurrounding("<", ">").replace('\\', '/')
                if (!windowsLink.containsMatchIn(path) && !path.startsWith("file:/") && !safeWebUrl(path)) return info
                return info.copy(destination = LinkMap.normalizeDestination(path, true))
            }
        }
        return providers
    }
}

internal data class ProjectFileLink(val path: Path, val line: Int?, val column: Int)

// 先分离 Codex 的 :行:列 或 #L行C列，避免 Windows 把行号当成文件名的一部分。
private val linkPosition = Regex("""(?::|#L)(\d+)(?:[:C](\d+))?(?:-L\d+)?\z""")

internal fun projectFileLink(root: String, href: String): ProjectFileLink? = runCatching {
    val position = linkPosition.find(href)
    val line = position?.groupValues?.get(1)?.toInt()
    val column = position?.groups?.get(2)?.value?.toInt() ?: 1
    if ((line != null && line < 1) || column < 1) return null
    val uri = URI(if (position == null) href else href.substring(0, position.range.first))
    if (uri.scheme != "file" || uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null ||
        uri.path == null || uri.path.startsWith("//") || '\\' in uri.path) return null
    val base = Path.of(root).normalize()
    val file = Path.of(uri).normalize()
    if (!file.startsWith(base)) return null
    if (!Files.isRegularFile(file) && (line != null || !Files.isDirectory(file))) return null
    val actual = file.toRealPath()
    if (!actual.startsWith(base.toRealPath())) return null
    ProjectFileLink(actual, line, column)
}.getOrNull()

// 图片在工作台里也是文字链接。只合并紧挨着的同一目标，保留正文、列表项和表格各自的引用。
private fun mergeAdjacentFileLinks(first: Element, second: Element): Element {
    fun container(link: Element): Element {
        var item = link
        while (true) {
            val parent = item.parent() ?: return item
            if (parent.childNodeSize() != 1) return item
            when (parent.tagName()) {
                "p", "strong", "em", "b", "i", "span" -> item = parent
                else -> return item
            }
        }
    }
    val left = container(first)
    val right = container(second)
    var before = right.previousSibling()
    while (before is TextNode && before.isBlank || before?.nodeName() == "br") before = before.previousSibling()
    if (before !== left) return second

    // 优先保留图片说明。没有说明时，普通链接比自动提取的文件名更有用。
    fun priority(link: Element) = when {
        !link.hasAttr("alt") -> 1
        link.attr("alt").isBlank() -> 0
        else -> 2
    }
    while (right.previousSibling() !== left) right.previousSibling()!!.remove()
    if (priority(second) > priority(first)) {
        left.remove()
        return second
    }
    right.remove()
    return first
}

private fun renderMarkdown(text: String, projectRoot: String?, cancellationToken: CancellationToken): HTMLDocument? = runCatching {
    val flavour = WorkbenchFlavour()
    val tree = MarkdownParser(flavour, cancellationToken = cancellationToken).buildMarkdownTreeFromString(text)
    val html = Jsoup.parseBodyFragment(HtmlGenerator(text, tree, flavour).generateHtml())
    // 清理 HTML 前补齐相对链接。只有点击时才检查目标文件和真实项目边界。
    val projectUri by lazy {
        projectRoot?.let {
            val dir = it.replace('\\', '/').trimEnd('/') + "/"
            URI("file", "", if (windowsLink.containsMatchIn(dir)) "/$dir" else dir, null)
        }
    }
    var previousLink: Element? = null
    var previousTarget: URI? = null
    for (link in html.select("a[href], img[src]")) {
        val image = link.tagName() == "img"
        val destination = link.attr(if (image) "src" else "href").replace(" ", "%20")
        if (!image && safeWebUrl(destination)) continue
        link.removeAttr("href")
        // Markdown 会把 Windows 的反斜杠转成 %5C。只规范化本地路径，不改写网页地址。
        val href = destination.replace("%5C", "/", ignoreCase = true).replace('\\', '/')
        val local = when {
            windowsLink.containsMatchIn(href) -> "file:///$href"
            href.startsWith("file:/") -> href
            href.startsWith("/") && !href.startsWith("//") -> "file://$href"
            else -> {
                // 先去掉行号，否则 URI 会把 Main.kt:12 解析成自定义协议。
                val path = runCatching { URI(href.replace(linkPosition, "")) }.getOrNull() ?: continue
                if (path.isAbsolute || path.rawAuthority != null || path.rawQuery != null || path.rawFragment != null ||
                    path.path.isNullOrBlank() || path.path.startsWith('/') || '\\' in path.path) continue
                projectUri?.resolve("./$href")?.toASCIIString() ?: continue
            }
        }
        if (image) {
            // 仅展示可点击的本地图片标题，不在渲染历史时加载图片。
            link.text(link.attr("alt").ifBlank { href.substringAfterLast('/') })
            if (link.closest("a") != null) {
                link.tagName("span")
                continue
            }
            link.tagName("a")
        }
        link.attr("href", local)
        // 不读取磁盘，保留完整行列号和片段，避免合并同一源文件的不同跳转位置。
        val target = runCatching { URI(local).normalize() }.getOrNull() ?: continue
        previousLink = if (target == previousTarget && previousLink != null) {
            mergeAdjacentFileLinks(previousLink, link)
        } else link
        previousTarget = target
    }
    val safe = Safelist.basic().addProtocols("a", "href", "file")
        .addTags("pre", "code", "h1", "h2", "h3", "table", "thead", "tbody", "tr", "td", "th", "hr")
    val cleaned = Cleaner(safe).clean(html).body().html()
    val kit = HTMLEditorKit()
    val document = kit.createDefaultDocument() as HTMLDocument
    document.asynchronousLoadPriority = -1
    // 一行过长的代码会抬高整份 HTML 的最小宽度，导致其他段落也在右侧被裁掉。
    document.styleSheet.addRule("""
        body { margin: 0; overflow-wrap: anywhere; }
        p { margin-top: 5px; margin-bottom: 7px; }
        pre { white-space: pre-wrap; font-size: 100%; }
        code { font-size: 100%; font-family: 'JetBrains Mono', Consolas, Monospaced; }
    """.trimIndent())
    StringReader("<html><body>$cleaned</body></html>").use { kit.read(it, document, 0) }
    document
}.getOrElse {
    if (it is CancellationException || it is Error) throw it
    null
}
