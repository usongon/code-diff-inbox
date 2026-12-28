package dev.codediffinbox.ui

import com.intellij.DynamicBundle
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.Repository
import dev.codediffinbox.git.ReviewError
import dev.codediffinbox.git.Worktree
import dev.codediffinbox.msg
import dev.codediffinbox.useLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JList

class CommittedAction : ReviewAction(Mode.COMMITTED)
class DiskAction : ReviewAction(Mode.DISK)
class WorktreesAction : ReviewAction(null)

/** Assignable in Keymap without adding another permanent Tools menu entry. */
class ToggleReviewedAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    private fun editor(event: AnActionEvent): ReviewEditor? = event.project?.let {
        FileEditorManager.getInstance(it).selectedEditor as? ReviewEditor
    }

    override fun update(e: AnActionEvent) {
        val view = editor(e)
        e.presentation.isVisible = view != null
        e.presentation.isEnabled = view?.canMark() == true
        e.presentation.text = msg(if (view?.isMarked() == true) "action.unmark" else "action.dev.codediffinbox.ToggleReviewed.text")
    }

    override fun actionPerformed(e: AnActionEvent) {
        editor(e)?.toggleReviewed()
    }
}

abstract class ReviewAction(private val mode: Mode?) : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.isDisposed == false
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        useLocale(DynamicBundle.getLocale())
        if (!TrustedProjects.isProjectTrusted(project)) {
            NotificationGroupManager.getInstance().getNotificationGroup("dev.codediffinbox")
                .createNotification(msg("review.untrusted"), NotificationType.WARNING).notify(project)
            return
        }
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem || it is ReviewFile }
            ?: FileEditorManager.getInstance(project).selectedEditor?.file
        project.service<ReviewService>().invoke(mode, file)
    }
}

@Service(Service.Level.PROJECT)
class ReviewService(private val project: Project, val scope: CoroutineScope) : Disposable {
    private val opening = HashSet<String>()
    private var chooser: JBPopup? = null
    private var resolving: Job? = null
    private var updating: Deferred<Boolean>? = null

    // The IDE update belongs to the project. Closing one review must not interrupt it.
    internal suspend fun updateProject(file: ReviewFile, component: JComponent): Boolean {
        val active = updating?.takeIf { it.isActive } ?: scope.async(Dispatchers.EDT) {
            project.updateForReview(file, component)
        }.also { updating = it }
        return active.await()
    }

    internal suspend fun awaitUpdate() {
        updating?.join()
    }

