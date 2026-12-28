package dev.codediffinbox.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContext
import com.intellij.diff.EditorDiffViewer
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.simple.SimpleDiffViewer
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.tools.util.base.DiffViewerListener
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.LineCol
import com.intellij.diff.util.Side
import com.intellij.find.EditorSearchSession
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.ContextMenuPopupHandler
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import dev.codediffinbox.core.Comparison
import dev.codediffinbox.core.Position
import java.awt.KeyboardFocusManager
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.SwingUtilities

/**
 * 263 在每次重新显示时都会调用 rediff。不可变请求只需成功计算一次。
 * 直接嵌入内置文本查看器，不经过外部工具选择、合并或工作区文件相关扩展。
 */
class NativeDiff(
    project: Project,
    path: String,
    val comparison: Comparison,
    oldTitle: String,
    newTitle: String,
    val split: Boolean,
) : Disposable {
    private val context = object : DiffContext() {
        override fun getProject() = project
        override fun isWindowFocused() = SwingUtilities.getWindowAncestor(component)?.isFocused == true
        override fun isFocusedInWindow(): Boolean {
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return false
            return SwingUtilities.isDescendingFrom(owner, component)
        }

        override fun requestFocusInWindow() {
            viewer.preferredFocusedComponent?.requestFocusInWindow()
        }
    }.apply { putUserData(DiffUserDataKeys.PLACE, "CodeDiffInbox") }

    private val request: SimpleDiffRequest
    private val viewer: DiffViewerBase
    val component get() = viewer.component
    val editors: List<EditorEx>
    val current get() = (viewer as EditorDiffViewer).currentEditor as? EditorEx ?: editors.last()
    var readable = false
        private set
    var ready = false
        private set

    init {
        val type = FileTypeManager.getInstance().getFileTypeByFileName(path.substringAfterLast('/'))
            .takeUnless { it.isBinary } ?: PlainTextFileType.INSTANCE

        fun content(text: String) = EditorFactory.getInstance().createDocument(text).let { document ->
            document.setReadOnly(true)
            DiffContentFactory.getInstance().create(null, document, type)
        }
        request = SimpleDiffRequest(
            null, content(comparison.before.text), content(comparison.after.text), oldTitle, newTitle
        ).apply {
            putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
            putUserData(DiffUserDataKeys.FORCE_READ_ONLY_CONTENTS, booleanArrayOf(true, true))
            // Snapshot documents have no source file. Our action resolves the reviewed worktree on demand.
            putUserData(DiffUserDataKeys.GO_TO_SOURCE_DISABLE, true)
            putUserData(DiffUserDataKeys.DO_NOT_IGNORE_WHITESPACES, true)
            putUserData(DiffUserDataKeys.PREFERRED_FOCUS_SIDE, Side.RIGHT)
        }
        request.onAssigned(true)
        viewer = if (split) object : SimpleDiffViewer(context, request) {
            override fun uiDataSnapshot(sink: DataSink) = reviewData(sink)
            override fun isEditable(side: Side) = false
            override fun createEditorPopupChangesActions() = emptyList<AnAction>()
            override fun tryRediffSynchronously() = false
            override fun rediff(trySync: Boolean) {
                if (!ready) super.rediff(false)
            }
        } else object : UnifiedDiffViewer(context, request) {
            override fun uiDataSnapshot(sink: DataSink) = reviewData(sink)
            override fun isEditable(side: Side, respectLock: Boolean) = false
            override fun createEditorPopupChangesActions() = emptyList<AnAction>()
            override fun tryRediffSynchronously() = false
            override fun rediff(trySync: Boolean) {
                if (!ready) super.rediff(false)
            }
        }
        editors = (viewer as EditorDiffViewer).editors.map { it as EditorEx }
    }

    // The native single-file navigation provider suppresses other NextDiff/PreviousDiff
    // shortcuts even at the last change. The enclosing review owns navigation across files.
    private fun reviewData(sink: DataSink) {
        sink[CommonDataKeys.PROJECT] = context.project
        sink[DiffDataKeys.CURRENT_EDITOR] = current
    }

    fun start(sourceAction: AnAction? = null, onReady: () -> Unit) {
        viewer.addListener(object : DiffViewerListener() {
            override fun onAfterRediff() {
                if (ready) return
                // 单栏展示文档由平台拼接，渲染完成后也锁定这份内存副本。
                for (editor in editors) {
                    editor.isViewer = true
                    editor.document.setReadOnly(true)
                }
                ready = true
                readable = viewer !is UnifiedDiffViewer || viewer.isContentGood
                if (readable) onReady()
            }
        })
        viewer.init()
        for (editor in editors) {
            editor.isViewer = true
            editor.addPropertyChangeListener({ event ->
                if (event.propertyName == EditorEx.PROP_HEADER_COMPONENT) keepFindFieldVisible(editor)
            }, this)
            editor.gutterComponentEx.setShowDefaultGutterPopup(false)
            editor.gutterComponentEx.setGutterPopupGroup(DefaultActionGroup())
            val manager = ActionManager.getInstance()
            val group = DefaultActionGroup()
            if (sourceAction != null) {
                sourceAction.registerCustomShortcutSet(editor.contentComponent, this)
                group.add(sourceAction)
                group.addSeparator()
            }
            for (id in listOf(IdeActions.ACTION_COPY, IdeActions.ACTION_SELECT_ALL, IdeActions.ACTION_FIND)) {
                manager.getAction(id)?.let { group.add(it) }
            }
            editor.installPopupHandler(ContextMenuPopupHandler.Simple(group))
        }
        // 仅拦截只读正文的编辑命令，防止撤销回落到项目。查看器还包含可编辑的查找框。
        for (id in listOf(
            IdeActions.ACTION_UNDO, IdeActions.ACTION_REDO, IdeActions.ACTION_CUT,
            IdeActions.ACTION_PASTE, IdeActions.ACTION_DELETE
        )) {
            val shortcuts = ActionManager.getInstance().getAction(id)?.shortcutSet ?: continue
            val guard = object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = Unit
            }
            for (editor in editors) guard.registerCustomShortcutSet(shortcuts, editor.contentComponent, this)
        }
    }

    // 263 的查找栏默认优先保留右侧工具栏，窄栏下输入框可能缩到零，方向键也随之失效。
    private fun keepFindFieldVisible(editor: EditorEx) {
        val header = EditorSearchSession.get(editor)?.component ?: return
        val splitter = header.components.filterIsInstance<OnePixelSplitter>().singleOrNull() ?: return
        val field = splitter.firstComponent ?: return
        val actions = splitter.secondComponent ?: return
        splitter.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val stack = splitter.width < field.minimumSize.width + actions.minimumSize.width
                if (stack == splitter.isVertical) return
                splitter.orientation = stack
                splitter.setResizeEnabled(!stack)
                header.revalidate()
            }
        })
    }

    fun editor(right: Boolean) = if (right) editors.last() else editors.first()

    /** Deleted lines map to the nearest surviving line on the worktree side. */
    internal fun sourceCaret(): SourceCaret? {
        if (!readable) return null
        val editor = current
        val caret = LineCol.fromCaret(editor)
        val line = when {
            viewer is UnifiedDiffViewer -> viewer.transferLineFromOneside(Side.RIGHT, caret.line)
            viewer is SimpleDiffViewer && editor === editors.first() -> viewer.transferPosition(Side.LEFT, caret).line
            else -> caret.line
        }.coerceAtLeast(0)
        return SourceCaret(Position(line = line, context = comparison.after.context(line)), caret.column)
    }

    fun source(editor: EditorEx, displayLine: Int): Pair<Boolean, Int> {
        if (viewer !is UnifiedDiffViewer) return (editor === editors.last()) to displayLine
        val right = viewer.transferLineFromOnesideStrict(Side.RIGHT, displayLine)
        if (right >= 0) return true to right
        return false to viewer.transferLineFromOneside(Side.LEFT, displayLine)
    }

    fun display(right: Boolean, line: Int): Int {
        if (viewer !is UnifiedDiffViewer) return line
        return viewer.transferLineToOneside(if (right) Side.RIGHT else Side.LEFT, line)
    }

    fun foldLine(right: Boolean, displayLine: Int): Int {
        if (viewer !is UnifiedDiffViewer) return displayLine
        return viewer.transferLineFromOneside(if (right) Side.RIGHT else Side.LEFT, displayLine)
    }

    fun changes(right: Boolean): List<IntRange> = when (viewer) {
        is UnifiedDiffViewer -> viewer.diffChanges.orEmpty().map { it.line1 until it.line2 }
        is SimpleDiffViewer -> viewer.diffChanges.orEmpty().map {
            val side = if (right) Side.RIGHT else Side.LEFT
            // A deletion at EOF can start one past the last caret position on the empty side.
            val start = it.getStartLine(side).coerceAtMost(editor(right).document.lineCount - 1)
            start until maxOf(start + 1, it.getEndLine(side))
        }

        else -> emptyList()
    }

    fun expandAll(expand: Boolean) {
        when (viewer) {
            is UnifiedDiffViewer -> viewer.foldingModel.expandAll(expand)
            is SimpleDiffViewer -> viewer.foldingModel.expandAll(expand)
        }
    }

    override fun dispose() {
        Disposer.dispose(viewer)
        request.onAssigned(false)
    }
}
