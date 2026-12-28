package dev.codediffinbox.ui

import com.intellij.diff.util.LineCol
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.codediffinbox.core.Lines
import dev.codediffinbox.core.Position
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.FILE_LIMIT
import dev.codediffinbox.git.Repository
import dev.codediffinbox.git.ReviewError
import dev.codediffinbox.git.sourcePath
import dev.codediffinbox.msg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class GoToSourceAction(
    private val entry: () -> Entry?,
    private val open: (Entry) -> Unit,
) : DumbAwareAction(msg("review.open.source"), null, AllIcons.Actions.EditSource) {
    init {
        ActionManager.getInstance().getAction(IdeActions.ACTION_EDIT_SOURCE)?.let(::copyShortcutFrom)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = entry()?.hasSource == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        entry()?.takeIf { it.hasSource }?.let(open)
    }
}

internal data class SourceCaret(val position: Position, val column: Int)

/** Look up the live IDEA document only on an explicit jump. It may already contain unsaved edits. */
internal suspend fun Repository.sourceDescriptor(project: Project, entry: Entry, caret: SourceCaret?): OpenFileDescriptor {
    val file = withContext(Dispatchers.IO) {
        val path = sourcePath(entry)
        val target = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw ReviewError(msg("source.unavailable"))
        if (!FileDocumentManager.getInstance().isFileModified(target)) target.refresh(false, false)
        if (!target.isValid || target.isDirectory || target.toNioPath() != path || target.canonicalFile != target) {
            throw ReviewError(msg("source.unavailable"))
        }
        target
    }
    if (caret == null) return OpenFileDescriptor(project, file)
    val mark = caret.position
    if (file.length > FILE_LIMIT) return OpenFileDescriptor(project, file, mark.line, caret.column)
    val document = readAction { FileDocumentManager.getInstance().getDocument(file) }
        ?: throw ReviewError(msg("source.unavailable"))
    val text = document.immutableCharSequence
    val matched = if (text.length <= FILE_LIMIT) withContext(Dispatchers.Default) {
        Lines(text.toString()).locate(mark) { ensureActive() }
    } else null
    val line = (matched ?: mark.line).coerceIn(0, document.lineCount - 1)
    return OpenFileDescriptor(project, file, LineCol.toOffset(document, line, caret.column))
}
