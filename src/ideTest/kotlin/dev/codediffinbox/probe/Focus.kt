package dev.codediffinbox.probe

import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.ui.LafManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Desktop
import java.awt.Point
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JFrame
import kotlin.math.abs

/** 仅在显式请求 --focus 且位于独立测试实例时才运行，退出时关闭测试同伴。 */
internal suspend fun switchApplications(
    frame: JFrame,
    root: Path,
    editor: EditorEx,
    log: (String) -> Unit,
    update: suspend () -> Unit,
) {
    val peer = root.resolve("FocusPeer")
    if (!Files.isExecutable(peer)) {
        verifyFocusRecovery(frame, editor, log, update)
        return
    }
    val original = editor.scrollingModel.verticalScrollOffset
    check(original > 0 && editor.caretModel.offset == 0)
    val scope = Disposer.newDisposable()
    var caretMoves = 0
    var jumps = 0
    var expected = -1
    editor.caretModel.addCaretListener(object : CaretListener {
        override fun caretPositionChanged(event: CaretEvent) {
            caretMoves++
        }
    }, scope)
    editor.scrollingModel.addVisibleAreaListener({ event ->
        if (expected >= 0 && !event.newRectangle.isEmpty && event.newRectangle.y != expected) jumps++
    }, scope)
    try {
        val y = scrollWithoutCaret(editor, log)
        expected = y
        switchToPeer(frame, peer, editor, y, log, update)
        switchWindows(root, frame, editor, y, log)
        delay(650)
        check(editor.scrollingModel.verticalScrollOffset == y && editor.caretModel.offset == 0)
        log("after settling y=$y, caret moves=$caretMoves, off-position viewport events=$jumps")
        check(caretMoves == 0 && jumps == 0)
    } finally {
        Disposer.dispose(scope)
    }
    // Restore the fixture only after all foreground assertions. The later refresh test uses a known anchor.
    editor.scrollingModel.scrollVertically(original)
    delay(260)
    check(editor.scrollingModel.verticalScrollOffset == original && editor.caretModel.offset == 0)
}

/** Send fractional wheel deltas only to this viewer, with a short decelerating tail. */
private suspend fun scrollWithoutCaret(editor: EditorEx, log: (String) -> Unit): Int {
    val pane = editor.scrollPane
    val before = editor.scrollingModel.verticalScrollOffset
    var fractional = 0
    val listener = MouseWheelListener {
        if (it.wheelRotation == 0 && it.preciseWheelRotation != 0.0) fractional++
    }
    pane.addMouseWheelListener(listener)
    try {
        val origin = pane.locationOnScreen
        val deltas = List(24) { 0.85 } + listOf(0.7, 0.55, 0.4, 0.31, 0.23, 0.15, 0.08, 0.04)
        for (delta in deltas) {
            pane.dispatchEvent(MouseWheelEvent(
                pane, MouseWheelEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0,
                80, 80, origin.x + 80, origin.y + 80, 0, false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 0, delta
            ))
            delay(12)
        }
        delay(380)
        val y = editor.scrollingModel.verticalScrollOffset
        log("precise wheel events=$fractional, y=$before -> $y, caret=${editor.caretModel.offset}")
        check(fractional == deltas.size && y > before + editor.lineHeight && editor.caretModel.offset == 0)
        return y
    } finally {
        pane.removeMouseWheelListener(listener)
    }
}

