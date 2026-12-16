package local.androidstudio.codexchat

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.event.InputEvent
import java.awt.image.BufferedImage
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.swing.Icon
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.TransferHandler
import kotlin.math.roundToInt

// Studio 的编辑器粘贴动作只取文本，纯截图不会经过 Swing 的 TransferHandler。
// 只为输入框中的图片启用本动作，普通文本仍交给 IDE 处理。
internal class PasteScreenshotAction(
    private val clipboard: Clipboard,
    val paste: () -> Unit,
) : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    fun canPaste(): Boolean = try {
        clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)
    } catch (_: IllegalStateException) {
        false
    }

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = canPaste()
    }

    override fun actionPerformed(event: AnActionEvent) = paste()
}

internal fun readClipboardImage(clipboard: Clipboard): Image {
    val contents = clipboard.getContents(null)
    check(contents != null && contents.isDataFlavorSupported(DataFlavor.imageFlavor)) {
        ui("剪贴板中没有图片，请先截图再粘贴。")
    }
    return contents.getTransferData(DataFlavor.imageFlavor) as? Image ?: error(ui("无法读取剪贴板图片"))
}

internal class MediaTransferHandler(
    private val textTransfer: TransferHandler?,
    private val onFiles: (List<File>) -> Unit,
    private val onImage: (Image) -> Unit,
) : TransferHandler() {
    override fun canImport(support: TransferSupport): Boolean {
        if (!support.dataFlavors.any(::isAttachmentFlavor)) return textTransfer?.canImport(support) == true
        if (support.isDrop) {
            if (support.sourceDropActions and COPY == 0) return false
            support.dropAction = COPY
        }
        return true
    }

    override fun importData(support: TransferSupport): Boolean {
        if (support.isDrop && support.dataFlavors.any(::isAttachmentFlavor) && !canImport(support)) return false
        return importMedia(support.transferable) || textTransfer?.importData(support) == true
    }

    override fun canImport(component: JComponent, flavors: Array<DataFlavor>): Boolean =
        flavors.any(::isAttachmentFlavor) || textTransfer?.canImport(component, flavors) == true

    override fun importData(component: JComponent, data: Transferable): Boolean =
        importMedia(data) || textTransfer?.importData(component, data) == true

    override fun getSourceActions(component: JComponent): Int = textTransfer?.getSourceActions(component) ?: NONE

    override fun exportToClipboard(component: JComponent, clipboard: Clipboard, action: Int) {
        textTransfer?.exportToClipboard(component, clipboard, action)
    }

    override fun exportAsDrag(component: JComponent, event: InputEvent, action: Int) {
        textTransfer?.exportAsDrag(component, event, action)
    }

    private fun importMedia(data: Transferable): Boolean {
        if (data.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val files = runCatching { data.getTransferData(DataFlavor.javaFileListFlavor) as? List<*> }
                .getOrNull().orEmpty().filterIsInstance<File>()
            if (files.isNotEmpty()) {
                onFiles(files)
                return true
            }
        }
        if (data.isDataFlavorSupported(DataFlavor.imageFlavor)) {
            val image = runCatching { data.getTransferData(DataFlavor.imageFlavor) as? Image }.getOrNull()
            if (image != null) {
                onImage(image)
                return true
            }
        }
        return false
    }

    private fun isAttachmentFlavor(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor || flavor == DataFlavor.javaFileListFlavor
}

private const val THUMBNAIL_WIDTH = 48
private const val THUMBNAIL_HEIGHT = 32

internal class AttachmentThumbnail(private val image: BufferedImage? = null) : Icon {
    override fun getIconWidth() = JBUI.scale(THUMBNAIL_WIDTH)
    override fun getIconHeight() = JBUI.scale(THUMBNAIL_HEIGHT)

    override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
        if (image == null) {
            val icon = AllIcons.FileTypes.Image
            icon.paintIcon(c, g, x + (iconWidth - icon.iconWidth) / 2, y + (iconHeight - icon.iconHeight) / 2)
            return
        }
        val scale = minOf(iconWidth.toDouble() / image.width, iconHeight.toDouble() / image.height)
        val w = (image.width * scale).roundToInt().coerceAtLeast(1)
        val h = (image.height * scale).roundToInt().coerceAtLeast(1)
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(image, x + (iconWidth - w) / 2, y + (iconHeight - h) / 2, w, h, null)
        } finally {
            graphics.dispose()
        }
    }
}

internal fun readAttachmentThumbnail(path: String): BufferedImage? = try {
    // 预览仅处理本地草稿。读取首帧时直接降采样，避免为缩略图解码整张长截图。
    val file = Path.of(path)
    if (!file.isAbsolute || !Files.isRegularFile(file, NOFOLLOW_LINKS)) null
    else Files.newInputStream(file, NOFOLLOW_LINKS).use { stream ->
        MemoryCacheImageInputStream(stream).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(input, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0 || width.toLong() * height > 128_000_000L) return null
                // 预留三倍像素供高分屏绘制。
                val step = maxOf((width - 1) / (THUMBNAIL_WIDTH * 3), (height - 1) / (THUMBNAIL_HEIGHT * 3)) + 1
                val params = reader.defaultReadParam
                params.setSourceSubsampling(step, step, 0, 0)
                reader.read(0, params)
            } finally {
                reader.dispose()
            }
        }
    }
} catch (_: Exception) {
    // 不支持的格式、文件已移除等情况保留原附件按钮。
    null
}

private fun clipboardDirectory(): Path = Path.of(PathManager.getSystemPath(), "codex-workbench", "clipboard")

internal fun clearPreviousClipboardImages(
    directory: Path = clipboardDirectory(),
    cutoffMillis: Long = ManagementFactory.getRuntimeMXBean().startTime,
): Int {
    if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || Files.isSymbolicLink(directory.parent)) return 0
    var deleted = 0
    Files.newDirectoryStream(directory, "screenshot-*.png").use { paths ->
        for (path in paths) {
            if (Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis() < cutoffMillis && Files.deleteIfExists(path)) deleted++
        }
    }
    return deleted
}

internal fun saveClipboardImage(
    image: Image,
    directory: Path = clipboardDirectory(),
): Attachment {
    val pixels = if (image is BufferedImage) image else {
        val loaded = ImageIcon(image)
        require(loaded.iconWidth > 0 && loaded.iconHeight > 0) { ui("无法读取剪贴板图片") }
        BufferedImage(loaded.iconWidth, loaded.iconHeight, BufferedImage.TYPE_INT_ARGB).also {
            val graphics = it.createGraphics()
            try { graphics.drawImage(loaded.image, 0, 0, null) } finally { graphics.dispose() }
        }
    }
    Files.createDirectories(directory)
    val file = Files.createTempFile(directory, "screenshot-", ".png").toAbsolutePath()
    try {
        check(ImageIO.write(pixels, "png", file.toFile())) { ui("无法保存剪贴板图片") }
        return Attachment(file.fileName.toString(), file.toString(), image = true, clipboardCopy = true)
    } catch (error: Exception) {
        Files.deleteIfExists(file)
        throw error
    }
}

internal fun discardClipboardCopy(attachment: Attachment) {
    if (attachment.clipboardCopy) runCatching { Files.deleteIfExists(Path.of(attachment.path)) }
}
