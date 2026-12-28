package dev.codediffinbox.probe

import com.intellij.find.EditorSearchSession
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsConfiguration
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vcs.update.UpdateOrStatusOptionsDialog
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SearchTextField
import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.Worktree
import dev.codediffinbox.msg
import dev.codediffinbox.ui.ChangeTree
import dev.codediffinbox.ui.ProgressStore
import dev.codediffinbox.ui.ReviewEditor
import dev.codediffinbox.ui.ReviewFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.Container
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.nio.file.Path
import java.util.Locale
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer

internal fun Component.descendants(): Sequence<Component> = sequence {
    yield(this@descendants)
    if (this@descendants is Container) components.forEach { yieldAll(it.descendants()) }
}

internal class Scenario(
    private val project: Project,
    private val root: Path,
    private val frame: JFrame,
    private val log: (String) -> Unit,
) {
    private val manager = FileEditorManager.getInstance(project)
    private val actions = ActionManager.getInstance()
    private val english = java.lang.Boolean.getBoolean("code.diff.inbox.test.english")
    private val tab get() = manager.selectedEditor as? ReviewEditor

    private suspend fun await(name: String, condition: () -> Boolean) {
        val start = System.nanoTime()
        while (!condition()) {
            if (System.nanoTime() - start > 12_000_000_000L) {
                val ui = tab?.component?.descendants()?.filterIsInstance<JLabel>()?.filter { it.isShowing }?.map { it.text }?.toList()
                error("等待 $name 超时，tab=${manager.selectedEditor} UI=$ui")
            }
            delay(12)
        }
    }

    private fun editors(): List<EditorEx> {
        val component = tab?.component ?: return emptyList()
        return EditorFactory.getInstance().allEditors.filterIsInstance<EditorEx>().filter {
            !it.isDisposed && it.contentComponent.isShowing && SwingUtilities.isDescendingFrom(it.component, component)
        }
    }

    private suspend fun action(id: String) {
        val a = requireNotNull(actions.getAction("dev.codediffinbox.$id"))
        val cb = actions.tryToExecute(a, null, tab?.component ?: frame.rootPane, "CodeDiffInbox.Test", true)
        await("Action $id") { cb.isProcessed }
        check(cb.isDone) { "$id rejected" }
    }

    private suspend fun readable(mode: Mode, marker: String = "row600 = 1\n"): EditorEx {
        await("$mode $marker") {
            tab?.file?.session?.mode == mode && editors().any {
                it.isViewer && !it.document.isWritable &&
                        it.document.charsSequence.contains(marker) && it.scrollingModel.visibleArea.height > 0
            }
        }
        return editors().last { it.document.charsSequence.contains(marker) }
    }

    private fun tree() = requireNotNull(tab).component.descendants().filterIsInstance<JTree>().single()

    private fun trace(editor: EditorEx, file: ReviewFile): String {
        val pos = service<ProgressStore>().history(file.session).recent.firstOrNull()?.position
        return "y=${editor.scrollingModel.verticalScrollOffset} showing=${editor.contentComponent.isShowing} " +
                "line=${pos?.line} px=${pos?.pixel} lineHeight=${editor.lineHeight} " +
                "caret=${editor.caretModel.offset} focused=${frame.isFocused}"
    }

    private fun watch(editor: EditorEx, file: ReviewFile): List<String> {
        val events = ArrayList<String>()
        editor.scrollingModel.addVisibleAreaListener({ e ->
            if (events.size < 36 && e.newRectangle.y != e.oldRectangle?.y) {
                val stack = if (e.newRectangle.y < 500) Thread.currentThread().stackTrace.asSequence()
                    .filter { it.className.contains("scroll", true) || it.className.startsWith("dev.codediffinbox.ui") }
                    .map { it.methodName }.take(12).toList().toString() else ""
                events.add(
                    "${e.oldRectangle?.y}->${e.newRectangle.y},height=${e.newRectangle.height} " +
                            "${trace(editor, file)} $stack"
                )
            }
        }, requireNotNull(tab))
        return events
    }

    private fun toolbar(text: String) = requireNotNull(tab).component.descendants()
        .filterIsInstance<ActionButton>().single { it.action.templatePresentation.text == text }

    private suspend fun mark(count: Int, total: Int) {
        await("mark available") { toolbar(msg("review.mark")).isEnabled }
        toolbar(msg("review.mark")).click()
        await("manual progress $count/$total") {
            val current = requireNotNull(tab).file.session
            service<ProgressStore>().history(current).reviewed.size == count &&
                requireNotNull(tab).component.descendants().filterIsInstance<javax.swing.JButton>()
                    .any { it.text == msg("files.reviewed.count", count, total) }
        }
    }

    private fun progressLink(text: String) = requireNotNull(tab).component.descendants()
        .filterIsInstance<javax.swing.JButton>().single { it.text == text }

    private fun fileSplitter() = (SwingUtilities.getAncestorOfClass(ChangeTree::class.java, tree()) as ChangeTree)
        .parent as OnePixelSplitter

    private suspend fun toggleFiles(show: Boolean) {
        val splitter = fileSplitter()
        val side = requireNotNull(splitter.firstComponent)
        val panel = requireNotNull(splitter.secondComponent)
        val button = toolbar(msg("review.hide"))
        check(side.isVisible != show && button.isShowing && button.isEnabled)
        button.click()
        await("文件列表 show=$show") {
            side.isShowing == show && button.isShowing &&
                    button.presentation.text == (if (show) msg("review.hide") else msg("review.show")) &&
                    (if (show) panel.x > 0 && side.width > 0 else panel.x == 0 && panel.width == splitter.width)
        }
    }

    private suspend fun resizeAndToggle(editor: EditorEx) {
        val splitter = fileSplitter()
        val initial = splitter.proportion
        val model = tree().model
        val y = editor.scrollingModel.verticalScrollOffset
        val caret = editor.caretModel.offset
        val row = tree().leadSelectionRow
        val wraps = editor.settings.isUseSoftWraps
        editor.settings.isUseSoftWraps = false
        editor.scrollingModel.disableAnimation()
        editor.scrollingModel.scrollHorizontally(72)
        delay(200)
        check(editor.scrollingModel.horizontalScrollOffset == 72)
        splitter.proportion = 0.46f
        delay(190)
        val width = requireNotNull(splitter.firstComponent).width
        check(width > splitter.width * 0.4)
        repeat(2) {
            toggleFiles(it == 1)
            delay(180)
            check(!editor.isDisposed && editors().any { it === editor })
            check(editor.scrollingModel.horizontalScrollOffset == 72)
            check(editor.scrollingModel.verticalScrollOffset == y && editor.caretModel.offset == caret)
            check(tree().model === model && tree().leadSelectionRow == row)
        }
        check(requireNotNull(splitter.firstComponent).width == width)
        editor.scrollingModel.scrollHorizontally(0)
        editor.settings.isUseSoftWraps = wraps
        splitter.proportion = initial
        delay(150)
        log("sidebar width=$width restored, same model+editor, editors=${editors().size}, row=$row x=72 y=$y caret=$caret")
    }

    private suspend fun captureView(
        name: String = "review",
        panel: java.awt.Component = requireNotNull(tab).component,
    ) {
        if (!java.lang.Boolean.getBoolean("code.diff.inbox.test.screenshots")) return
        // Render documentation images directly from the real Swing components at HiDPI.
        val scale = if (name == "marked" || name == "worktrees") 2 else 1
        val image = BufferedImage(panel.width * scale, panel.height * scale, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.scale(scale.toDouble(), scale.toDouble())
            panel.printAll(g)
        } finally {
            g.dispose()
        }
        withContext(Dispatchers.IO) { ImageIO.write(image, "png", root.resolve("$name.png").toFile()) }
    }

    private suspend fun clickReady(key: String) {
        val button = toolbar(msg(key))
        await("enabled $key") { button.isShowing && button.isEnabled }
        button.click()
    }

    private suspend fun checkSource(path: String, marker: String, invoke: suspend () -> Unit) {
        val review = requireNotNull(tab)
        val expected = review.file.session.repo.root.resolve(path)
        val original = editors()
        val text = original.map { it.document.text }
        invoke()
        await("source $path") { tab == null && manager.selectedTextEditor != null }
        val source = requireNotNull(manager.selectedTextEditor)
        val file = requireNotNull(FileDocumentManager.getInstance().getFile(source.document))
        check(file.toNioPath() == expected && !source.isViewer)
        val offset = source.document.text.indexOf(marker)
        check(offset >= 0)
        await("source caret $path at $offset") { source.caretModel.offset == offset }
        log("opened source ${expected.fileName} in ${review.file.session.repo.root.fileName}, ${source.caretModel.logicalPosition}")
        manager.openFile(review.file, FileEditorOpenRequest.withFocus(true))
        await("back to snapshot") { tab === review && original.all { it.component.isShowing } }
        check(original.map { it.document.text } == text)
        if (!FileDocumentManager.getInstance().isDocumentUnsaved(source.document)) manager.closeFile(file)
    }

    private suspend fun Component.editSourceKey() {
        focusForKeys()
        pressKey(KeyEvent.VK_F4)
    }

    private suspend fun navigation() {
        val field = requireNotNull(tab).component.descendants().filterIsInstance<SearchTextField>().first().textEditor
        verifyInput("file filter", field, log)
        await("filter cleared") { tree().rowCount == 40 }
        val first = editors().single()
        first.caretModel.moveToOffset(first.document.text.indexOf("row12 = 1"))
        checkSource("File01.kt", "row12 = 1") { first.contentComponent.editSourceKey() }
        checkSource("File01.kt", "row12 = 1") { tree().editSourceKey() }
        if (com.intellij.openapi.util.SystemInfo.isMac) {
            checkSource("File01.kt", "row12 = 1") {
                first.contentComponent.focusForKeys()
                first.contentComponent.pressKey(KeyEvent.VK_DOWN, InputEvent.META_DOWN_MASK)
            }
        }
        checkSource("File01.kt", "row12 = 1") {
            val list = tree()
            val bounds = list.getRowBounds(0)
            for (click in 1..2) {
                for (type in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)) {
                    val mask = if (type == MouseEvent.MOUSE_PRESSED) InputEvent.BUTTON1_DOWN_MASK else 0
                    list.dispatchEvent(MouseEvent(list, type, System.currentTimeMillis(), mask,
                        bounds.x + 8, bounds.y + bounds.height / 2, click, false, MouseEvent.BUTTON1))
                }
            }
        }
        log("Edit Source from editor and tree, double-click and platform keymap passed")
        toolbar(msg("review.next.file")).click()
        readable(Mode.COMMITTED, "row600 = 2\n")
        toolbar(msg("review.previous.file")).click()
        readable(Mode.COMMITTED)
        log("next/previous file passed")
        clickReady("review.next.diff")
        // A second command before the target arrives must never hop over it.
        toolbar(msg("review.next.diff")).click()
        val editor = readable(Mode.COMMITTED, "row600 = 2\n")
        editor.contentComponent.focusForKeys()
        editor.contentComponent.pressKey(KeyEvent.VK_F, Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)
        await("find UI") { EditorSearchSession.get(editor) != null }
        val search = requireNotNull(EditorSearchSession.get(editor))
        verifyInput("diff find", search.component.searchTextComponent, log)
        search.component.searchTextComponent.text = "row341"
        await("find matches") { search.hasMatches() }
        search.component.searchTextComponent.pressKey(KeyEvent.VK_ESCAPE)
        await("escape closes find") { EditorSearchSession.get(editor) == null }
        log("native find matched, top=${editor.scrollingModel.verticalScrollOffset}")
        clickReady("review.split")
        await("split search") { editors().size == 2 }
        val right = readable(Mode.COMMITTED, "row600 = 2\n")
        clickReady("review.find")
        await("split find UI") { EditorSearchSession.get(right) != null }
        val splitSearch = requireNotNull(EditorSearchSession.get(right))
        verifyInput("split diff find", splitSearch.component.searchTextComponent, log)
        captureView("find")
        splitSearch.close()
        clickReady("review.split")
        await("unified after search") { editors().size == 1 }
        readable(Mode.COMMITTED, "row600 = 2\n")
        clickReady("review.previous.diff")
        readable(Mode.COMMITTED)
        log("file navigation, double-click difference guard and native search passed")
    }

    private fun hasLabel(fragment: String) = requireNotNull(tab).component.descendants()
        .filterIsInstance<JLabel>().any { it.isShowing && it.text?.contains(fragment) == true }

    private suspend fun rapidSwitching() {
        val t = tree()
        repeat(45) { t.setSelectionRow((it * 7) % 40) }
        t.setSelectionRow(28)
        val last = readable(Mode.COMMITTED, "row600 = 29\n")
        delay(350)
        check(editors().single() === last)
        check(hasLabel("File29.kt") && t.leadSelectionRow == 28)
        t.setSelectionRow(16)
        val original = readable(Mode.COMMITTED, "row600 = 17\n")
        delay(400)
        check(original.scrollingModel.verticalScrollOffset == 680 * original.lineHeight + 3)
        log("46 rapid selections, latest wins, File17 restored")
    }

    private fun worktreeList(): JList<*>? = Window.getWindows().asSequence().filter { it.isShowing }
        .flatMap { it.descendants() }.filterIsInstance<JList<*>>().firstOrNull {
            it.isShowing && it.model.size > 0 && it.model.getElementAt(0) is Worktree
        }

    private suspend fun otherTree(mode: Mode): ReviewFile {
        val modules = ModuleManager.getInstance(project).modules.toList()
        val roots = ProjectLevelVcsManager.getInstance(project).getAllVcsRoots().map { it.path.path }
        val start = System.nanoTime()
        action("Worktrees")
        await("Worktree popup") { worktreeList() != null }
        val list = requireNotNull(worktreeList())
        log("W -> $mode popup ${(System.nanoTime() - start) / 1_000_000} ms ${list.model.size} entries")
        check(list.model.size == if (mode == Mode.COMMITTED) 2 else 3)
        val field = SwingUtilities.getWindowAncestor(list).descendants().filterIsInstance<SearchTextField>()
            .first { it.isShowing && it.textEditor.emptyText.text.contains(msg("trees.filter")) }.textEditor
        val target = if (mode == Mode.COMMITTED) {
            delay(120)
            captureView("worktrees", SwingUtilities.getWindowAncestor(list))
            verifyInput("worktree filter", field, log)
            field.text = "feature/review"
            check(list.model.size == 1)
            field
        } else {
            check((list.selectedValue as Worktree).branch == "feature/review")
            list.dispatchEvent(
                KeyEvent(
                    list, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0,
                    KeyEvent.VK_UP, KeyEvent.CHAR_UNDEFINED
                )
            )
            check((list.selectedValue as Worktree).branch == "feature/layers")
            list.dispatchEvent(
                KeyEvent(
                    list, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0,
                    KeyEvent.VK_DOWN, KeyEvent.CHAR_UNDEFINED
                )
            )
            list
        }
        val selected = list.selectedValue as Worktree
        check(selected.branch == "feature/review" && selected.locked)
        val mask = if (mode == Mode.DISK) InputEvent.SHIFT_DOWN_MASK else 0
        target.requestFocusInWindow()
        delay(120)
        val key = KeyEvent(target, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), mask, KeyEvent.VK_ENTER, '\n')
        target.dispatchEvent(key)
        await("W $mode") {
            tab?.file?.session?.repo?.root?.fileName.toString() == "审查 分支" &&
                    tab?.file?.session?.mode == mode
        }
        readable(mode)
        check(ProjectManager.getInstance().openProjects.size == 1)
        check(modules == ModuleManager.getInstance(project).modules.toList())
        check(roots == ProjectLevelVcsManager.getInstance(project).getAllVcsRoots().map { it.path.path })
        check(tab?.file?.session?.repo?.root == root.resolve("审查 分支"))
        return requireNotNull(tab).file
    }

    suspend fun benchmark() {
        val measurements = linkedMapOf<String, MutableList<Long>>()
        val retired = ArrayList<WeakReference<EditorEx>>()
        fun measure(name: String, value: Long, warm: Boolean) {
            if (warm) measurements.getOrPut(name) { mutableListOf() }.add(value)
            else log("initial $name ${value / 1e6} ms")
        }

        suspend fun one(id: String, warm: Boolean) {
            val start = System.nanoTime()
            action(id)
            if (id == "Worktrees") {
                await("worktrees") { worktreeList() != null }
                measure("W", System.nanoTime() - start, warm)
                val list = requireNotNull(worktreeList())
                check(list.model.size == 9)
                list.dispatchEvent(
                    KeyEvent(
                        list, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0,
                        KeyEvent.VK_ESCAPE, KeyEvent.CHAR_UNDEFINED
                    )
                )
                await("dismiss chooser") { worktreeList() == null }
            } else {
                val mode = if (id == "Disk") Mode.DISK else Mode.COMMITTED
                val editor = readable(mode)
                retired.add(WeakReference(editor))
                measure(if (id == "Disk") "S" else "D", System.nanoTime() - start, warm)
                check(tree().rowCount == 40)
                delay(120)
                manager.closeFile(requireNotNull(tab).file)
                await("release") { editor.isDisposed && ByteBudget.global.used == 0 }
            }
            delay(60)
        }

        val ids = listOf("Committed", "Disk", "Worktrees")
        ids.forEach { one(it, false) }
        while (DumbService.getInstance(project).isDumb) delay(100)
        delay(1400)
        val bean = ManagementFactory.getMemoryMXBean()
        fun cpu() = ProcessHandle.current().info().totalCpuDuration().orElseThrow().toMillis()
        val cpuStart = cpu()
        val start = System.nanoTime()
        var previous = start
        var peak = 0L
        val heartbeat = Timer(16) {
            val now = System.nanoTime()
            measure("EDT interval", now - previous, true)
            previous = now
            peak = maxOf(peak, bean.heapMemoryUsage.used)
        }
        heartbeat.start()
        try {
            repeat(21) { i -> repeat(3) { n -> one(ids[(i + n) % 3], true) } }
        } finally {
            heartbeat.stop()
        }
        log("IDE wall=${(System.nanoTime() - start) / 1e6} ms, processCpu=${cpu() - cpuStart} ms, peak heap=$peak")
        fun format(value: Long) = String.format(Locale.ROOT, "%.1f", value / 1e6)
        measurements.forEach { (label, samples) ->
            val values = samples.sorted()
            val p95 = values[kotlin.math.ceil(values.size * 0.95).toInt() - 1]
            log(
                "$label n=${values.size} median=${format(values[values.size / 2])} p95=${format(p95)} " +
                        "max=${format(values.last())} ms"
            )
        }
        check(manager.openFiles.none { it is ReviewFile })
        delay(500)
        withContext(Dispatchers.Default) { System.gc() }
        delay(600)
        log("closed=${retired.size} collected=${retired.count { it.get() == null }} remaining bytes=${ByteBudget.global.used}")
        val threads = ManagementFactory.getThreadMXBean()
        val store = service<ProgressStore>()
        var opened = false
        // ABBA 后反向 BAAB。排除打开文件、关闭标签和前 4 秒的异步收尾。
        for (reviewing in listOf(false, true, true, false, true, false, false, true)) {
            if (reviewing != opened) {
                if (reviewing) {
                    action("Committed")
                    readable(Mode.COMMITTED)
                } else {
                    manager.closeFile(requireNotNull(tab).file)
                }
                opened = reviewing
                delay(4000)
            }
            val startNs = System.nanoTime()
            val before = cpu()
            val edt = threads.currentThreadCpuTime
            val changes = store.stateModificationCount
            delay(4000)
            val used = cpu() - before
            val ui = (threads.currentThreadCpuTime - edt) / 1_000_000
            log(
                "idle review=$opened wall=${(System.nanoTime() - startNs) / 1_000_000} cpu=$used " +
                        "EDT=$ui changes=${store.stateModificationCount - changes}"
            )
        }
        if (opened) manager.closeFile(requireNotNull(tab).file)
        largeExternal()
    }

    private suspend fun largeExternal() {
        action("Worktrees")
        await("large W") { worktreeList() != null }
        val list = requireNotNull(worktreeList())
        list.selectedIndex = (0 until list.model.size).single {
            (list.model.getElementAt(it) as Worktree).branch == "feature/review"
        }
        list.requestFocusInWindow()
        delay(100)
        val start = System.nanoTime()
        list.dispatchEvent(
            KeyEvent(
                list, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), InputEvent.SHIFT_DOWN_MASK,
                KeyEvent.VK_ENTER, '\n'
            )
        )
        val first = readable(Mode.DISK)
        val ms = (System.nanoTime() - start) / 1_000_000
        check(hasLabel("1 / 1000") && ByteBudget.global.used > 0)
        val tree = tree()
        tree.setSelectionRow(tree.rowCount - 1)
        val last = readable(Mode.DISK, "modified 959")
        check(first.isDisposed && hasLabel("1000 / 1000"))
        log("1000 external changes first=$ms ms last=${(System.nanoTime() - start) / 1_000_000} ms")
        val compactRows = tree.rowCount
        check(compactRows > 1000)
        val flatTimes = ArrayList<Long>()
        val treeTimes = ArrayList<Long>()
        repeat(22) { i ->
            val flat = i % 2 == 0
            val button = toolbar(msg("files.flat"))
            val begin = System.nanoTime()
            button.click()
            await("large file list") { tree.rowCount == if (flat) 1000 else compactRows }
            val elapsed = (System.nanoTime() - begin) / 1_000_000
            (if (flat) flatTimes else treeTimes).add(elapsed)
            delay(60)
            check(editors().single() === last && tree.leadSelectionRow == tree.rowCount - 1)
            check(tree.visibleRect.intersects(tree.getRowBounds(tree.leadSelectionRow)))
        }
        log("1000 files flat ms=$flatTimes tree ms=$treeTimes")
        val model = tree.model
        val before = ByteBudget.global.used
        val clicks = ArrayList<Long>()
        repeat(20) { i ->
            val button = toolbar(msg("review.hide"))
            val begin = System.nanoTime()
            button.click()
            clicks.add((System.nanoTime() - begin) / 1000)
            await("sidebar $i") { tree.isShowing == (i % 2 == 1) }
            delay(40)
            check(tree.model === model && editors().single() === last && ByteBudget.global.used == before)
        }
        check(tree.leadSelectionRow == tree.rowCount - 1 && tree.visibleRect.intersects(tree.getRowBounds(tree.leadSelectionRow)))
        log("1000 files sidebar EDT click us=$clicks unchanged bytes=$before")
        manager.closeFile(requireNotNull(tab).file)
        await("release large W") { last.isDisposed && ByteBudget.global.used == 0 }
        log("large W released, remaining bytes=${ByteBudget.global.used}")
    }

    suspend fun restore() {
        val saved = service<ProgressStore>().state
        check(saved.sessions.any { it.reviewed.size == 1 })
        log("restored sessions=${saved.sessions.size}, trees=${saved.trees.size}")
        check(saved.sessions.size >= 5 && saved.trees.isNotEmpty() && saved.flat)
        check(listOf("val row", "// new ", "final disk text").none { it in saved.toString() })
        for ((mode, row) in listOf(Mode.COMMITTED to 680, Mode.DISK to 450)) {
            action(if (mode == Mode.COMMITTED) "Committed" else "Disk")
            val editor = readable(mode, "// new 80")
            delay(400)
            val pos = editor.xyToLogicalPosition(java.awt.Point(0, editor.scrollingModel.verticalScrollOffset))
            check(pos.line == row) { "IDE restart $mode expected=$row got=${pos.line}" }
            log("fresh IDE process $mode File17 line=${pos.line}")
            manager.closeFile(requireNotNull(tab).file)
        }
        val settings = dev.codediffinbox.ui.ReviewSettings()
        try {
            val panel = requireNotNull(settings.createComponent())
            settings.reset()
            check(!settings.isModified)
            val clear = panel.descendants().filterIsInstance<javax.swing.JCheckBox>().single {
                it.text == msg("settings.clear")
            }
            clear.doClick(0)
            check(settings.isModified && service<ProgressStore>().state.sessions.isNotEmpty())
            settings.reset()
            check(!clear.isSelected && service<ProgressStore>().state.sessions.isNotEmpty())
            clear.doClick(0)
            settings.apply()
            val cleaned = service<ProgressStore>().state
            check(cleaned.sessions.isEmpty() && cleaned.trees.isEmpty() && cleaned.flat == saved.flat)
            log("settings cleared review history and preserved list preference")
        } finally {
            settings.disposeUIResources()
        }
    }

    private suspend fun differenceKeys(editor: EditorEx) {
        val split = editors().size == 2
        fun EditorEx.at(fragment: String): Boolean {
            val line = caretModel.logicalPosition.line
            return document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line))
                .contains(fragment)
        }

        editor.contentComponent.focusForKeys()
        editor.caretModel.moveToOffset(0)
        editor.contentComponent.pressKey(KeyEvent.VK_F7)
        await("F7 first visible change") { editor.at("MAX_LAYERS = 16") }
        editor.contentComponent.pressKey(KeyEvent.VK_F7)
        await("F7 second visible change") { editor.at("return count") }
        editor.contentComponent.pressKey(KeyEvent.VK_F7)
        readable(Mode.COMMITTED, "package org.example.canvas.format;")
        await("F7 landed at the first change in the next file") { editors().any { it.at("MAX_LAYERS =") } }
        val next = editors().first { it.at("MAX_LAYERS =") }
        next.contentComponent.focusForKeys()
        next.contentComponent.pressKey(KeyEvent.VK_F7, InputEvent.SHIFT_DOWN_MASK)
        readable(Mode.COMMITTED, "remainingLayers")
        await("Shift+F7 landed at the last change in the previous file") { editors().any { it.at("return count") } }
        val back = editors().first { it.at("return count") }
        back.contentComponent.focusForKeys()
        back.contentComponent.pressKey(KeyEvent.VK_F7, InputEvent.SHIFT_DOWN_MASK)
        await("Shift+F7 first change") { back.at("MAX_LAYERS =") }
        log("F7/Shift+F7 moved the caret within a short diff and crossed file boundaries, split=$split")
    }

    private suspend fun javaTree() {
        action("Worktrees")
        await("Java worktree") { worktreeList() != null }
        val list = requireNotNull(worktreeList())
        list.selectedIndex = (0 until list.model.size).single {
            (list.model.getElementAt(it) as Worktree).branch == "feature/layers"
        }
        list.requestFocusInWindow()
        delay(100)
        list.dispatchEvent(KeyEvent(list, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n'))
        val editor = readable(Mode.COMMITTED, "MAX_LAYERS = 64")
        val t = tree()
        delay(300)
        fun row(i: Int) = t.getPathForRow(i).lastPathComponent.toString()
        fun rows() = (0 until t.rowCount).map(::row)
        fun tooltip(i: Int): String {
            val b = t.getRowBounds(i)
            val event = MouseEvent(t, MouseEvent.MOUSE_MOVED, 0L, 0, b.x + 6, b.y + b.height / 2, 0, false)
            return requireNotNull(t.getToolTipText(event))
        }

        val initial = rows()
        log("compact ${initial.size} rows, first=${initial.take(7)}")
        check(initial.indexOf("CanvasOptions.java") == 3)
        check(initial.count { it == "CanvasOptions.java" } == 2)
        check(initial.contains("graphics/renderers") && initial.contains("text/layout"))
        check(t.getPathForRow(initial.indexOf("BaselineGrid.java")).pathCount <= 6)
        check(initial.none { it == "src" || it == "java" || it == "org" })
        check(tooltip(1).endsWith("sketchpad/src/main/java/org/example/canvas"))
        val longest = "ParagraphDirectionAndAlignmentResolver.java"
        check(tooltip(initial.indexOf(longest)).endsWith("graphics/renderers/text/layout/$longest"))
        val size = frame.size
        try {
            val filePath = "sketchpad/src/main/java/org/example/canvas/config/CanvasOptions.java"
            editor.caretModel.moveToOffset(editor.document.text.indexOf("remainingLayers"))
            checkSource(filePath, "remainingLayers") { clickReady("review.open.source") }
            editor.caretModel.moveToOffset(0)
            captureView("narrow")
            frame.setSize(1530, 960)
            delay(450)
            captureView("compact")
            mark(1, 18)
            delay(180)
            captureView("marked")
            check(!editor.isDisposed)
            mark(0, 18)
            t.collapseRow(initial.indexOf("text/layout"))
            check(!rows().contains("BaselineGrid.java"))
            toggleFiles(false)
            delay(250)
            captureView("collapsed")
            toolbar(msg("review.next.file")).click()
            await("hidden file navigation") { hasLabel("2 / 18") && hasLabel("DocumentFormat.java") }
            check(!t.isShowing)
            toolbar(msg("review.previous.file")).click()
            await("hidden file return") { hasLabel("1 / 18") && hasLabel("CanvasOptions.java") }
            val returned = readable(Mode.COMMITTED, "MAX_LAYERS = 64")
            check(editor.isDisposed)
            toggleFiles(true)
            check(t.leadSelectionRow == 3 && editors().single() === returned)
            check(!rows().contains("BaselineGrid.java"))
            toolbar(msg("files.flat")).click()
            await("flat") { t.rowCount == 18 }
            check(t.selectionRows?.single() == 0 && (0 until t.rowCount).all { t.getPathForRow(it).pathCount == 2 })
            check(!returned.isDisposed && editors().single() === returned)
            delay(220)
            check(tooltip(0).contains("/src/main/") && tooltip(16).contains("/src/test/"))
            captureView("flat")
            toolbar(msg("files.flat")).click()
            await("compact") { t.rowCount != 18 }
            check(!rows().contains("BaselineGrid.java"))
            t.expandRow(rows().indexOf("text/layout"))
            val field =
                requireNotNull(tab).component.descendants().filterIsInstance<SearchTextField>().first().textEditor
            field.text = "canvas.graphics.renderers.text.layout"
            await("dotted package") { t.rowCount == 10 }
            check(rows().contains("BaselineGrid.java"))
            toolbar(msg("files.flat")).click()
            await("filtered flat") { t.rowCount == 9 }
            val filtered = t.model
            field.requestFocusInWindow()
            delay(90)
            toggleFiles(false)
            toggleFiles(true)
            check(t.model === filtered && t.rowCount == 9)
            check(field.text.isNotEmpty() && editors().single() === returned)
            field.text = "CanvasOptions"
            await("filtered pair") { t.rowCount == 2 && hasLabel("1 / 2") }
            toolbar(msg("review.next.file")).click()
            await("filtered next") { hasLabel("2 / 2") && hasLabel("test") && returned.isDisposed }
            delay(200)
            check(field.text == "CanvasOptions")
            captureView("filtered")
            toggleFiles(false)
            toolbar(msg("review.previous.file")).click()
            await("filtered previous") { hasLabel("1 / 2") && hasLabel("main") }
            check(field.text == "CanvasOptions")
            toggleFiles(true)
            val clear = requireNotNull(tab).component.descendants().filterIsInstance<javax.swing.JButton>()
                .single { it.text == msg("files.clear") }
            clear.doClick(0)
            await("all files") { t.rowCount == 18 && field.text.isEmpty() && hasLabel("1 / 18") }
            t.setSelectionRow(16)
            await("duplicate in test") { hasLabel("17 / 18") && hasLabel("test") }
            check(hasLabel("CanvasOptions.java"))
            val current = readable(Mode.COMMITTED, "MAX_LAYERS = 64")
            field.text = "CanvasOptions"
            await("two matches") { hasLabel("2 / 2") && t.rowCount == 2 }
            field.postActionEvent()
            delay(220)
            check(!current.isDisposed && hasLabel("2 / 2"))
            captureView("pair")
            // Arrow followed by Enter in a single UI turn must use the intended match.
            field.requestFocusInWindow()
            delay(100)
            field.dispatchEvent(KeyEvent(field, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0,
                KeyEvent.VK_UP, KeyEvent.CHAR_UNDEFINED))
            field.postActionEvent()
            val first = readable(Mode.COMMITTED, "remainingLayers")
            check(hasLabel("1 / 2"))
            field.requestFocusInWindow()
            delay(100)
            field.dispatchEvent(KeyEvent(field, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0,
                KeyEvent.VK_DOWN, KeyEvent.CHAR_UNDEFINED))
            field.postActionEvent()
            await("down enter on duplicate") { first.isDisposed && hasLabel("2 / 2") }
            val last = readable(Mode.COMMITTED, "MAX_LAYERS = 64")
            check(!last.document.text.contains("remainingLayers"))
            val full = frame.size
            frame.setSize(frame.width - requireNotNull(tab).component.width + 520, frame.height)
            delay(450)
            val fileTitle = requireNotNull(tab).component.descendants().filterIsInstance<JLabel>()
                .first { it.text?.contains("CanvasOptions.java") == true }
            val markButton = toolbar(msg("review.mark"))
            check(fileTitle.isShowing && fileTitle.width > 110) { "small title width=${fileTitle.width}" }
            check(markButton.isShowing && markButton.visibleRect.width >= markButton.width - 2)
            check(editors().single() === last)
            log("narrow editor width=${requireNotNull(tab).component.width} title=${fileTitle.width} mark=${markButton.width}")
            captureView("small")
            val wraps = last.settings.isUseSoftWraps
            await("wrap available") { toolbar(msg("review.wrap")).isEnabled }
            clickReady("review.wrap")
            await("soft wrapping") { last.settings.isUseSoftWraps != wraps }
            delay(200)
            if (!wraps) captureView("wrap")
            toolbar(msg("review.wrap")).click()
            await("restore wrapping") { last.settings.isUseSoftWraps == wraps }
            check(!last.isDisposed && editors().single() === last)
            frame.size = full
            delay(320)
            field.text = ""
            await("clear pair") { hasLabel("17 / 18") }
            mark(1, 18)
            progressLink(msg("files.reviewed.count", 1, 18)).doClick(0)
            await("unreviewed files") { t.rowCount == 17 && hasLabel("17 / 17") && hasLabel("ZoomTest.java") && progressLink(msg("files.pending.count", 17)).isVisible }
            delay(150)
            captureView("unreviewed")
            val active = requireNotNull(tab).file.session
            await("mark command available") { toolbar(msg("review.mark")).isEnabled }
            action("ToggleReviewed")
            await("mark and move through pending results") { t.rowCount == 16 && hasLabel("1 / 16") }
            val remaining = service<ProgressStore>().history(active).reviewed
            check(remaining.size == 2)
            progressLink(msg("files.pending.count", 16)).doClick(0)
            await("restore all files") { t.rowCount == 18 }
            log("compact/flat, collapsed directories, filter navigation, keyboard and manual review passed")
            t.setSelectionRow(0)
            differenceKeys(readable(Mode.COMMITTED, "remainingLayers"))
            clickReady("review.split")
            await("split source") { editors().size == 2 }
            val left = readable(Mode.COMMITTED, "MAX_LAYERS = 16")
            left.caretModel.moveToOffset(left.document.text.indexOf("pixelCount"))
            checkSource(filePath, "pixelCount") { left.contentComponent.editSourceKey() }
            differenceKeys(left)
        } finally {
            manager.closeFile(requireNotNull(tab).file)
            frame.size = size
        }
    }

    private suspend fun emptyReview() {
        val store = service<ProgressStore>()
        val saved = store.state.base
        try {
            store.setBase("feature/current")
            action("Committed")
            await("empty review") { tab != null && hasLabel(msg("selection.empty")) }
            delay(160)
            check(!tree().isShowing)
            captureView("empty")
            manager.closeFile(requireNotNull(tab).file)
            store.setBase("missing-base")
            action("Committed")
            await("missing base") {
                tab != null && hasLabel(msg("base.missing", "refs/heads/missing-base"))
            }
            delay(160)
            check(!tree().isShowing)
            captureView("no-base")
            store.setBase(saved)
            toolbar(msg("review.refresh")).click()
            await("retry changed base") { tab?.file?.session?.base == saved }
            readable(Mode.COMMITTED, "// new 80")
            check(manager.openFiles.filterIsInstance<ReviewFile>().size == 1)
            manager.closeFile(requireNotNull(tab).file)
            log("empty state, missing base and retry with corrected setting passed")
        } finally {
            store.setBase(saved)
        }
    }

    private suspend fun remoteReview() {
        val store = service<ProgressStore>()
        val saved = store.state
        val vcs = ProjectLevelVcsManager.getInstance(project)
        await("Git mapping") { vcs.getAllVcsRoots().any { it.vcs?.name == "Git" } }
        val git = checkNotNull(vcs.getAllVcsRoots().first { it.vcs?.name == "Git" }.vcs)
        val options = vcs.getStandardOption(VcsConfiguration.StandardOption.UPDATE, git)
        val showDialog = options.value
        fun button(key: String) = tab?.component?.descendants()?.filterIsInstance<JButton>()
            ?.firstOrNull { it.isShowing && it.text == msg(key) }
        suspend fun prompt(mode: String) {
            action(mode)
            await("remote base choice") { button("base.sync") != null }
            check(editors().isEmpty() && button("base.local") != null)
        }
        suspend fun respond(confirm: Boolean) {
            var answered = false
            var ticks = 0
            val timer = Timer(100) {
                val dialog = Window.getWindows().filterIsInstance<JDialog>().filter { it.isShowing }
                    .mapNotNull { DialogWrapper.findInstance(it.rootPane) }
                    .filterIsInstance<UpdateOrStatusOptionsDialog>().firstOrNull()
                if (dialog != null && !answered && (!confirm || ++ticks >= 40)) {
                    answered = true
                    if (confirm) dialog.performOKAction() else dialog.doCancelAction()
                }
            }
            try {
                timer.start()
                button("base.sync")!!.doClick(0)
                await("native Update Project confirmation") { answered }
            } finally {
                timer.stop()
            }
        }
        try {
            store.setBase("origin/missing-upstream")
            action("Committed")
            readable(Mode.COMMITTED)
            check(hasLabel(msg("base.offline")))
            manager.closeFile(requireNotNull(tab).file)
            val base = "origin/check-base"
            store.setBase(base)
            prompt("Committed")
            delay(150)
            captureView("remote")
            val file = requireNotNull(tab).file
            val repo = file.session.repo
            val before = withContext(Dispatchers.IO) { repo.revision(base) }
            check(before.base != before.head)
            button("base.local")!!.doClick(0)
            readable(Mode.COMMITTED)
            check(withContext(Dispatchers.IO) { repo.revision(base) } == before)
            manager.closeFile(file)
            prompt("Disk")
            button("base.local")!!.doClick(0)
            val disk = readable(Mode.DISK)
            toolbar(msg("review.refresh")).click()
            await("refresh prompt") { button("base.sync") != null }
            check(disk.contentComponent.isShowing)
            button("base.local")!!.doClick(0)
            await("refreshed disk diff") { disk.isDisposed }
            manager.closeFile(requireNotNull(tab).file)
            log("unavailable remote, open and refresh prompts, local diff kept the stale tracking ref")
            store.setBase(base, checkRemote = false)
            action("Committed")
            readable(Mode.COMMITTED)
            check(button("base.sync") == null)
            manager.closeFile(requireNotNull(tab).file)
            store.setBase(base, checkRemote = true)
            options.value = true
            prompt("Committed")
            respond(confirm = false)
            readable(Mode.COMMITTED)
            check(hasLabel(msg("base.not.updated")))
            check(withContext(Dispatchers.IO) { repo.revision(base) } == before)
            log("cancelled IDEA Update Project, verified notice and local comparison")
            manager.closeFile(requireNotNull(tab).file)
            options.value = english
            prompt("Committed")
            if (english) respond(confirm = true) else button("base.sync")!!.doClick(0)
            await("Update Project and fresh diff") { tab != null && hasLabel(msg("selection.empty")) }
            val after = withContext(Dispatchers.IO) { repo.revision(base) }
            check(after.base == before.head && after.head == before.head)
            check(!hasLabel(msg("base.not.updated")))
            log("native Update Project fetched the new base, bypassed saved revisions, and produced an empty diff")
        } finally {
            options.value = showDialog
            tab?.let { manager.closeFile(it.file) }
            store.setBase(saved.base, saved.checkRemote)
        }
    }

    suspend fun run() {
        remoteReview()
        val keys = KeymapManager.getInstance().activeKeymap
        for ((id, key) in listOf("Committed" to "D", "Disk" to "S", "Worktrees" to "W")) {
            val ids = if (com.intellij.openapi.util.SystemInfo.isMac) {
                keys.getActionIds(KeyStroke.getKeyStroke("control alt meta $key"))
            } else {
                keys.getActionIds(KeyStroke.getKeyStroke("control alt shift R"), KeyStroke.getKeyStroke(key))
            }
            log("key $key = ${ids.toList()}")
            check("dev.codediffinbox.$id" in ids)
            val standard = requireNotNull(KeymapManager.getInstance().getKeymap("\$default"))
            val desktop = standard.getActionIds(KeyStroke.getKeyStroke("control alt shift R"), KeyStroke.getKeyStroke(key))
            check("dev.codediffinbox.$id" in desktop) { desktop.toList() }
            val apple = requireNotNull(KeymapManager.getInstance().getKeymap("Mac OS X 10.5+"))
            check("dev.codediffinbox.$id" in apple.getActionIds(KeyStroke.getKeyStroke("control alt meta $key")))
        }
        val start = System.nanoTime()
        action("Committed")
        readable(Mode.COMMITTED)
        check(Mode.COMMITTED.title == if (english) "Committed" else "已提交") { Mode.COMMITTED.title }
        val command = requireNotNull(actions.getAction("dev.codediffinbox.Committed")).templatePresentation.text
        check(command.contains(if (english) "Committed" else "已提交")) { command }
        log("locale: $command, default and macOS keymaps verified")
        log("D cold ${(System.nanoTime() - start) / 1_000_000} ms")
        val d = requireNotNull(tab).file
        check(!d.isWritable && tree().rowCount == 40)
        verifySharedProgress(d.session, log)
        verifyIcons(d, root, log)
        delay(200)
        captureView()
        navigation()
        mark(1, 40)
        tree().setSelectionRow(16)
        var editor = readable(Mode.COMMITTED, "row600 = 17")
        delay(300)
        verifyReadOnly(root, editors(), log)
        editor.caretModel.moveToOffset(0)
        editor.scrollingModel.disableAnimation()
        editor.scrollingModel.scrollVertically(600 * editor.lineHeight + 3)
        delay(270)
        val y = editor.scrollingModel.verticalScrollOffset
        check(y > 0 && editor.caretModel.offset == 0)
        repeat(2) {
            toolbar(msg("files.flat")).click()
            await("list state") { service<ProgressStore>().state.flat == (it == 0) }
            delay(160)
            check(tree().leadSelectionRow == 16 && editors().single() === editor)
            check(editor.scrollingModel.verticalScrollOffset == y && editor.caretModel.offset == 0)
        }
        mark(2, 40)
        check(editor.scrollingModel.verticalScrollOffset == y && editor.caretModel.offset == 0)
        val hadWraps = editor.settings.isUseSoftWraps
        repeat(2) { n ->
            toolbar(msg("review.wrap")).click()
            delay(310)
            check(editor.settings.isUseSoftWraps == if (n == 0) !hadWraps else hadWraps)
            check(editor.scrollingModel.verticalScrollOffset == y && editor.caretModel.offset == 0)
        }
        log("tree, flat list, review mark and soft wraps retained editor at y=$y, caret=0")
        resizeAndToggle(editor)
        if (!java.lang.Boolean.getBoolean("code.diff.inbox.test.english")) {
            val list = tree()
            repeat(28) { i ->
                val row = if (i < 16) i else i + 1
                list.setSelectionRow(row)
                readable(Mode.COMMITTED, "row600 = ${row + 1}\n")
            }
            list.setSelectionRow(16)
            val again = readable(Mode.COMMITTED, "row600 = 17\n")
            await("bookmark after 28 other files") { again.scrollingModel.verticalScrollOffset == y }
            editor = again
            log("File17 preserved after reading 28 other files")
        }
        toggleFiles(false)
        val dEvents = watch(editor, d)
        log("D before S ${trace(editor, d)}")
        action("Committed")
        delay(240)
        check(tab?.file === d && editors().single() === editor && editor.scrollingModel.verticalScrollOffset == y)
        val files = FileDocumentManager.getInstance()
        val pending =
            requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(root.resolve("project/pending.txt")))
        val unsaved = requireNotNull(files.getDocument(pending))
        WriteCommandAction.runWriteCommandAction(project) { unsaved.setText("editor only, never saved by review") }
        check(files.isDocumentUnsaved(unsaved))
        val diskStart = System.nanoTime()
        action("Disk")
        readable(Mode.DISK)
        val s = requireNotNull(tab).file
        check(service<ProgressStore>().history(s.session).reviewed.isEmpty())
        log("S cold ${(System.nanoTime() - diskStart) / 1_000_000} ms")
        check(tree().isShowing && tree().rowCount == 42)
        tree().setSelectionRow(40)
        readable(Mode.DISK, "final disk text")
        check(files.isDocumentUnsaved(unsaved) && unsaved.text == "editor only, never saved by review")
        verifyReadOnly(root, editors(), log)
        check(unsaved.text == "editor only, never saved by review")
        log("S read disk, preserved unsaved document and did not undo unrelated edit")
        captureView("disk")
        checkSource("pending.txt", "editor only") { clickReady("review.open.source") }
        check(files.isDocumentUnsaved(unsaved) && unsaved.text == "editor only, never saved by review")
        // 只丢弃本次夹具中的故意未保存内容。
        com.intellij.openapi.application.ApplicationManager.getApplication().runWriteAction {
            files.reloadFromDisk(unsaved)
        }
        manager.closeFile(pending)
        tree().setSelectionRow(16)
        val diskEditor = readable(Mode.DISK, "row600 = 17")
        delay(200)
        diskEditor.scrollingModel.disableAnimation()
        diskEditor.scrollingModel.scrollVertically(280 * diskEditor.lineHeight + 5)
        delay(300)
        val diskY = diskEditor.scrollingModel.verticalScrollOffset
        check(diskY > 0 && diskY != y)
        log("S before W ${trace(diskEditor, s)}")
        val events = watch(diskEditor, s)
        val external = otherTree(Mode.COMMITTED)
        val externalDisk = otherTree(Mode.DISK)
        check(external !== externalDisk)
        action("Committed")
        await("same worktree committed") { tab?.file === external }
        action("Disk")
        await("same worktree disk") { tab?.file === externalDisk }
        check(external.session.repo.root == externalDisk.session.repo.root && external.session.repo.root != d.session.repo.root)
        log("D/S from a linked worktree stay on its own root")
        action("Worktrees")
        await("project worktree from linked review") { worktreeList() != null }
        val options = requireNotNull(worktreeList())
        options.selectedIndex = (0 until options.model.size).single {
            (options.model.getElementAt(it) as Worktree).path == root.resolve("project")
        }
        options.requestFocusInWindow()
        delay(120)
        options.dispatchEvent(KeyEvent(options, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n'))
        await("return to project via W") { tab?.file === d }
        log("linked review to project via W passed")
        check(manager.openFiles.filterIsInstance<ReviewFile>().size == 4)
        log("D before focus ${trace(editor, d)}")
        manager.openFile(d, FileEditorOpenRequest.withFocus(true))
        delay(300)
        switchApplications(frame, root, editor, log) { commitAtTop(root) }
        delay(350)
        log("S after commit ${trace(diskEditor, s)}")
        log("D after commit ${trace(editor, d)}")
        check(!tree().isShowing && toolbar(msg("review.hide")).isShowing)
        check(!editor.document.text.contains("// new 80") && !diskEditor.document.text.contains("// new 80"))
        repeat(20) {
            manager.openFile(d, FileEditorOpenRequest.withFocus(true))
            delay(150)
            check(editors().single() === editor)
            if (editor.scrollingModel.verticalScrollOffset != y || editor.caretModel.offset != 0) {
                log("D early return $it ${trace(editor, d)}")
                delay(500)
                error("D expected $y after return $it, ${trace(editor, d)}, $dEvents")
            }
            manager.openFile(s, FileEditorOpenRequest.withFocus(true))
            delay(120)
            if (diskEditor.scrollingModel.verticalScrollOffset != diskY) {
                log("S early return $it ${trace(diskEditor, s)}")
                delay(500)
                error("S expected $diskY after return $it, ${trace(diskEditor, s)}, $events")
            }
            manager.openFile(external, FileEditorOpenRequest.withFocus(true))
            delay(30)
        }
        log("D/S/W tabs ×20, y=$y, diskY=$diskY, caret=0, HEAD advanced")
        // 切回后马上滚动，不移动光标，随后在防抖保存前离开。
        manager.openFile(s, FileEditorOpenRequest.withFocus(true))
        await("disk showing") { diskEditor.contentComponent.isShowing }
        val fastY = diskY + 90 * diskEditor.lineHeight
        diskEditor.scrollingModel.scrollVertically(fastY)
        check(diskEditor.scrollingModel.verticalScrollOffset == fastY)
        manager.openFile(external, FileEditorOpenRequest.withFocus(true))
        delay(160)
        manager.openFile(s, FileEditorOpenRequest.withFocus(true))
        delay(300)
        check(diskEditor.scrollingModel.verticalScrollOffset == fastY) {
            "immediate scroll expected=$fastY, ${trace(diskEditor, s)} $events"
        }
        log("scroll during layout and immediately hide: ${trace(diskEditor, s)}")
        manager.closeFile(externalDisk)
        manager.closeFile(external)
        manager.closeFile(s)
        manager.closeFile(d)
        await("review windows closed") { manager.openFiles.none { it is ReviewFile } && editor.isDisposed }
        action("Committed")
        val reopened = readable(Mode.COMMITTED, "row600 = 17")
        val modifier = KeyEvent(
            reopened.contentComponent, KeyEvent.KEY_PRESSED, System.currentTimeMillis(),
            InputEvent.META_DOWN_MASK, KeyEvent.VK_META, KeyEvent.CHAR_UNDEFINED
        )
        reopened.contentComponent.dispatchEvent(modifier)
        delay(400)
        check(reopened.scrollingModel.verticalScrollOffset == y) { "reopened = ${reopened.scrollingModel.verticalScrollOffset}" }
        check(!reopened.document.text.contains("// new 80"))
        check(service<ProgressStore>().history(d.session).reviewed.size == 2)
        reopened.caretModel.moveToOffset(reopened.document.text.indexOf("row604 = 17"))
        checkSource("File17.kt", "row604 = 17") { clickReady("review.open.source") }
        check(reopened.scrollingModel.verticalScrollOffset == y)
        log("D reopened at y=$y")
        toolbar(msg("review.refresh")).click()
        toolbar(msg("review.next.file")).click()
        toolbar(msg("review.previous.file")).click()
        val moved = readable(Mode.COMMITTED, "// new 80")
        delay(450)
        val newY = moved.scrollingModel.verticalScrollOffset
        check(newY == y + 80 * moved.lineHeight) { "refresh y=$newY" }
        check(service<ProgressStore>().history(d.session).reviewed.size == 1)
        log("refresh +80 during navigation y=$newY, changed file returned to unreviewed, unchanged mark retained")
        await("并排显示可用") { toolbar(msg("review.split")).isEnabled }
        toolbar(msg("review.split")).click()
        await("split") { editors().size == 2 }
        delay(400)
        val right = readable(Mode.COMMITTED, "// new 80")
        check(right.scrollingModel.verticalScrollOffset == newY)
        resizeAndToggle(right)
        verifyReadOnly(root, editors(), log)
        captureView("split")
        await("单栏显示可用") { toolbar(msg("review.split")).isEnabled }
        toolbar(msg("review.split")).click()
        val single = readable(Mode.COMMITTED, "// new 80")
        delay(350)
        check(single.scrollingModel.verticalScrollOffset == newY)
        log("single/split/single y=$newY")
        rapidSwitching()
        val restored = readable(Mode.COMMITTED, "row600 = 17")
        verifyLayout(frame, restored, log)
        val yBefore = restored.scrollingModel.verticalScrollOffset
        changeBaseVisibility(root, false)
        try {
            toolbar(msg("review.refresh")).click()
            await("failed refresh") { hasLabel(if (english) "Previous view retained" else "原视图已保留") }
            check(editors().single() === restored && restored.scrollingModel.verticalScrollOffset == yBefore)
            captureView("failed")
            toolbar(msg("review.next.file")).click()
            readable(Mode.COMMITTED, "row600 = 18\n")
            check(hasLabel(if (english) "Previous view retained" else "原视图已保留"))
            toolbar(msg("review.previous.file")).click()
            val returned = readable(Mode.COMMITTED, "row600 = 17\n")
            await("return after failed refresh") { returned.scrollingModel.verticalScrollOffset == yBefore }
            log("failed refresh retained existing editor and warning through navigation, y=$yBefore")
        } finally {
            changeBaseVisibility(root, true)
        }
        manager.closeFile(requireNotNull(tab).file)
        javaTree()
        emptyReview()
    }
}