private suspend fun switchToPeer(
    frame: JFrame,
    peer: Path,
    editor: EditorEx,
    y: Int,
    log: (String) -> Unit,
    update: suspend () -> Unit,
) {
    val app = ApplicationManager.getApplication()
    val started = System.nanoTime()
    val process = ProcessBuilder(peer.toString()).directory(peer.parent.toFile())
        .redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val input = process.inputStream.bufferedReader()
        val output = process.outputStream.bufferedWriter()
        suspend fun waitFor(name: String, timeoutMs: Long = 8000, predicate: () -> Boolean) {
            val ok = withTimeoutOrNull(timeoutMs) {
                while (!predicate()) {
                    check(process.isAlive) { "Focus helper exit=${process.exitValue()} during $name" }
                    delay(25)
                }
                true
            }
            check(ok == true) {
                "$name timeout. peer=${process.isAlive}, ready=${input.ready()}, active=${app.isActive}, frame=${frame.isFocused}"
            }
        }
        waitFor("AppKit launch", 30_000) { input.ready() }
        check(input.readLine() == "ready")
        log("AppKit ready in ${(System.nanoTime() - started) / 1_000_000} ms")
        log("focus starting IDE active=${app.isActive}, frame=${frame.isFocused}")
        val warmup = if (frame.isFocused && app.isActive) 0 else 1
        repeat(20 + warmup) { i ->
            output.write("focus\n")
            output.flush()
            waitFor("peer active $i") { input.ready() }
            check(input.readLine() == "active")
            waitFor("IDE deactivated $i") { !app.isActive && !frame.isFocused }
            if (i == 0) log("peer active and IDE deactivated")
            if (i == warmup) update()
            output.write("back\n")
            output.flush()
            // 先让同伴通过 AppKit 交还前台，避免 AWT 与 AppKit 同时请求激活。
            val returned = withTimeoutOrNull(500) {
                while (!input.ready() || !app.isActive) delay(25)
                true
            }
            if (returned != true) Desktop.getDesktop().requestForeground(true)
            waitFor("peer inactive $i") { input.ready() }
            check(input.readLine() == "inactive")
            waitFor("IDE activated $i") { app.isActive }
            if (!frame.isFocused) {
                frame.toFront()
                frame.requestFocus()
            }
            waitFor("IDE frame focused $i") { app.isActive && frame.isFocused }
            if (i == 0) log("IDE reactivated")
            delay(180)
            check(!editor.isDisposed && editor.caretModel.offset == 0 && editor.scrollingModel.verticalScrollOffset == y) {
                "application switch $i -> ${editor.scrollingModel.verticalScrollOffset}"
            }
            check(!editor.document.text.contains("// new 80"))
        }
        log("focus peer ×20, OS activation confirmed, y=$y, caret=0")
    } finally {
        process.outputStream.close()
        withContext(Dispatchers.IO) {
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }
}

private suspend fun switchWindows(root: Path, frame: JFrame, editor: EditorEx, y: Int, log: (String) -> Unit) {
    val manager = ProjectManagerEx.getInstanceEx()
    val first = manager.openProjects.single()
    val path = withContext(Dispatchers.IO) { Files.createDirectory(root.resolve("window-peer")) }
    val second = withContext(Dispatchers.Default) {
        val options = OpenProjectTask {
            isNewProject = true
            forceOpenInNewFrame = true
        }
        checkNotNull(manager.openProjectAsync(path, options))
    }
    suspend fun focus(target: JFrame, previous: JFrame) {
        target.toFront()
        target.requestFocus()
        val focused = withTimeoutOrNull(8000) {
            while (!target.isActive || !target.isFocused || previous.isFocused) delay(25)
            true
        }
        check(focused == true) {
            "窗口激活超时，目标为主窗口=${target === frame}，目标焦点=${target.isFocused}，原窗口焦点=${previous.isFocused}"
        }
    }

    try {
        val wm = WindowManager.getInstance()
        val other = withTimeout(20_000) {
            while (wm.getFrame(second)?.isShowing != true) delay(25)
            requireNotNull(wm.getFrame(second))
        }
        check(first !== second && wm.getFrame(first) === frame && other !== frame)
        check(Path.of(requireNotNull(second.basePath)) == path)
        log("two distinct project frames open=${manager.openProjects.size}, initial y=$y")
        if (!ApplicationManager.getApplication().isActive) Desktop.getDesktop().requestForeground(true)
        focus(frame, other)
        repeat(20) {
            focus(other, frame)
            focus(frame, other)
            delay(150)
            check(!editor.isDisposed && editor.caretModel.offset == 0 && editor.scrollingModel.verticalScrollOffset == y)
            check(!editor.document.text.contains("// new 80"))
        }
        log("IDE project windows ×20, focus confirmed, y=$y, caret=0")
    } finally {
        withContext(Dispatchers.Default) { check(manager.forceCloseProjectAsync(second)) }
        check(manager.openProjects.single() === first)
    }
}

