package dev.codediffinbox.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.codediffinbox.core.Position
import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.Content
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.ReviewError
import dev.codediffinbox.git.Snapshot
import dev.codediffinbox.git.baseName
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.disk
import dev.codediffinbox.msg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Point
import java.beans.PropertyChangeListener
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import kotlin.math.abs

class ReviewEditor(private val project: Project, private val file: ReviewFile) : UserDataHolderBase(), FileEditor {
    private val session = file.session
    private val service = project.service<ReviewService>()
    private val store = service<ProgressStore>()
    private val root = JPanel(BorderLayout())
    private var history = store.history(session)
    private val reviewed = ReviewedFiles(history.reviewed)
    private val tree = ChangeTree(store, reviewed, ::openSource) { index, focus -> select(index, focus = focus) }
    private val content = JPanel(BorderLayout())
    private var restoredRevision = false
    private var pauseHistory = false
    private var capture: Any? = null
    private var refreshError: String? = null
    private var baseNotice: String? = null
    private val details = label()
    private val notice = label()
    private val number = label()
    private val clearFilter = ActionLink(msg("files.clear")).apply {
        isVisible = false
        addActionListener { tree.clearFilter() }
    }
    private val splitter = OnePixelSplitter(false, 0.30f, 0.14f, 0.60f)
    private var lease: ByteBudget.Lease? = null
    private var snapshot: Snapshot? = null
    private var selection: Selection? = null
    private var split = history.split
    private var wrapLines: Boolean? = null
    private var diff: NativeDiff? = null
    private var viewport: Viewport? = null
    private var fileJob: Job? = null
    private var reloadJob: Job? = null
    private var sourceJob: Job? = null
    private var pendingFile: Int? = null
    private var disposed = false
    private val sourceAction = GoToSourceAction({ currentEntry()?.takeIf { pendingFile == null } }, ::openSource)
    private val diffToolbar = fileToolbar()
    private val filesToggle = createFilesToggle()
    private val comparison = createHeader()
    private val header = JPanel(BorderLayout()).apply { add(comparison, BorderLayout.CENTER) }
    private val controls = fileHeader()
    private var showFiles = true
    private var emptyAction: JComponent? = null