    fun invoke(mode: Mode?, file: VirtualFile?, replaceFailed: Boolean = false) {
        val preferred = when {
            file is ReviewFile -> file.origin
            file?.isInLocalFileSystem == true -> Path.of(file.path)
            else -> null
        }
        navigate {
            if (file is ReviewFile && mode != null) {
                val target = file.session.repo
                val repo = withContext(Dispatchers.IO) { Repository.discover(target.root) }
                if (repo == null || repo.root != target.root || repo.common != target.common) {
                    throw ReviewError(msg("trees.target"))
                }
                if (file.origin != target.root && repo.branch != target.branch) {
                    throw ReviewError(msg("trees.branch"))
                }
                ensureActive()
                val targetFile = open(repo, file.origin, mode)
                if (replaceFailed && targetFile !== file && targetFile != null) {
                    FileEditorManager.getInstance(project).closeFile(file)
                }
                return@navigate
            }
            if (file is ReviewFile) {
                val origin = withContext(Dispatchers.IO) { Repository.discover(file.origin) }
                if (origin == null || origin.root != file.origin || origin.common != file.session.repo.common) {
                    throw ReviewError(msg("trees.target"))
                }
                chooseMode(origin, null, file.session.repo)
                return@navigate
            }
            val roots = repositories(preferred)
            ensureActive()
            when (roots.size) {
                0 -> throw ReviewError(msg("repo.none"))
                1 -> chooseMode(roots.first(), mode)
                else -> {
                    val popup = JBPopupFactory.getInstance().createPopupChooserBuilder(roots)
                        .setTitle(msg("repo.choose"))
                        .setNamerForFiltering { it.root.toString() }
                        .setRenderer(object : ColoredListCellRenderer<Repository>() {
                            override fun customizeCellRenderer(
                                list: JList<out Repository>,
                                value: Repository,
                                index: Int,
                                selected: Boolean,
                                hasFocus: Boolean
                            ) {
                                append(visible(value.root.toString()))
                                append("   ${visible(value.name)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                            }
                        })
                        .setItemChosenCallback { repo -> navigate { chooseMode(repo, mode) } }.createPopup()
                    show(popup)
                }
            }
        }
    }

    private suspend fun repositories(preferred: Path?): List<Repository> = withContext(Dispatchers.IO) {
        if (preferred != null && Files.exists(preferred, NOFOLLOW_LINKS)) {
            Repository.discover(preferred)?.let { return@withContext listOf(it) }
        }
        val roots = readAction {
            val vcs = ProjectLevelVcsManager.getInstance(project).getAllVcsRoots()
                .filter { it.vcs?.name == "Git" }.map { it.path.path }
            val modules =
                ProjectRootManager.getInstance(project).contentRoots.filter { it.isInLocalFileSystem }.map { it.path }
            (vcs + modules + listOfNotNull(project.basePath)).distinct().map { Path.of(it) }
        }
        val found = linkedMapOf<Path, Repository>()
        var firstFailure: IOException? = null
        suspend fun inspect(path: Path) {
            ensureActive()
            try {
                Repository.discover(path)?.let { found[it.root] = it }
            } catch (e: IOException) {
                // A stale sibling must not prevent the user choosing a valid root.
                if (firstFailure == null) firstFailure = e
            }
        }
        for (root in roots) if (Files.isDirectory(root)) inspect(root)
        if (found.isEmpty()) {
            val parent = project.basePath?.let { Path.of(it) }
            if (parent != null && Files.isDirectory(parent)) Files.newDirectoryStream(parent).use { children ->
                for (child in children) {
                    ensureActive()
                    if (Files.exists(child.resolve(".git"), NOFOLLOW_LINKS)) inspect(child)
                }
            }
        }
        if (found.isEmpty()) firstFailure?.let { throw it }
        found.values.sortedBy { it.root }
    }

    private suspend fun chooseMode(repo: Repository, mode: Mode?, active: Repository? = null) {
        if (mode == null) {
            val items = withContext(Dispatchers.IO) { repo.worktrees(includeRoot = active != null && active.root != repo.root) }
            if (items.isEmpty()) throw ReviewError(msg("trees.empty"))
            showTrees(repo, items, active)
        } else {
            open(repo, repo.root, mode)
        }
    }

    private fun showTrees(repo: Repository, items: List<Worktree>, active: Repository?) {
        val last = service<ProgressStore>().lastTree(repo)
        val selected = items.firstOrNull { it.unavailable == null && digest(it.path) == last }
            ?: items.firstOrNull { it.unavailable == null } ?: items.first()
        show(worktreePopup(project, repo, items, selected, active) { item, mode ->
            navigate {
                val target = withContext(Dispatchers.IO) { repo.select(item, allowRoot = true) }
                ensureActive()
                open(target, repo.root, mode, item.head)
                if (target.root != repo.root) service<ProgressStore>().rememberTree(target)
            }
        })
    }

    private fun show(popup: JBPopup) {
        chooser?.takeUnless { it.isDisposed }?.cancel()
        chooser = popup
        popup.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) {
                if (chooser === popup) chooser = null
            }
        })
        popup.showCenteredInCurrentWindow(project)
    }

    override fun dispose() {
        chooser?.takeUnless { it.isDisposed }?.cancel()
        chooser = null
    }

    private fun open(repo: Repository, origin: Path, mode: Mode, listedHead: String? = null): ReviewFile? {
        val session = Session(repo, mode, service<ProgressStore>().state.base)
        val manager = FileEditorManager.getInstance(project)
        if (!opening.add(session.id)) return null
        try {
            val existing = manager.openFiles.filterIsInstance<ReviewFile>().firstOrNull { it.session.id == session.id }
            val file = existing ?: ReviewFile(session, origin)
            if (!listedHead.isNullOrBlank()) {
                file.listedHead = listedHead
                if (existing != null) manager.getEditors(existing).filterIsInstance<ReviewEditor>().forEach {
                    it.updateComparisonNotice()
                }
            }
            if (manager.selectedEditor?.file !== file) OpenFileDescriptor(project, file).navigate(true)
            return file
        } finally {
            opening.remove(session.id)
        }
    }

    private fun navigate(block: suspend CoroutineScope.() -> Unit) {
        resolving?.cancel()
        resolving = task(block)
    }

    private fun task(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(Dispatchers.EDT) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!project.isDisposed) {
                val message = if (e is ReviewError) e.message.orEmpty() else msg("repo.denied")
                NotificationGroupManager.getInstance().getNotificationGroup("dev.codediffinbox")
                    .createNotification(StringUtil.escapeXmlEntities(message), NotificationType.WARNING).notify(project)
            }
        }
    }
}

internal fun visible(value: String): String = value.replace("<html", "‹html", ignoreCase = true)
    .replace("\n", "↵").replace("\r", "␍").replace("\t", "⇥")
