package dev.codediffinbox.probe

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ex.ApplicationEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.WindowManager
import com.intellij.util.xmlb.XmlSerializer
import dev.codediffinbox.core.Comparison
import dev.codediffinbox.core.Lines
import dev.codediffinbox.ui.NativeDiff
import dev.codediffinbox.ui.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.JTabbedPane

class IdeProbe : ProjectActivity {
    override suspend fun execute(project: Project) {
        val root = Path.of(System.getProperty("code.diff.inbox.test.root") ?: return)
        check(Path.of(PathManager.getConfigPath()) == root.resolve("config"))
        check(Path.of(PathManager.getSystemPath()) == root.resolve("system"))
        val base = Path.of(requireNotNull(project.basePath))
        // A second, deliberately empty project supplies a real IDE frame. Only the first runs the probe.
        if (base == root.resolve("window-peer") && Files.isExecutable(root.resolve("FocusPeer"))) return
        check(base == root.resolve("project"))
        val reopen = java.lang.Boolean.getBoolean("code.diff.inbox.test.reopen")
        fun log(message: String) {
            val report = root.resolve(if (reopen) "restored.txt" else "result.txt")
            Files.writeString(report, message + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }

        var code = 1
        try {
            log("project ready")
            val text = withContext(Dispatchers.IO) { Files.readString(root.resolve("审查 分支/File17.kt")) }
            withContext(Dispatchers.EDT) {
                val frame = withTimeout(30000) {
                    while (WindowManager.getInstance().getFrame(project)?.isShowing != true) delay(50)
                    requireNotNull(WindowManager.getInstance().getFrame(project))
                }
                val scenario = Scenario(project, root, frame, ::log)
                if (reopen) {
                    scenario.restore()
                    return@withContext
                }
                if (java.lang.Boolean.getBoolean("code.diff.inbox.test.bench")) {
                    scenario.benchmark()
                    return@withContext
                }
                scenario.run()
                folding(project, frame, ::log)
                for (split in listOf(false, true)) {
                    val diff = NativeDiff(project, "File17.kt", Comparison(Lines(""), Lines(text)), "B", "HEAD", split)
                    val dialog = JDialog(frame, "Code Diff Inbox · 沙箱验证", false)
                    val tabs = JTabbedPane()
                    try {
                        tabs.addTab("审查", diff.component)
                        tabs.addTab("其他", JPanel())
                        dialog.contentPane.add(tabs)
                        dialog.setSize(960, 600)
                        dialog.setLocationRelativeTo(frame)
                        dialog.isVisible = true
                        diff.start {}
                        withTimeout(15000) { while (!diff.ready) delay(50) }
                        delay(300)
                        val editor = diff.editor(true)
                        check(editor.document.text.contains("row600"))
                        check(diff.editors.all { it.isViewer && !it.document.isWritable && it.virtualFile?.isInLocalFileSystem != true })
                        editor.caretModel.moveToOffset(0)
                        editor.scrollingModel.disableAnimation()
                        editor.scrollingModel.scrollVertically(editor.lineHeight * 600 + 3)
                        delay(100)
                        val y = editor.scrollingModel.verticalScrollOffset
                        check(y > 200)
                        repeat(20) {
                            tabs.selectedIndex = 1
                            delay(40)
                            tabs.selectedIndex = 0
                            delay(60)
                            check(y == editor.scrollingModel.verticalScrollOffset)
                            check(editor.caretModel.offset == 0)
                        }
                        log("split=$split, viewport=$y, caret=0, readonly=true, 20 switches")
                    } finally {
                        Disposer.dispose(diff)
                        dialog.dispose()
                    }
                }
            }
            val state = com.intellij.openapi.application.ApplicationManager.getApplication()
                .getService(dev.codediffinbox.ui.ProgressStore::class.java)
            log("sessions=${state.state.sessions.size} changes=${state.stateModificationCount}")
            val xml = XmlSerializer.serialize(state.state)
            check(XmlSerializer.deserialize(xml, Preferences::class.java) == state.state) {
                "进度元数据序列化未保留完整字段"
            }
            if (state.state.flat) {
                // 验证缺失可选字段时，进度仍能恢复。
                val flat = xml.children.single { it.getAttributeValue("name") == "flat" }
                xml.removeContent(flat)
                check(XmlSerializer.deserialize(xml, Preferences::class.java) == state.state.copy(flat = false))
                log("progress without flat option preserved all sessions")
            }
            log("PASS")
            code = 0
        } catch (e: Throwable) {
            log(e.stackTraceToString())
        } finally {
            ApplicationManager.getApplication().invokeLater {
                (ApplicationManager.getApplication() as ApplicationEx)
                    .exit(ApplicationEx.FORCE_EXIT or ApplicationEx.EXIT_CONFIRMED or ApplicationEx.SAVE, code)
            }
        }
    }
}
