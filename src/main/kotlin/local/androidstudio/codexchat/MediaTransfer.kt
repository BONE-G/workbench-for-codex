package local.androidstudio.codexchat

import com.intellij.openapi.application.PathManager
import java.awt.Image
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
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.TransferHandler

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