    init {
        tree.onFilter = ::updateCounter
        details.installPathMenu(::openSource) { currentEntry() }
        store.observe(session, this) { changes ->
            if (changes == null) {
                pauseHistory = true
                history = History(session.id)
                reviewed.clear()
            } else {
                reviewed.replace(changes, snapshot?.entries.orEmpty())
            }
            tree.marksChanged()
        }
        splitter.firstComponent = tree
        splitter.secondComponent = JPanel(BorderLayout()).apply {
            add(controls, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
        }
        root.add(header, BorderLayout.NORTH)
        root.add(splitter, BorderLayout.CENTER)
        notice.border = JBUI.Borders.empty(5, 10)
        root.add(notice, BorderLayout.SOUTH)
        setHasFiles(false)
        reload(false)
    }

    private fun label() = JBLabel().apply { putClientProperty("html.disable", true) }

    private fun createHeader(): ComparisonHeader {
        val group = DefaultActionGroup()
        group.button(msg("review.worktree"), AllIcons.Vcs.Branch) { worktrees() }
        group.addSeparator()
        group.button(msg("review.refresh"), AllIcons.Actions.Refresh) { reload(true) }
        group.button(msg("review.settings"), AllIcons.General.Settings) { settings() }
        return ComparisonHeader(file, toolbar("Header", group).component,
            { mode -> service.invoke(mode, file) }, { reload(true) }, ::settings, ::togglePending)
    }

    internal fun updateComparisonNotice() {
        if (disposed) return
        val page = snapshot ?: return
        val head = page.revision.head
        val listed = file.listedHead
        val text = when {
            refreshError != null -> refreshError
            listed != null && listed != head -> msg("review.listed", head.take(10), listed.take(10))
            page.warning != null -> page.warning
            page.withheld && page.entries.isNotEmpty() -> msg("snapshot.withheld")
            page.failedCount > 0 -> msg("snapshot.partial", page.failedCount)
            restoredRevision -> msg("review.restored")
            else -> null
        }
        comparison.message(listOfNotNull(text, baseNotice).joinToString("  ·  "), refreshError != null)
    }

    private fun currentEntry() = snapshot?.entries?.getOrNull(selection?.index ?: -1)

    private fun openSource(entry: Entry) {
        if (disposed) return
        val caret = if (entry === currentEntry()) diff?.sourceCaret() else null
        sourceJob?.cancel()
        sourceJob = service.scope.launch(Dispatchers.EDT) {
            try {
                val target = session.repo.sourceDescriptor(project, entry, caret)
                ensureActive()
                if (disposed || !root.isShowing) return@launch
                if (!target.canNavigateToSource() || !target.navigateInEditor(project, true)) {
                    status(msg("source.unavailable"))
                }
            } catch (e: IOException) {
                ensureActive()
                if (!disposed) status(if (e is ReviewError) e.message.orEmpty() else msg("source.unavailable"))
            }
        }
    }

    private fun fileToolbar(): ActionToolbar {
        val group = DefaultActionGroup()
        group.add(object : DumbAwareToggleAction(msg("review.mark"), msg("review.mark.help"), AllIcons.Actions.Checked) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = currentEntry()?.let { it in reviewed } == true
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (state != isSelected(e)) toggleReviewed()
            }

            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = canMark()
                e.presentation.text = msg(if (isSelected(e)) "review.unmark" else "review.mark")
            }
        })
        group.add(sourceAction)
        group.addSeparator()
        group.button(msg("review.previous.file"), AllIcons.Actions.Back) { step(-1) }
        group.button(msg("review.next.file"), AllIcons.Actions.Forward) { step(1) }
        group.addSeparator()
        group.button(
            msg("review.previous.diff"),
            AllIcons.Actions.PreviousOccurence,
            IdeActions.ACTION_PREVIOUS_DIFF
        ) { difference(-1) }
        group.button(msg("review.next.diff"), AllIcons.Actions.NextOccurence, IdeActions.ACTION_NEXT_DIFF) { difference(1) }
        group.addSeparator()
        group.button(msg("review.expand"), AllIcons.Actions.Expandall, textOnly = true) { diff?.expandAll(true) }
        group.button(msg("review.collapse"), AllIcons.Actions.Collapseall, textOnly = true) { diff?.expandAll(false) }
        group.button(msg("review.find"), AllIcons.Actions.Find, textOnly = true) {
            val editor = diff?.current ?: return@button
            editor.contentComponent.requestFocusInWindow()
            val manager = ActionManager.getInstance()
            manager.tryToExecute(
                manager.getAction(IdeActions.ACTION_FIND), null,
                editor.contentComponent, "CodeDiffInbox.Find", true
            )
        }
        group.addSeparator()
        group.add(object : DumbAwareToggleAction(msg("review.wrap"), msg("review.wrap.help"), AllIcons.Actions.ToggleSoftWrap) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = diff?.current?.settings?.isUseSoftWraps == true
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                wrapLines = state
                viewport?.setSoftWraps(state)
            }

            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = diff?.readable == true && pendingFile == null
            }
        })
        group.add(object : DumbAwareToggleAction(msg("review.split"), msg("review.layout"), AllIcons.Actions.SplitVertically) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = split
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (split != state) toggleLayout()
            }

            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = diff?.ready == true
                e.presentation.text = if (split) msg("review.unified") else msg("review.split")
            }
        })
        return toolbar("Diff", group)
    }

    internal fun canMark() = pendingFile == null && diff?.readable != false &&
        selection?.unavailable != true && currentEntry()?.reviewKey != null

    private fun togglePending() {
        tree.togglePending()
        val index = selection?.index ?: return
        if (tree.onlyPending && tree.ordinal(index) == 0) tree.adjacent(index, 1)?.let { select(it) }
    }

    internal fun isMarked() = currentEntry()?.let { it in reviewed } == true

    internal fun toggleReviewed() {
        if (!canMark()) return
        val entry = currentEntry() ?: return
        val mark = viewport?.flush() ?: selection?.position
        if (!store.setReviewed(session, entry, entry !in reviewed)) {
            status(msg("review.mark.limit", ReviewedFiles.LIMIT))
            return
        }
        pauseHistory = false
        remember(mark)
        if (tree.onlyPending && entry in reviewed) {
            val next = tree.adjacent(selection?.index ?: return, 1)
            if (next != null) select(next)
        }
    }

    private fun createFilesToggle(): JComponent {
        val action = object : DumbAwareAction(msg("review.hide"), null, HIDE_FILES) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.text = if (tree.isVisible) msg("review.hide") else msg("review.show")
                e.presentation.icon = if (tree.isVisible) HIDE_FILES else SHOW_FILES
            }

            override fun actionPerformed(e: AnActionEvent) {
                // 只切换分隔栏左侧的可见性。保留分隔比例、树模型和同一个 Diff 实例。
                viewport?.flush()
                showFiles = !showFiles
                tree.isVisible = showFiles
                splitter.revalidate()
                splitter.repaint()
                update(e)
            }
        }
        return toolbar("FilesVisibility", DefaultActionGroup(action)).component
    }

    private fun fileHeader(): JComponent {
        val identity = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(JPanel(BorderLayout(JBUI.scale(5), 0)).apply {
                add(filesToggle, BorderLayout.WEST)
                add(number, BorderLayout.CENTER)
                add(clearFilter, BorderLayout.EAST)
            }, BorderLayout.WEST)
            add(details, BorderLayout.CENTER)
        }
        return AdaptiveRow(identity, diffToolbar.component, 308).apply {
            border = JBUI.Borders.empty(3, 3, 3, 5)
        }
    }

    private fun toolbar(place: String, group: DefaultActionGroup): ActionToolbar {
        val toolbar = ActionManager.getInstance().createActionToolbar("CodeDiffInbox.$place", group, true)
        toolbar.setTargetComponent(root)
        return toolbar
    }

    private fun DefaultActionGroup.button(
        text: String, icon: Icon, shortcut: String? = null, textOnly: Boolean = false, perform: () -> Unit,
    ) {
        val action = object : DumbAwareAction(text, text, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                if (textOnly) e.presentation.isEnabled = diff?.readable == true
                if (shortcut != null) e.presentation.isEnabled = pendingFile == null && diff?.ready != false
            }

            override fun actionPerformed(e: AnActionEvent) = perform()
        }
        if (shortcut != null) ActionManager.getInstance().getAction(shortcut)?.let {
            action.registerCustomShortcutSet(it.shortcutSet, root, this@ReviewEditor)
        }
        add(action)
    }

    private fun worktrees() = service.invoke(null, file)
    private fun settings() {
        val before = baseName(store.state.base)
        ShowSettingsUtil.getInstance().showSettingsDialog(project, ReviewSettings::class.java)
        val after = baseName(store.state.base)
        if (!disposed && before != after && after != baseName(session.base)) {
            service.invoke(session.mode, file, replaceFailed = snapshot == null)
        }
    }

    private enum class Landing { RESTORE, FIRST, LAST }

    private fun select(index: Int, landing: Landing = Landing.RESTORE, focus: Boolean = false) {
        val page = snapshot ?: return
        if (selection?.index == index && fileJob?.isActive != true && diff?.ready != false) {
            if (focus) diff?.current?.contentComponent?.requestFocusInWindow()
            return
        }
        fileJob?.cancel()
        sourceJob?.cancel()
        viewport?.flush()
        pauseHistory = false
        val anchor = history
        pendingFile = index
        status(msg("review.reading"))
        fileJob = service.scope.launch(Dispatchers.EDT) {
            try {
                val result = withContext(Dispatchers.IO) { page.select(anchor, index, page) }
                ensureActive()
                if (disposed || snapshot !== page) return@launch
                pendingFile = null
                present(page, result, landing, focus)
                if (reloadJob?.isActive == true) status(msg("review.refreshing"))
            } catch (e: IOException) {
                ensureActive()
                if (!disposed && snapshot === page) showFailure(e)
            } finally {
                if (coroutineContext[Job] === fileJob && pendingFile != null) {
                    pendingFile = null
                    if (!disposed) diffToolbar.updateActionsAsync()
                }
            }
        }
    }

    private suspend fun chooseBase(): ReviewBase {
        service.awaitUpdate()
        if (!store.state.checkRemote || !TrustedProjects.isProjectTrusted(project)) return ReviewBase(session.base)
        val prompt = BaseCheck()
        val holder = if (snapshot == null) content else header
        if (holder === content) holder.removeAll()
        holder.add(prompt, if (holder === content) BorderLayout.CENTER else BorderLayout.SOUTH)
        holder.revalidate()
        try {
            return prompt.choose(session) { service.updateProject(file, root) }
        } finally {
            holder.remove(prompt)
            holder.revalidate()
            holder.repaint()
        }
    }

    private fun reload(latest: Boolean) {
        val previous = snapshot
        if (latest && previous == null && baseName(store.state.base) != baseName(session.base)) {
            service.invoke(session.mode, file, replaceFailed = true)
            return
        }
        if (latest) {
            refreshError = null
            updateComparisonNotice()
        }
        val ticket = store.startCapture(session)
        val prior = reloadJob
        prior?.cancel()
        viewport?.flush()
        status("")
        reloadJob = service.scope.launch(Dispatchers.EDT) {
            val nextLease = if (session.mode == Mode.DISK) ByteBudget.global.Lease() else null
            var adopted = false
            try {
                prior?.join()
                val base = chooseBase()
                ensureActive()
                if (previous == null) {
                    content.removeAll()
                    content.add(JBLabel(msg("review.loading"), SwingConstants.CENTER))
                    updateContent()
                } else status(msg("review.refreshing"))
                val fixed = if (!latest && !base.fresh && session.mode == Mode.COMMITTED) history.revision() else null
                val page = withContext(Dispatchers.IO) {
                    val repo = session.repo
                    repo.checkIdentity()
                    if (nextLease == null) repo.committed(base.ref, fixed)
                    else repo.disk(base.ref, nextLease, previous)
                }
                ensureActive()
                if (previous != null) page.checkRefresh(previous)
                val result = resolveSelection(page, previous)
                ensureActive()
                if (disposed) return@launch
                capture = ticket
                reviewed.replace(store.applySnapshot(session, page, ticket), page.entries)
                restoredRevision = fixed != null
                baseNotice = base.notice
                refreshError = null
                if (latest || base.fresh) file.listedHead = null
                present(page, result)
                lease?.close()
                lease = nextLease
                adopted = true
            } catch (e: IOException) {
                ensureActive()
                if (!disposed) showFailure(e, refreshing = true)
            } finally {
                if (!adopted) nextLease?.close()
            }
        }
    }

    // A refresh owns its snapshot independently of file navigation. If a file is
    // selected during I/O, locate that file in the new page before replacing it.
    private suspend fun resolveSelection(page: Snapshot, previous: Snapshot?): Selection {
        while (true) {
            val navigation = fileJob
            navigation?.join()
            if (navigation !== fileJob) continue
            val visibleMark = viewport?.flush()
            val current = currentEntry()
            val index = selection?.index
            val anchor = if (current != null && index != null && history.recent.isEmpty()) {
                history.copy(recent = listOf(Bookmark(current.path, current.oldPath, index, visibleMark)))
            } else history
            val selected = withContext(Dispatchers.IO) { page.select(anchor, null, previous) }
            if (navigation !== fileJob) continue
            val text = selected.content
            if (previous == null || text !is Content.Text || selected.missing) return selected
            val mark = viewport?.flush() ?: return selected
            if (mark == anchor.recent.firstOrNull()?.position) return selected
            val moved = withContext(Dispatchers.Default) { relocate(text.comparison, mark) }
            if (navigation !== fileJob) continue
            if (mark != viewport?.flush()) throw ReviewError(msg("review.scrolling"))
            return selected.copy(position = moved ?: mark, nearest = moved == null,
                notice = if (moved == null) msg("review.nearby") else null)
        }
    }

    private fun showFailure(error: IOException, refreshing: Boolean = false) {
        val reason = if (error is ReviewError) error.message.orEmpty() else msg("review.denied")
        if (snapshot == null) {
            content.removeAll()
            content.add(message(reason, true))
            updateContent()
            status("")
        } else if (refreshing) {
            refreshError = msg("review.kept", reason)
            updateComparisonNotice()
            if (fileJob?.isActive != true) status("")
        } else {
            tree.select(selection?.index ?: -1)
            status(msg("review.kept", reason))
        }
    }

    private fun present(
        page: Snapshot,
        selected: Selection,
        landing: Landing = Landing.RESTORE,
        focus: Boolean = false,
    ) {
        val entry = page.entries.getOrNull(selected.index)
        val revision = page.revision
        val from = revision.base.take(10)
        val time = TIME.format(page.time)
        val to = if (session.mode == Mode.DISK) "$time  ·  HEAD ${revision.head.take(10)}" else revision.head.take(10)
        val base = revision.baseRef.removePrefix("refs/remotes/").removePrefix("refs/heads/") +
                if (revision.fallback) msg("review.fallback") else ""
        val data = selected.content
        val next = if (entry != null && data is Content.Text) {
            NativeDiff(project, entry.path, data.comparison, msg("review.ancestor", from), to, split)
        } else null
        viewport?.flush()
        diff?.let(Disposer::dispose)
        viewport = null
        content.removeAll()
        val adopting = snapshot !== page
        snapshot = page
        selection = selected
        diff = next
        comparison.display(page, base, time)
        updateComparisonNotice()
        setHasFiles(entry != null)
        tree.setEntries(page.entries, selected.index)
        updateCounter()
        val path = entry?.path?.trimEnd('/')
        details.text = if (path == null) msg("review.none") else listOfNotNull(
            tree.hint(selected.index)?.let { visible(it) }, visible(path.substringAfterLast('/')),
            entry.status.label, entry.modeChange
        ).joinToString("  ·  ")
        details.toolTipText = entry?.let {
            val full = listOfNotNull(it.oldPath, it.path).joinToString(" → ") { name -> visible(name) }
            "${it.status.label}  $full"
        }
        status(selected.notice.orEmpty())
        remember(selected.position, adopting)
        if (next == null) {
            content.add(message((data as Content.Summary).message, entry == null))
            diffToolbar.updateActionsAsync()
        } else {
            val tracker = Viewport(next, onInteraction = { pauseHistory = false }) { mark ->
                if (diff === next) remember(mark)
            }
            viewport = tracker
            content.add(next.component)
            next.start(sourceAction) {
                diffToolbar.updateActionsAsync()
                val mark = selected.position
                wrapLines?.let { enabled -> next.editors.forEach { it.settings.isUseSoftWraps = enabled } }
                tracker.start(mark)
                if (focus && root.isShowing) next.current.contentComponent.requestFocusInWindow()
                if (landing != Landing.RESTORE || selected.nearest) {
                    val right = if (landing == Landing.RESTORE) mark?.right ?: true else next.current === next.editors.last()
                    val target = next.display(right, mark?.line ?: 0)
                    val changes = next.changes(right).map { it.first }
                    val line = when (landing) {
                        Landing.LAST -> changes.lastOrNull()
                        Landing.FIRST -> changes.firstOrNull()
                        Landing.RESTORE -> changes.minByOrNull { abs(it - target) }
                    }
                    tracker.scrollToRow(next.editor(right), line ?: target, moveCaret = landing != Landing.RESTORE)
                }
            }
        }
        updateContent()
    }

    private fun updateCounter() {
        val index = selection?.index ?: -1
        val ordinal = tree.ordinal(index)
        number.text = when {
            index < 0 -> ""
            ordinal > 0 -> "$ordinal / ${tree.resultCount}"
            tree.resultCount == 0 && reviewed.size == snapshot?.entries?.size -> msg("files.done")
            tree.resultCount == 0 -> msg("files.no.match")
            else -> msg("files.outside", tree.resultCount)
        }
        comparison.progress(reviewed.size, snapshot?.entries?.size ?: 0, tree.onlyPending, snapshot?.unverifiableCount ?: 0)
        number.toolTipText = msg("files.total", snapshot?.entries?.size ?: 0)
        clearFilter.isVisible = tree.isFiltered
        clearFilter.toolTipText = msg("files.reset", snapshot?.entries?.size ?: 0)
        diffToolbar.updateActionsAsync()
    }

    private fun setHasFiles(available: Boolean) {
        tree.isVisible = available && showFiles
        controls.isVisible = available
        emptyAction = null
        splitter.revalidate()
    }

    private fun message(text: String, actions: Boolean): JComponent {
        val panel = JPanel(java.awt.GridBagLayout()).apply { border = JBUI.Borders.empty(12) }
        val constraints = java.awt.GridBagConstraints().apply {
            gridx = 0
            weightx = 1.0
            anchor = java.awt.GridBagConstraints.CENTER
            insets = JBUI.insets(5, 0)
        }
        fun row(component: JComponent) = panel.add(component, constraints)
        val empty = snapshot != null && actions && snapshot?.withheld != true
        if (actions) {
            row(JBLabel(if (empty) LOGO else AllIcons.General.Warning))
            if (!empty) row(label().apply { this.text = msg("review.load.failed") })
        }
        val reason = label().apply {
            this.text = text
            toolTipText = text
            horizontalAlignment = SwingConstants.CENTER
            minimumSize = java.awt.Dimension(10, preferredSize.height)
        }
        row(reason)
        if (!actions) {
            if (currentEntry()?.reviewKey == null || selection?.unavailable == true) {
                row(JBLabel(msg("review.cannot.mark")))
            }
            return panel
        }
        val offerDisk = empty && session.mode == Mode.COMMITTED
        val primary = when {
            offerDisk -> JButton(msg("review.open.disk")).apply {
                addActionListener { service.invoke(Mode.DISK, file) }
            }
            empty -> JButton(msg("review.choose")).apply { addActionListener { worktrees() } }
            else -> JButton(msg("review.base")).apply { addActionListener { settings() } }
        }
        emptyAction = primary
        row(primary)
        if (!empty) row(ActionLink(msg("review.retry")).apply { addActionListener { reload(true) } })
        if (!empty || offerDisk) row(ActionLink(msg("review.choose")).apply { addActionListener { worktrees() } })
        if (empty) row(ActionLink(msg("review.base")).apply { addActionListener { settings() } })
        return panel
    }

    private fun updateContent() {
        content.revalidate()
        content.repaint()
    }

    private fun status(text: String) {
        notice.text = text
        notice.toolTipText = text
        notice.isVisible = text.isNotEmpty()
    }

    private fun remember(position: Position?, adopting: Boolean = false) {
        if (pauseHistory) return
        val publishing = capture?.let { store.isCurrent(session, it) } == true
        if (adopting && !publishing) return
        val page = snapshot ?: return
        val index = selection?.index ?: return
        val entry = page.entries.getOrNull(index)
        val bookmark = entry?.let {
            val saved = position ?: history.recent.firstOrNull { item -> item.path == it.path }?.position
            Bookmark(it.path, it.oldPath, index, saved)
        }
        history = store.remember(session, page.revision, split, bookmark, history, adopting)
    }

    private fun toggleLayout() {
        val page = snapshot ?: return
        val selected = selection ?: return
        if (diff?.ready != true) return
        if (fileJob?.isActive == true) return
        val mark = viewport?.flush() ?: selected.position
        split = !split
        present(page, selected.copy(position = mark, nearest = false, notice = null))
        if (reloadJob?.isActive == true) status(msg("review.refreshing"))
    }

    private fun step(delta: Int, landing: Landing = Landing.RESTORE, focus: Boolean = false) {
        val current = pendingFile ?: selection?.index ?: return
        val target = tree.adjacent(current, delta)
        if (target != null) select(target, landing, focus)
        else status(when {
            tree.isFiltered && tree.resultCount == 0 -> msg("files.empty")
            tree.isFiltered -> msg(if (delta > 0) "files.last" else "files.first")
            else -> msg(if (delta > 0) "review.last" else "review.first")
        })
    }

    private fun difference(delta: Int) {
        if (fileJob?.isActive == true) return
        val view = diff
        val landing = if (delta < 0) Landing.LAST else Landing.FIRST
        if (view == null) return step(delta, landing)
        if (!view.ready) return
        val editor = view.current
        val area = editor.scrollingModel.visibleArea
        val top = editor.xyToLogicalPosition(Point(0, area.y)).line
        val bottom = editor.xyToLogicalPosition(Point(0, area.y + area.height)).line
        val anchor = editor.caretModel.logicalPosition.line.takeIf { it in top..bottom } ?: top
        val changes = view.changes(editor === view.editors.last())
        val block =
            if (delta > 0) changes.firstOrNull { it.first > anchor } else changes.lastOrNull { it.last < anchor }
        if (block == null) return step(delta, landing, editor.contentComponent.isFocusOwner)
        viewport?.scrollToRow(editor, block.first, moveCaret = true)
    }

    override fun getFile() = file
    override fun getComponent() = root
    override fun getPreferredFocusedComponent(): JComponent =
        diff?.current?.contentComponent ?: emptyAction ?: if (tree.isVisible) tree.focusTarget else content

    override fun getName() = "Code Diff Inbox"
    override fun isModified() = false
    override fun isValid() = !disposed && file.isValid
    override fun setState(state: FileEditorState) = Unit
    override fun selectNotify() {
        viewport?.resume()
    }

    override fun deselectNotify() {
        sourceJob?.cancel()
        viewport?.pause()
    }

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = root.addPropertyChangeListener(listener)
    override fun removePropertyChangeListener(listener: PropertyChangeListener) =
        root.removePropertyChangeListener(listener)

    override fun dispose() {
        if (disposed) return
        disposed = true
        fileJob?.cancel()
        reloadJob?.cancel()
        sourceJob?.cancel()
        viewport?.flush()
        diff?.let(Disposer::dispose)
        diff = null
        viewport = null
        selection = null
        snapshot = null
        lease?.close()
        lease = null
        Disposer.dispose(tree)
        content.removeAll()
    }

    private companion object {
        val LOGO = IconLoader.getIcon("/META-INF/pluginIcon.svg", ReviewEditor::class.java)
        val HIDE_FILES = IconLoader.getIcon("/icons/hideFiles.svg", ReviewEditor::class.java)
        val SHOW_FILES = IconLoader.getIcon("/icons/showFiles.svg", ReviewEditor::class.java)
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
