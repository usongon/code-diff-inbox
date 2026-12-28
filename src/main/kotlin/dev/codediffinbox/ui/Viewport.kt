package dev.codediffinbox.ui

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.util.Disposer
import dev.codediffinbox.core.Position
import java.awt.Point
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.abs

/** 只在 EDT 使用。滚动期间不遍历折叠区、不计算摘要也不写入状态。 */
class Viewport(
    private val diff: NativeDiff,
    private val onInteraction: () -> Unit = {},
    private val save: (Position) -> Unit,
) : Disposable {
    private var window: Window? = null
    private var position: Position? = null
    private var dirty = false
    private var active = false
    private var disposed = false
    private var aligning = false
    private var pendingFolds = false
    private var inputEditor: EditorEx? = null
    private var lineHeight = 0
    private var lastShown = 0L
    private var lastInput = 0L
    private val settle = Timer(90) { align() }.apply { isRepeats = false }
    private val idle = Timer(220) { flush() }.apply { isRepeats = false }
    private val focus = object : WindowAdapter() {
        override fun windowLostFocus(e: WindowEvent) = pause()
        override fun windowGainedFocus(e: WindowEvent) = resume()
    }
    private val showing = HierarchyListener {
        if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
            if (diff.component.isShowing) resume() else pause()
        }
    }

    init {
        Disposer.register(diff, this)
        diff.component.addHierarchyListener(showing)
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(LafManagerListener.TOPIC, LafManagerListener { layoutChanged() })
        bus.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { layoutChanged() })
        for (editor in diff.editors) listen(editor)
    }

    private fun listen(editor: EditorEx) {
        val mouse = object : MouseAdapter() {
            override fun mouseWheelMoved(e: MouseWheelEvent) = userInput(editor)
            override fun mousePressed(e: MouseEvent) = userInput(editor)
        }
        val key = object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                // 切应用、重复按审查快捷键时的修饰键不代表用户要改变阅读位置。
                when (e.keyCode) {
                    KeyEvent.VK_UP, KeyEvent.VK_DOWN, KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT,
                    KeyEvent.VK_PAGE_UP, KeyEvent.VK_PAGE_DOWN, KeyEvent.VK_HOME, KeyEvent.VK_END,
                    KeyEvent.VK_SPACE -> userInput(editor)
                }
            }
        }
        val pane = editor.scrollPane
        pane.addMouseWheelListener(mouse)
        pane.verticalScrollBar.addMouseListener(mouse)
        pane.horizontalScrollBar.addMouseListener(mouse)
        editor.contentComponent.addMouseListener(mouse)
        editor.contentComponent.addKeyListener(key)
        Disposer.register(this, Disposable {
            pane.removeMouseWheelListener(mouse)
            pane.verticalScrollBar.removeMouseListener(mouse)
            pane.horizontalScrollBar.removeMouseListener(mouse)
            editor.contentComponent.removeMouseListener(mouse)
            editor.contentComponent.removeKeyListener(key)
        })
        editor.addPropertyChangeListener({
            if (it.propertyName == EditorEx.PROP_FONT_SIZE_2D || it.propertyName == EditorEx.PROP_FONT_SIZE) {
                layoutChanged()
            }
        }, this)
        editor.foldingModel.addListener(object : FoldingListener {
            override fun onFoldProcessingEnd() {
                if (canSample()) sample(editor)
            }
        }, this)
        editor.scrollingModel.addVisibleAreaListener({ event ->
            if (!active || !diff.ready || aligning || disposed) return@addVisibleAreaListener
            val area = event.newRectangle
            if (area.isEmpty) return@addVisibleAreaListener
            val old = event.oldRectangle
            if (old == null || old.size != area.size || lineHeight != editor.lineHeight) {
                layoutChanged()
                return@addVisibleAreaListener
            }
            if (editor !== (inputEditor ?: diff.current) || pendingFolds) return@addVisibleAreaListener
            val mark = position
            // IDE 重新布局时可能把视口暂时放在首行。显式滚轮、按键和拖动始终优先。
            if (mark != null && lastInput < lastShown && System.nanoTime() - lastShown < 500_000_000L) {
                // A focus request may scroll to a distant caret. It is never a reading anchor.
                val caretY = editor.visualPositionToXY(editor.caretModel.visualPosition).y
                val revealedCaret = abs(area.y - old.y) >= area.height &&
                    caretY !in old.y until old.y + old.height && caretY in area.y until area.y + area.height
                if ((area.y == 0 && old.y > editor.lineHeight) || revealedCaret) {
                    layoutChanged()
                    return@addVisibleAreaListener
                }
            }
            if (settle.isRunning) {
                // 部分触控板只产生视口事件。若起点仍是书签且布局尺寸未变，
                // 这段滚动必须立即接管定位，即使在下一帧就隐藏标签。
                if (mark != null && old.y != expectedY(editor, mark)) return@addVisibleAreaListener
                settle.stop()
            }
            onInteraction()
            sample(editor)
        }, this)
    }

    fun start(initial: Position?) {
        position = initial
        pendingFolds = initial != null
        lineHeight = diff.current.lineHeight
        resume()
    }

    fun pause() {
        active = false
        settle.stop()
        flush()
    }

    fun resume() {
        if (disposed || !diff.component.isShowing || !diff.ready) return
        lastShown = System.nanoTime()
        val owner = SwingUtilities.getWindowAncestor(diff.component)
        if (owner !== window) {
            window?.removeWindowFocusListener(focus)
            window = owner
            owner?.addWindowFocusListener(focus)
        }
        active = true
        layoutChanged()
    }

    private fun layoutChanged() {
        if (!disposed && active && !aligning && diff.ready) settle.restart()
    }

    fun userInput(editor: EditorEx) {
        if (!diff.ready || disposed || !editor.contentComponent.isShowing) return
        // macOS 可直接滚动非活动窗口，明确的输入事件比窗口焦点更可信。
        active = true
        onInteraction()
        lastInput = System.nanoTime()
        settle.stop()
        pendingFolds = false
        inputEditor = editor
        lineHeight = editor.lineHeight
        sample(editor)
    }

    private fun canSample() = active && !disposed && !aligning && !settle.isRunning && diff.ready

    private fun sample(editor: EditorEx) {
        if (!editor.contentComponent.isShowing || editor.isDisposed) return
        val area = editor.scrollingModel.visibleArea
        if (area.isEmpty || area.y < 0) return
        val top = editor.xyToLogicalPosition(Point(0, area.y)).line.coerceIn(0, editor.document.lineCount - 1)
        val (right, line) = diff.source(editor, top)
        if (line < 0) return
        val offset = area.y - editor.logicalPositionToXY(LogicalPosition(top, 0)).y
        position = Position(right, line, offset, area.x.coerceAtLeast(0))
        lineHeight = editor.lineHeight
        dirty = true
        idle.restart()
    }

    fun flush(): Position? {
        idle.stop()
        val mark = position ?: return null
        if (!dirty || disposed) return mark
        val editor = diff.editor(mark.right)
        if (editor.isDisposed) return mark
        val folds = editor.foldingModel.allFoldRegions.asSequence().filter { it.isValid }.take(128).map {
            val top = editor.document.getLineNumber(it.startOffset)
            val line = diff.foldLine(mark.right, top) + 1
            if (it.isExpanded) line else -line
        }.toList()
        val saved = mark.copy(context = diff.comparison.lines(mark.right).context(mark.line), folds = folds)
        position = saved
        dirty = false
        save(saved)
        return saved
    }

    private fun expectedY(editor: EditorEx, mark: Position): Int {
        val row = diff.display(mark.right, mark.line).coerceIn(0, editor.document.lineCount - 1)
        return editor.logicalPositionToXY(LogicalPosition(row, 0)).y + mark.pixel
    }

    private fun align() {
        if (!active || disposed || !diff.ready || !diff.component.isShowing) return
        val mark = position
        val editor = mark?.let { diff.editor(it.right) } ?: diff.current
        if (editor.scrollingModel.visibleArea.isEmpty) return
        aligning = true
        try {
            if (mark != null) {
                val row = diff.display(mark.right, mark.line).coerceIn(0, editor.document.lineCount - 1)
                if (pendingFolds) {
                    restoreFolds(editor, mark, row)
                    pendingFolds = false
                }
                val y = expectedY(editor, mark)
                val area = editor.scrollingModel.visibleArea
                if (area.y != y || area.x != mark.horizontal) scroll(editor, mark.horizontal, y)
            }
            sample(editor)
        } finally {
            aligning = false
        }
    }

    private fun restoreFolds(editor: EditorEx, mark: Position, row: Int) {
        val model = editor.foldingModel
        val states = mark.folds.associate { abs(it) - 1 to (it > 0) }
        val offset = editor.document.getLineStartOffset(row)
        model.runBatchFoldingOperation({
            for (region in model.allFoldRegions) {
                val top = editor.document.getLineNumber(region.startOffset)
                val expanded = states[diff.foldLine(mark.right, top)]
                if (offset > region.startOffset && offset < region.endOffset) {
                    region.isExpanded = true
                } else if (expanded != null && expanded != region.isExpanded) {
                    region.isExpanded = expanded
                }
            }
        }, true, false)
    }

    fun setSoftWraps(enabled: Boolean) {
        if (disposed || !diff.readable) return
        val mark = flush()
        aligning = true
        try {
            diff.editors.forEach { it.settings.isUseSoftWraps = enabled }
            if (mark != null) {
                position = mark.copy(horizontal = 0, pixel = mark.pixel % diff.editor(mark.right).lineHeight)
            }
        } finally {
            aligning = false
        }
        layoutChanged()
    }

    fun scrollToRow(editor: EditorEx, line: Int, moveCaret: Boolean) {
        userInput(editor)
        val top = line.coerceIn(0, editor.document.lineCount - 1)
        if (moveCaret) {
            editor.selectionModel.removeSelection()
            editor.caretModel.moveToOffset(editor.document.getLineStartOffset(top))
        }
        scroll(editor, 0, editor.logicalPositionToXY(LogicalPosition(top, 0)).y)
        sample(editor)
    }

    private fun scroll(editor: EditorEx, x: Int, y: Int) {
        val model = editor.scrollingModel
        model.disableAnimation()
        try {
            model.scroll(x, y.coerceAtLeast(0))
        } finally {
            model.enableAnimation()
        }
    }

    override fun dispose() {
        disposed = true
        settle.stop()
        idle.stop()
        window?.removeWindowFocusListener(focus)
        diff.component.removeHierarchyListener(showing)
    }
}
