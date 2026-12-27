package dev.codediffinbox.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.icons.AllIcons
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.TextComponentEmptyText
import com.intellij.util.ui.UIUtil
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.Repository
import dev.codediffinbox.git.Worktree
import dev.codediffinbox.msg
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.ListCellRenderer
import javax.swing.JScrollPane
import java.nio.file.Path
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

internal fun SearchTextField.showSearchHint(hint: String) {
    textEditor.emptyText.text = hint
    textEditor.accessibleContext.accessibleName = hint
    textEditor.putClientProperty(TextComponentEmptyText.STATUS_VISIBLE_FUNCTION,
        java.util.function.Predicate<javax.swing.text.JTextComponent> { it.document.length == 0 })
}

internal fun worktreePopup(
    project: Project,
    repo: Repository,
    items: List<Worktree>,
    selected: Worktree,
    active: Repository?,
    choose: (Worktree, Mode) -> Unit,
): JBPopup {
    val search = SearchTextField(false)
    search.showSearchHint(msg("trees.filter"))
    search.border = JBUI.Borders.empty(5, 8)
    val list = object : JBList<Worktree>(items) {
        override fun getScrollableTracksViewportWidth() = true

        override fun getToolTipText(event: MouseEvent): String? {
            val row = locationToIndex(event.point)
            if (row < 0 || !getCellBounds(row, row).contains(event.point)) return null
            val item = model.getElementAt(row)
            return visible("${item.name}  ·  ${item.path}  ·  ${item.head}")
        }
    }.apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = items.size.coerceIn(2, 7)
        cellRenderer = WorktreeRenderer(repo.root, active)
        fixedCellHeight = maxOf(JBUI.scale(46), getFontMetrics(font).height * 2 + JBUI.scale(9))
        emptyText.text = msg("trees.no.match")
        setSelectedValue(selected, true)
    }
    search.addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) {
            val query = search.text.trim().split(Regex("\\s+"))
            val matches = items.filter { item ->
                val text = "${item.name} ${item.path} ${item.head}"
                query.all { text.contains(it, ignoreCase = true) }
            }
            list.setListData(matches.toTypedArray())
            if (matches.isNotEmpty()) list.setSelectedValue(
                if (selected in matches) selected else matches.firstOrNull { it.unavailable == null } ?: matches.first(),
                true
            )
        }
    })

    val panel = JPanel(BorderLayout())
    panel.add(search, BorderLayout.NORTH)
    val rows = JBScrollPane(list).apply {
        border = JBUI.Borders.empty()
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        preferredSize = java.awt.Dimension(JBUI.scale(580), list.fixedCellHeight * list.visibleRowCount + list.insets.top + list.insets.bottom + JBUI.scale(6))
    }
    panel.add(rows, BorderLayout.CENTER)
    lateinit var popup: JBPopup
    fun open(disk: Boolean) {
        val item = list.selectedValue ?: return
        if (popup.isDisposed || item.unavailable != null) return
        popup.cancel()
        choose(item, if (disk) Mode.DISK else Mode.COMMITTED)
    }

    fun handle(e: KeyEvent): Boolean {
        if (e.id != KeyEvent.KEY_PRESSED || e.isConsumed) return false
        when (e.keyCode) {
            KeyEvent.VK_ENTER -> open(e.isShiftDown)
            KeyEvent.VK_ESCAPE -> popup.cancel()
            KeyEvent.VK_UP, KeyEvent.VK_DOWN -> {
                val delta = if (e.keyCode == KeyEvent.VK_UP) -1 else 1
                if (list.model.size > 0) {
                    list.selectedIndex = (list.selectedIndex + delta).coerceIn(0, list.model.size - 1)
                    list.ensureIndexIsVisible(list.selectedIndex)
                }
            }

            else -> return false
        }
        e.consume()
        return true
    }

    val keys = object : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
            handle(e)
        }
    }
    search.textEditor.addKeyListener(keys)
    list.addKeyListener(keys)
    list.addMouseListener(object : MouseAdapter() {
        override fun mouseClicked(e: MouseEvent) {
            val index = list.locationToIndex(e.point)
            if (SwingUtilities.isLeftMouseButton(e) && index >= 0 && list.getCellBounds(index, index)
                    .contains(e.point)
            ) {
                list.selectedIndex = index
                open(e.isShiftDown)
            }
        }
    })
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, search.textEditor)
        .setProject(project).setRequestFocus(true).setResizable(true)
        .setTitle(msg("trees.title", visible(repo.root.fileName.toString())))
        .setAdText(msg("trees.keys"))
        .setKeyEventHandler(::handle)
        .createPopup()
    return popup
}

private class WorktreeRenderer(private val origin: Path, private val active: Repository?) :
    JPanel(BorderLayout(JBUI.scale(8), 0)), ListCellRenderer<Worktree> {
    private val branch = label()
    private val pathLabel = label()
    private val revision = label()

    private fun label() = JBLabel().apply { putClientProperty("html.disable", true) }

    init {
        border = JBUI.Borders.empty(4, 12)
        add(JPanel(java.awt.GridLayout(2, 1)).apply {
            isOpaque = false
            add(branch)
            add(pathLabel)
        }, BorderLayout.CENTER)
        add(revision, BorderLayout.EAST)
    }

    override fun getListCellRendererComponent(
        list: JList<out Worktree>, value: Worktree, index: Int, selected: Boolean, hasFocus: Boolean,
    ): java.awt.Component {
        background = if (selected) list.selectionBackground else list.background
        val primary = if (selected) list.selectionForeground else list.foreground
        val secondary = if (selected) primary else UIUtil.getContextHelpForeground()
        val name = visible(value.name)
        val path = visible(value.path.toString())
        val identity = when {
            value.path == origin -> msg("trees.project")
            active?.root == value.path && active.branch == (value.branch?.let { "refs/heads/$it" } ?: value.head) ->
                msg("trees.current")
            else -> null
        }
        val state = value.unavailable ?: identity ?: if (value.locked) msg("trees.locked").trim() else null
        revision.text = listOfNotNull(state, value.head.take(10)).joinToString("   ")
        revision.foreground = secondary
        revision.icon = when {
            value.unavailable != null -> AllIcons.General.Warning
            value.locked -> AllIcons.Nodes.Locked
            else -> null
        }
        val width = (list.width.takeIf { it > 0 } ?: JBUI.scale(580)) - revision.preferredSize.width - JBUI.scale(42)
        branch.icon = if (value.branch == null) AllIcons.Vcs.CommitNode else AllIcons.Vcs.Branch
        branch.foreground = if (value.unavailable != null) secondary else primary
        branch.text = clipMiddle(name, width - JBUI.scale(20), branch.getFontMetrics(branch.font)::stringWidth)
        pathLabel.foreground = secondary
        pathLabel.text = clipMiddle(path, width, pathLabel.getFontMetrics(pathLabel.font)::stringWidth)
        getAccessibleContext().accessibleName = "$name  $path  ${revision.text}"
        return this
    }
}
