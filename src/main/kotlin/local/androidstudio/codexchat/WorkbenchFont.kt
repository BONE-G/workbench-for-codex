package local.androidstudio.codexchat

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.util.messages.Topic
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.StartupUiUtil
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.util.Locale
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel

private const val CUSTOM_KEY = "local.codexChat.font.custom"
private const val FAMILY_KEY = "local.codexChat.font.family"
private const val SIZE_KEY = "local.codexChat.font.size"
private const val DEFAULT_SIZE = 16
private val sizes = 10..32
private val defaultFamily by lazy {
    listOf("Microsoft YaHei UI", "Noto Sans SC").firstOrNull { family ->
        Font(family, Font.PLAIN, DEFAULT_SIZE).family.equals(family, true)
    } ?: JBUI.Fonts.label().family
}

internal data class WorkbenchFontSettings(
    val custom: Boolean = false,
    val family: String = defaultFamily,
    val size: Int = DEFAULT_SIZE,
) {
    fun resolve(): Font {
        if (!custom) return JBUI.Fonts.label()
        // 保存逻辑字号，切换显示缩放时重新计算，不把缩放后的值写回设置。
        return StartupUiUtil.getFontWithFallback(family, Font.PLAIN, JBUI.scale(size).toFloat()).deriveFont(Font.PLAIN)
    }

    fun save(settings: PropertiesComponent) {
        settings.setValue(CUSTOM_KEY, custom, false)
        settings.setValue(FAMILY_KEY, family, defaultFamily)
        settings.setValue(SIZE_KEY, size, DEFAULT_SIZE)
    }

    companion object {
        fun read(settings: PropertiesComponent) = WorkbenchFontSettings(
            settings.getBoolean(CUSTOM_KEY, false),
            settings.getValue(FAMILY_KEY)?.takeIf { it.isNotBlank() } ?: defaultFamily,
            settings.getInt(SIZE_KEY, DEFAULT_SIZE).takeIf { it in sizes } ?: DEFAULT_SIZE,
        )
    }
}

internal fun interface WorkbenchFontListener {
    fun fontChanged()

    companion object {
        val TOPIC = Topic.create("Codex Workbench font", WorkbenchFontListener::class.java)
    }
}

internal fun workbenchFont(): Font {
    val settings = ApplicationManager.getApplication()?.getService(PropertiesComponent::class.java)
    if (settings == null || !settings.getBoolean(CUSTOM_KEY, false)) return JBUI.Fonts.label()
    return WorkbenchFontSettings.read(settings).resolve()
}

internal enum class WorkbenchFontStyle {
    TEXT, BOLD, SMALL, CODE;

    fun from(base: Font): Font = when (this) {
        TEXT -> base
        BOLD -> base.deriveFont(Font.BOLD)
        SMALL -> base.deriveFont(base.size2D * JBUI.Fonts.smallFont().size2D / JBUI.Fonts.label().size2D)
        CODE -> Font(Font.MONOSPACED, Font.PLAIN, base.size).deriveFont(base.size2D)
    }
}

private const val FONT_STYLE = "codex.workbench.fontStyle"

internal fun JComponent.useWorkbenchFont(style: WorkbenchFontStyle = WorkbenchFontStyle.TEXT) {
    putClientProperty(FONT_STYLE, style)
    font = style.from(workbenchFont())
}

// 只刷新工作台标记过的组件，保留输入、选区、已展开的卡片和正在接收的消息。
internal fun refreshWorkbenchFonts(root: JComponent, base: Font) {
    val style = root.getClientProperty(FONT_STYLE) as? WorkbenchFontStyle
    if (style != null) root.font = style.from(base)
    for (child in root.components) if (child is JComponent) refreshWorkbenchFonts(child, base)
}

internal class WorkbenchFontPanel : JPanel(BorderLayout(0, JBUI.scale(4))) {
    private val caption = JBLabel()
    private val follow = JBRadioButton()
    private val custom = JBRadioButton()
    private val family = ComboBox(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames(Locale.ENGLISH)).apply {
        prototypeDisplayValue = "Microsoft YaHei UI    "
    }
    private val sizeSelector = ComboBox(sizes.toList().toTypedArray())
    private val sizeLabel = JBLabel().apply { labelFor = sizeSelector }
    private val preview = JBLabel()

    init {
        alignmentX = Component.LEFT_ALIGNMENT
        ButtonGroup().apply {
            add(follow)
            add(custom)
        }
        add(JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            add(caption)
            add(follow)
            add(custom)
        }, BorderLayout.NORTH)
        add(JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            add(family)
            add(sizeLabel)
            add(sizeSelector)
            add(preview)
        }, BorderLayout.CENTER)
        custom.addItemListener { updatePreview() }
        family.addActionListener { updatePreview() }
        sizeSelector.addActionListener { updatePreview() }
    }

    fun refreshLabels() {
        caption.text = ui("工作台字体")
        follow.text = ui("跟随系统设置")
        custom.text = ui("自定义")
        family.accessibleContext.accessibleName = ui("字体")
        sizeLabel.text = ui("字号")
        preview.text = ui("预览 Aa 123")
    }

    fun restore(value: WorkbenchFontSettings) {
        family.model.selectedItem = value.family
        sizeSelector.selectedItem = value.size
        if (value.custom) custom.isSelected = true else follow.isSelected = true
        updatePreview()
    }

    fun snapshot() = WorkbenchFontSettings(
        custom.isSelected, family.selectedItem as? String ?: defaultFamily,
        sizeSelector.selectedItem as? Int ?: DEFAULT_SIZE,
    )

    private fun updatePreview() {
        family.isEnabled = custom.isSelected
        sizeLabel.isEnabled = custom.isSelected
        sizeSelector.isEnabled = custom.isSelected
        preview.font = snapshot().resolve()
    }
}
