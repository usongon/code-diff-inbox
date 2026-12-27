package dev.codediffinbox.ui

import dev.codediffinbox.core.Comparison
import dev.codediffinbox.core.Position
import dev.codediffinbox.git.Content
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Snapshot
import dev.codediffinbox.git.Status
import dev.codediffinbox.git.load
import dev.codediffinbox.git.sameObject
import dev.codediffinbox.git.tracked
import dev.codediffinbox.msg
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.math.abs

internal data class Selection(
    val index: Int,
    val content: Content,
    val position: Position? = null,
    val nearest: Boolean = false,
    val notice: String? = null,
    val missing: Boolean = false,
    val unavailable: Boolean = false,
)

/** 刷新时先跟随原文件。对于相对基准均为新增的文件，再查两次 HEAD 之间的改名。 */
internal suspend fun Snapshot.select(
    history: History,
    requested: Int?,
    previous: Snapshot?,
): Selection {
    if (entries.isEmpty()) return Selection(-1, Content.Summary(msg(if (withheld) "snapshot.withheld" else "selection.empty")))
    val current = history.recent.firstOrNull()
    var index = requested ?: current?.let { findFile(it, previous, history.head) } ?: 0
    val missing = index !in entries.indices
    if (missing) index = (current?.index ?: 0).coerceIn(entries.indices)
    val entry = entries[index]
    val content = try {
        load(entry)
    } catch (e: IOException) {
        // An unreadable first file must not hide the rest of a valid manifest.
        // During refresh an existing readable page always wins instead.
        if (previous != null && requested == null) throw e
        val reason = if (e is dev.codediffinbox.git.ReviewError) e.message.orEmpty() else msg("review.denied")
        return Selection(index, Content.Summary(reason), missing = missing, unavailable = true)
    }
    val notice = if (missing) msg("selection.missing") else null
    val mark = if (!missing && requested == null) current else history.recent.firstOrNull { it.path == entry.path }
    if (content !is Content.Text || mark?.position == null) return Selection(index, content, notice = notice, missing = missing)
    val located = relocate(content.comparison, mark.position)
    return Selection(
        index, content, located ?: mark.position, located == null,
        notice ?: if (located == null) msg("review.nearby") else null, missing
    )
}

private suspend fun Snapshot.findFile(mark: Bookmark, previous: Snapshot?, oldHead: String): Int {
    val old = previous?.entries?.firstOrNull { it.path == mark.path }
    val same = entries.indexOfFirst { it.path == mark.path }
    if (same >= 0) {
        if (mark.oldPath != null && entries[same].oldPath != mark.oldPath) {
            val moved = entries.indexOfFirst { it.oldPath == mark.oldPath }
            if (moved >= 0) return moved
        }
        if (entries[same].status == Status.REMOVED && old != null && old.status != Status.REMOVED) {
            val known = previous.entries.mapTo(HashSet()) { it.path }
            entries.singleOrNull { it.status == Status.UNTRACKED && it.path !in known && it.sameContents(old) }
                ?.let { return entries.indexOf(it) }
        }
        return same
    }
    val renamed = entries.indexOfFirst { it.oldPath == mark.path }
    if (renamed >= 0) return renamed
    val from = previous?.revision?.head ?: oldHead
    if (from.isNotEmpty() && from != revision.head) {
        val path = trackedBetween(from, mark.path)
        if (path != null) {
            val current = entries.indexOfFirst { it.path == path }
            if (current >= 0) return current
        }
    }
    if (mark.oldPath != null) {
        val renamedAgain = entries.indexOfFirst { it.oldPath == mark.oldPath }
        if (renamedAgain >= 0) return renamedAgain
    }
    if (old != null) {
        val known = previous.entries.mapTo(HashSet()) { it.path }
        val matching = entries.singleOrNull { it.path !in known && it.sameContents(old) }
        if (matching != null) return entries.indexOf(matching)
    }
    return -1
}

private suspend fun Snapshot.trackedBetween(oldHead: String, path: String): String? {
    if (!oldHead.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}"))) return null
    return try {
        repo.tracked(oldHead, revision.head).firstOrNull { it.oldPath == path }?.path
    } catch (_: dev.codediffinbox.git.ReviewError) {
        // 旧提交可能已清理。新快照仍然有效，调用方给出相邻文件提示。
        null
    }
}

private fun Entry.sameContents(old: Entry): Boolean {
    if (bytes != null && old.bytes != null) return bytes.contentEquals(old.bytes)
    if (bytes != null && old.change.after != null) return sameObject(old.change.after, bytes)
    if (old.bytes != null && change.after != null) return sameObject(change.after, old.bytes)
    return change.after != null && change.after == old.change.after
}

internal suspend fun relocate(comparison: Comparison, position: Position): Position? {
    val context = currentCoroutineContext()
    val line = comparison.lines(position.right).locate(position) { context.ensureActive() } ?: return null
    val shift = line - position.line
    val folds = if (shift == 0) position.folds else position.folds.mapNotNull {
        val moved = abs(it) + shift
        if (moved <= 0) null else if (it > 0) moved else -moved
    }
    return position.copy(line = line, folds = folds)
}