internal suspend fun verifyLayout(frame: JFrame, editor: EditorEx, log: (String) -> Unit) {
    fun top() = editor.xyToLogicalPosition(Point(0, editor.scrollingModel.verticalScrollOffset)).line
    val line = top()
    val size = frame.size
    val font = editor.colorsScheme.editorFontSize2D
    val laf = LafManager.getInstance()
    val theme = requireNotNull(laf.currentUIThemeLookAndFeel)
    val other = laf.installedThemes.first { it.isDark != theme.isDark }
    suspend fun verify(what: String) {
        delay(550)
        check(abs(top() - line) <= 1) { "$what moved $line -> ${top()}" }
        log("$what top=${top()}")
    }
    try {
        frame.setSize(size.width - 100, size.height - 75)
        verify("resize")
        editor.setFontSize(font + 3f)
        verify("font +3")
        laf.setCurrentLookAndFeel(other, false)
        laf.updateUI()
        verify("theme ${other.name}")
    } finally {
        laf.setCurrentLookAndFeel(theme, false)
        laf.updateUI()
        editor.setFontSize(font)
        frame.size = size
        delay(500)
    }
}

/** Exercise the actual plugin listeners in a locked desktop or headless display.
 * This does not claim to change the foreground application.
 */
private suspend fun verifyFocusRecovery(
    frame: JFrame,
    editor: EditorEx,
    log: (String) -> Unit,
    update: suspend () -> Unit,
) {
    val listeners = frame.windowFocusListeners.filter {
        it.javaClass.name.startsWith("dev.codediffinbox.ui.Viewport")
    }
    check(listeners.isNotEmpty())
    val y = editor.scrollingModel.verticalScrollOffset
    check(y > 0 && editor.caretModel.offset == 0)
    repeat(20) { i ->
        listeners.forEach { it.windowLostFocus(WindowEvent(frame, WindowEvent.WINDOW_LOST_FOCUS)) }
        if (i == 0) update()
        editor.scrollingModel.disableAnimation()
        editor.scrollingModel.scrollVertically(0)
        delay(35)
        check(editor.scrollingModel.verticalScrollOffset == 0)
        listeners.forEach { it.windowGainedFocus(WindowEvent(frame, WindowEvent.WINDOW_GAINED_FOCUS)) }
        val restored = withTimeoutOrNull(2500) {
            while (editor.scrollingModel.verticalScrollOffset != y) delay(20)
            true
        }
        check(restored == true && editor.caretModel.offset == 0) { "lost reading position on focus cycle $i" }
    }
    log("simulated focus events with forced top ×20, y=$y, caret=0")
    editor.caretModel.moveToLogicalPosition(com.intellij.openapi.editor.LogicalPosition(120, 0))
    editor.scrollingModel.disableAnimation()
    editor.scrollingModel.scrollVertically(y)
    delay(250)
    listeners.forEach { it.windowLostFocus(WindowEvent(frame, WindowEvent.WINDOW_LOST_FOCUS)) }
    listeners.forEach { it.windowGainedFocus(WindowEvent(frame, WindowEvent.WINDOW_GAINED_FOCUS)) }
    editor.scrollingModel.scrollVertically(110 * editor.lineHeight)
    delay(260)
    check(editor.caretModel.logicalPosition.line == 120 && editor.scrollingModel.verticalScrollOffset == y)
    editor.caretModel.moveToOffset(0)
    editor.scrollingModel.disableAnimation()
    editor.scrollingModel.scrollVertically(y)
    log("late nonzero caret reveal recovered at y=$y")
}
