package dev.codediffinbox.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.vcs.FileStatus
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.tree.ui.Control
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Status
import dev.codediffinbox.msg
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTree
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

internal class ChangeTree(
    private val store: ProgressStore,
    private val reviewed: ReviewedFiles,
    openSource: (Entry) -> Unit,
    private val selectFile: (Int, Boolean) -> Unit,
) :
    JPanel(BorderLayout()), Disposable {
    private var entries = emptyList<Entry>()
    private val tree = object : Tree() {
        override fun getScrollableTracksViewportWidth() = true

        override fun getToolTipText(event: MouseEvent): String? {
            return when (val row = getPathForLocation(event.x, event.y)?.item()) {
                is DirectoryRow -> msg("files.folder", visible(row.path))
                is FileRow -> {
                    val entry = row.change
                    val path = listOfNotNull(entry.oldPath, entry.path).joinToString(" → ") { visible(it) }
                    "${entry.status.label}  $path"
                }

                else -> null
            }
        }
    }
    private val search = SearchTextField(false)
    private val filter = Timer(125) { rebuild() }.apply { isRepeats = false }
    private var selected = -1
    private var adjusting = false
    private var flat = store.state.flat
    private val paths = linkedMapOf<Int, TreePath>()
    private val expansions = HashMap<String, Boolean>()
    private var hints = emptyMap<Int, String>()
    private var matches: List<Int>? = null
    var onFilter: () -> Unit = {}
    val focusTarget get() = search.textEditor
    var onlyPending = false
        private set
    val isFiltered get() = matches != null
    val resultCount get() = matches?.size ?: entries.size
    fun hint(index: Int) = hints[index]
    fun ordinal(index: Int) = (matches?.indexOf(index) ?: index) + 1

    fun adjacent(index: Int, delta: Int): Int? {
        if (filter.isRunning) rebuild()
        val scope = matches ?: return (index + delta).takeIf { it in entries.indices }
        val current = scope.indexOf(index)
        if (current == -1) return if (delta > 0) {
            scope.firstOrNull { it > index } ?: scope.firstOrNull()
        } else {
            scope.lastOrNull { it < index } ?: scope.lastOrNull()
        }
        return scope.getOrNull(current + delta)
    }

    fun marksChanged() {
        if (onlyPending) rebuild() else {
            tree.repaint()
            onFilter()
        }
    }

    fun togglePending() {
        onlyPending = !onlyPending
        rebuild()
    }

    fun clearFilter() {
        onlyPending = false
        search.text = ""
        rebuild()
    }

    init {
        search.showSearchHint(msg("files.search"))
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter.restart()
        })
        search.textEditor.addActionListener {
            if (filter.isRunning) rebuild()
            val current = (tree.selectionPath?.item() as? FileRow)?.index
            (current ?: paths.keys.firstOrNull())?.let { selectFile(it, true) }
        }
        search.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.modifiersEx != 0) return
                when (e.keyCode) {
                    KeyEvent.VK_UP, KeyEvent.VK_DOWN -> {
                        val current = (tree.selectionPath?.item() as? FileRow)?.index ?: -1
                        val delta = if (e.keyCode == KeyEvent.VK_UP) -1 else 1
                        adjacent(current, delta)?.let {
                            select(it)
                            selectFile(it, false)
                        }
                    }
                    KeyEvent.VK_ESCAPE -> if (search.text.isNotEmpty()) clearFilter() else return
                    else -> return
                }
                e.consume()
            }
        })
        tree.isRootVisible = false
        tree.isHorizontalAutoScrollingEnabled = false
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.cellRenderer = Renderer()
        fun entry(path: TreePath?) = (path?.item() as? FileRow)?.let { entries.getOrNull(it.index) }
        fun at(event: MouseEvent) = entry(tree.getPathForLocation(event.x, event.y))
        tree.installPathMenu(openSource, ::at)
        GoToSourceAction({ entry(tree.selectionPath) }, openSource).registerCustomShortcutSet(tree, this)
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val file = at(event)?.takeIf { it.hasSource } ?: return false
                openSource(file)
                return true
            }
        }.installOn(tree)
        tree.emptyText.text = msg("files.empty")
        ToolTipManager.sharedInstance().registerComponent(tree)
        tree.addTreeSelectionListener {
            if (!adjusting) (tree.selectionPath?.item() as? FileRow)?.let { selectFile(it.index, false) }
        }
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(e: TreeExpansionEvent) = remember(e, true)
            override fun treeCollapsed(e: TreeExpansionEvent) = remember(e, false)
            private fun remember(e: TreeExpansionEvent, expanded: Boolean) {
                if (adjusting || onlyPending || search.text.isNotBlank()) return
                val dir = e.path.item() as? DirectoryRow ?: return
                expansions[dir.path] = expanded
            }
        })
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) (tree.selectionPath?.item() as? FileRow)?.let { selectFile(it.index, true); e.consume() }
            }
        })
        add(searchRow(), BorderLayout.NORTH)
        add(JBScrollPane(tree).apply {
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            border = JBUI.Borders.empty()
        }, BorderLayout.CENTER)
        rebuild()
    }

    private fun TreePath.item() = (lastPathComponent as? DefaultMutableTreeNode)?.userObject

    private fun searchRow(): JPanel {
        val toggle =
            object : DumbAwareToggleAction(msg("files.flat"), msg("files.toggle"), AllIcons.Actions.ListFiles) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = flat
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    flat = state
                    store.setFlat(state)
                    rebuild()
                }
            }
        val bar =
            ActionManager.getInstance().createActionToolbar("CodeDiffInbox.Files", DefaultActionGroup(toggle), true)
        bar.setTargetComponent(tree)
        return JPanel(BorderLayout(JBUI.scale(3), 0)).apply {
            border = JBUI.Borders.empty(3, 6, 3, 3)
            add(search, BorderLayout.CENTER)
            add(bar.component, BorderLayout.EAST)
        }
    }

    fun setEntries(files: List<Entry>, index: Int) {
        if (files !== entries) {
            selected = index
            entries = files
            hints = duplicateHints(files)
            rebuild()
        } else {
            select(index)
        }
    }

    private fun rebuild() {
        filter.stop()
        val query = search.text.trim()
        val root = changeNodes(entries, query, flat, hints, if (onlyPending) reviewed else null)
        tree.emptyText.text = when {
            !onlyPending -> msg("files.empty")
            query.isNotBlank() -> msg("files.pending.empty")
            else -> msg("files.complete")
        }
        val folders = ArrayList<TreePath>()
        paths.clear()
        for (node in root.preorderEnumeration()) {
            val child = node as DefaultMutableTreeNode
            when (val row = child.userObject) {
                is FileRow -> paths[row.index] = TreePath(child.path)
                is DirectoryRow -> folders.add(TreePath(child.path))
            }
        }
        adjusting = true
        try {
            tree.showsRootHandles = !flat
            tree.putClientProperty(
                Control.Painter.KEY,
                if (flat) Control.Painter.LEAF_WITHOUT_INDENT else Control.Painter.COMPACT
            )
            tree.model = DefaultTreeModel(root)
            if (!flat) {
                if (query.isEmpty() && !onlyPending) expansions.keys.retainAll(folders.mapTo(HashSet()) { (it.item() as DirectoryRow).path })
                for (path in folders) {
                    val expanded = if (query.isEmpty()) expansions[(path.item() as DirectoryRow).path] else null
                    if ((expanded ?: (folders.size <= 100)) && tree.isVisible(path)) tree.expandPath(path)
                }
                if (query.isNotEmpty()) paths.values.firstOrNull()?.let { tree.scrollPathToVisible(it) }
            }
        } finally {
            adjusting = false
        }
        matches = if (query.isBlank() && !onlyPending) null else paths.keys.toList()
        select(selected)
        onFilter()
    }

    fun select(index: Int) {
        selected = index
        val path = paths[index]
        adjusting = true
        try {
            if (path == null) {
                tree.clearSelection()
                return
            }
            tree.selectionPath = path
            tree.scrollPathToVisible(path)
        } finally {
            adjusting = false
        }
    }

    override fun dispose() {
        filter.stop()
        ToolTipManager.sharedInstance().unregisterComponent(tree)
        paths.clear()
        expansions.clear()
        entries = emptyList()
        hints = emptyMap()
        matches = null
        onFilter = {}
        tree.model = DefaultTreeModel(DefaultMutableTreeNode())
    }

    private inner class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            val item = (value as? DefaultMutableTreeNode)?.userObject ?: return
            if (item is DirectoryRow) {
                icon = AllIcons.Nodes.Folder
                appendWithClipping(visible(item.label), middleClip)
                return
            }
            if (item !is FileRow) return
            val entry = item.change
            icon = FileTypeManager.getInstance().getFileTypeByFileName(item.name).icon
            val color = when (entry.status) {
                Status.ADDED, Status.UNTRACKED -> FileStatus.ADDED.color
                Status.REMOVED -> FileStatus.DELETED.color
                Status.CONFLICT -> FileStatus.MERGED_WITH_CONFLICTS.color
                else -> FileStatus.MODIFIED.color
            }
            val attributes = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, color)
            val done = entries.getOrNull(item.index)?.let { it.change === entry && it in reviewed } == true
            if (done) append("✓  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            val name = visible(item.name)
            if (item.hint.isEmpty()) {
                appendWithClipping(name, attributes, middleClip)
            } else {
                // 平铺时文件名左对齐，只有同名文件才为目录提示预留一小段行宽。
                val metrics = tree.getFontMetrics(tree.font)
                val hint = visible(item.hint)
                val insets = tree.insets
                val width =
                    tree.width - insets.left - insets.right - (icon?.iconWidth ?: 0) - iconTextGap - JBUI.scale(12)
                val reserved = minOf(metrics.stringWidth(hint), width / 3)
                append(if (width > 0) clipMiddle(name, width - reserved, metrics::stringWidth) else name, attributes)
                appendWithClipping("   $hint", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES, middleClip)
            }
            if (entry.status != Status.MODIFIED && entry.status != Status.ADDED) append(
                "   ${entry.status.label}",
                SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES
            )
            if (item.summary) append(msg("files.summary"), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
    }
}

private val middleClip = SimpleColoredComponent.FragmentTextClipper { _, graphics, _, text, width ->
    clipMiddle(text, width - JBUI.scale(4), graphics.fontMetrics::stringWidth)
}
