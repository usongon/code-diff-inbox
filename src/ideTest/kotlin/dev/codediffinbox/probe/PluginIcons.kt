package dev.codediffinbox.probe

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.newui.PluginLogo
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.util.IconLoader
import dev.codediffinbox.ui.ReviewFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.JLabel

/** 使用实际安装包的类加载器和平台渲染器校验图标，避免路径不对时静默回退到占位图。 */
internal suspend fun verifyIcons(file: ReviewFile, root: Path, log: (String) -> Unit) {
    val descriptor = requireNotNull(PluginManagerCore.getPlugin(PluginId.getId("dev.codediffinbox")))
    check(descriptor.name == "Code Diff Inbox")
    check(file.fileType.name == "dev.codediffinbox.File" && file.fileType.description == descriptor.name)
    val logo = IconLoader.getIcon("/META-INF/pluginIcon.svg", ReviewFile::class.java)
    val tab = requireNotNull(file.fileType.icon)
    val iconHost = JLabel()
    check(file.fileType.isReadOnly && file.fileType.isBinary)
    fun pixels(icon: Icon, size: Int): IntArray {
        check(icon.iconWidth == size && icon.iconHeight == size)
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            icon.paintIcon(iconHost, g, 0, 0)
        } finally {
            g.dispose()
        }
        return image.getRGB(0, 0, size, size, null, 0, size)
    }

    val hide = IconLoader.getIcon("/icons/hideFiles.svg", ReviewFile::class.java)
    val show = IconLoader.getIcon("/icons/showFiles.svg", ReviewFile::class.java)
    check(!pixels(hide, 16).contentEquals(pixels(show, 16)))
    for ((icon, size) in listOf(logo to 40, tab to 16, hide to 16, show to 16)) {
        val light = pixels(IconLoader.getDarkIcon(icon, false), size)
        val dark = pixels(IconLoader.getDarkIcon(icon, true), size)
        for (variant in listOf(light, dark)) {
            check(variant.count { it ushr 24 > 100 } in (size * size / 8)..(size * size * 3 / 4))
        }
        check(!light.contentEquals(dark))
    }
    for (id in listOf("Committed", "Disk", "Worktrees")) {
        val action = requireNotNull(ActionManager.getInstance().getAction("dev.codediffinbox.$id"))
        check(action.templatePresentation.text.startsWith("${descriptor.name} · "))
        check(pixels(requireNotNull(action.templatePresentation.icon), 16).contentEquals(pixels(tab, 16)))
    }
    val preview = BufferedImage(480, 156, BufferedImage.TYPE_INT_RGB)
    val g = preview.createGraphics()
    try {
        g.scale(2.0, 2.0)
        for (dark in listOf(false, true)) {
            val x = if (dark) 120 else 0
            g.color = if (dark) Color(0x23252b) else Color(0xf7f8fa)
            g.fillRect(x, 0, 120, 78)
            IconLoader.getDarkIcon(logo, dark).paintIcon(iconHost, g, x + 20, 19)
            IconLoader.getDarkIcon(tab, dark).paintIcon(iconHost, g, x + 82, 31)
        }
    } finally {
        g.dispose()
    }
    withContext(Dispatchers.IO) { ImageIO.write(preview, "png", root.resolve("icons.png").toFile()) }
    val palette = listOf(false, true).flatMap { dark ->
        pixels(IconLoader.getDarkIcon(logo, dark), 40).filter { it ushr 24 == 255 }
    }.toSet()
    withTimeout(6000) {
        while (true) {
            val actual = PluginLogo.getIcon(descriptor, false, false, false)
            val colors = pixels(actual, 40)
            if (colors.count { it in palette } >= 40) break
            delay(90)
        }
    }
    log("Plugin id=${descriptor.pluginId.idString}, name=${descriptor.name}, version=${descriptor.version}")
    log("IDE plugin manager logo, light/dark 40px, tab/actions/sidebar 16px passed")
}
