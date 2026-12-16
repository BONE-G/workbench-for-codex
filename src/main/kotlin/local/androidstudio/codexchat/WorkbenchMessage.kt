package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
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
import org.intellij.markdown.html.InlineLinkGeneratingProvider
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser
import org.intellij.markdown.parser.CancellationToken
import org.jsoup.Jsoup
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import javax.swing.JEditorPane
import javax.swing.JButton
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

    suspend fun render(text: String) = withContext(dispatcher) {
        renderMarkdown(text, object : CancellationToken {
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
    private val applySnippet: (String) -> Unit,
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
    private val snippetActions = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false }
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
        body.add(attachments ?: snippetActions, BorderLayout.SOUTH)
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
            for (button in snippetActions.components.filterIsInstance<JButton>()) button.text = ui("应用首个代码块…")
        }
        attachments?.update(entry.attachments, languageChanged)
        if (previous?.text == entry.text && previous.done == entry.done && previous.kind == entry.kind) return true

        markdownJob?.cancel()
        snippetActions.removeAll()
        snippetActions.isVisible = false
        val oldText = previous?.text.orEmpty()
        if (oldText != entry.text) {
            if (oldText.isNotEmpty() && entry.text.startsWith(oldText)) plain.append(entry.text.substring(oldText.length))
            else plain.text = entry.text
        }
        showText(plain, entry.text.isNotBlank())
        if (entry.done && entry.text.isNotBlank() && (entry.kind == "answer" || entry.kind == "plan")) {
            markdownJob = scope.launch(ModalityState.any().asContextElement()) {
                val renderer = ApplicationManager.getApplication().getService(WorkbenchMarkdown::class.java)
                val rendered = renderer.render(entry.text) ?: return@launch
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
                    document = rendered.document
                    addHyperlinkListener { event ->
                        if (event.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
                        val href = event.description ?: return@addHyperlinkListener
                        if (safeWebUrl(href)) {
                            BrowserUtil.browse(href)
                        } else if (href.startsWith("file:")) {
                            val root = project.basePath ?: return@addHyperlinkListener
                            scope.launch openFile@{
                                val path = withContext(Dispatchers.IO) { projectFileLink(root, href) } ?: return@openFile
                                if (!project.isDisposed) openWorkbenchAttachment(project, Attachment(path.fileName.toString(), path.toString()))
                            }
                        }
                    }
                }
                showText(html, true)
                if (entry.kind == "answer") rendered.snippet?.let { snippet ->
                    snippetActions.add(chatButton(ui("应用首个代码块…")).apply { addActionListener { applySnippet(snippet) } })
                    snippetActions.isVisible = true
                }
                layoutChanged()
            }
        }
        return true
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

internal data class RenderedMarkdown(val document: HTMLDocument, val snippet: String?)
private val codeBlock = Regex("(?s)```[^\\r\\n]*\\r?\\n(.*?)```")
private val windowsLink = Regex("^[a-zA-Z]:/")

// 无空格的 <D:/...> 在内置解析器中会变成 AUTOLINK，默认生成的 href 为空。
private class WorkbenchFlavour : GFMFlavourDescriptor() {
    override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> {
        val providers = super.createHtmlGeneratingProviders(linkMap, baseURI).toMutableMap()
        providers[MarkdownElementTypes.INLINE_LINK] = object : InlineLinkGeneratingProvider(baseURI, true) {
            override fun getRenderInfo(text: String, node: ASTNode): RenderInfo? {
                val info = super.getRenderInfo(text, node) ?: return null
                if (info.destination.isNotEmpty()) return info
                val link = node.findChildOfType(MarkdownElementTypes.AUTOLINK) ?: return info
                val path = link.getTextInNode(text).toString().removeSurrounding("<", ">")
                if (!windowsLink.containsMatchIn(path)) return info
                return info.copy(destination = LinkMap.normalizeDestination(path, true))
            }
        }
        return providers
    }
}

internal fun projectFileLink(root: String, href: String): Path? = runCatching {
    val uri = URI(href)
    if (uri.scheme != "file" || uri.rawAuthority != null || uri.path == null ||
        uri.path.startsWith("//") || '\\' in uri.path) return null
    val base = Path.of(root).normalize()
    val file = Path.of(uri).normalize()
    if (!file.startsWith(base) || !Files.isRegularFile(file)) return null
    file.toRealPath().takeIf { it.startsWith(base.toRealPath()) }
}.getOrNull()

private fun renderMarkdown(text: String, cancellationToken: CancellationToken): RenderedMarkdown? = runCatching {
    val flavour = WorkbenchFlavour()
    val tree = MarkdownParser(flavour, cancellationToken = cancellationToken).buildMarkdownTreeFromString(text as CharSequence)
    val html = Jsoup.parseBodyFragment(HtmlGenerator(text, tree, flavour).generateHtml())
    // 将 Codex 返回的绝对路径保留成短链接，仅在点击后校验项目边界。
    for (link in html.select("a[href]")) {
        val href = link.attr("href").replace(" ", "%20")
        if (windowsLink.containsMatchIn(href)) link.attr("href", "file:///$href")
        else if (href.startsWith("/") && !href.startsWith("//")) link.attr("href", "file://$href")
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
    RenderedMarkdown(document, codeBlock.find(text)?.groupValues?.get(1))
}.getOrElse {
    if (it is CancellationException || it is Error) throw it
    null
}
