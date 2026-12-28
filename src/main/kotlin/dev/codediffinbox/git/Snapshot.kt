package dev.codediffinbox.git

import dev.codediffinbox.core.Comparison
import dev.codediffinbox.core.Lines
import dev.codediffinbox.msg
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Instant
import java.util.HexFormat

const val FILE_LIMIT = 2 * 1024 * 1024

enum class Status(private val key: String) {
    ADDED("status.added"), REMOVED("status.removed"), MODIFIED("status.modified"), RENAMED("status.renamed"),
    TYPE("status.type"), CONFLICT("status.conflict"), UNTRACKED("status.untracked");

    val label get() = msg(key)
}

internal data class Change(
    val path: String,
    val oldPath: String?,
    val status: Status,
    val oldMode: String,
    val newMode: String,
    val before: String?,
    val after: String?,
) {
    val summary: String?
        get() = when {
            oldMode == "160000" || newMode == "160000" ->
                msg("file.submodule", before?.take(10) ?: msg("file.none"), after?.take(10) ?: msg("file.working"))

            oldMode == "120000" || newMode == "120000" -> msg("file.link")
            else -> null
        }
}

class Entry internal constructor(
    internal val change: Change,
    internal val bytes: ByteArray? = null,
    val summary: String? = change.summary,
    val failed: Boolean = false,
) {
    // Computed off the EDT when assembling a snapshot. A changed side, path,
    // conflict state or file mode requires a new explicit review.
    internal val reviewKey: String? = if (failed || (change.after == null && change.newMode != "000000")) null else {
        val identity = listOf(change.path, change.oldPath.orEmpty(), change.status.name, change.oldMode,
            change.newMode, change.before.orEmpty(), change.after.orEmpty()).joinToString("\u0000")
        HexFormat.of().formatHex(digestFor(32).digest(identity.toByteArray()), 0, 16)
    }
    val path get() = change.path
    val oldPath get() = change.oldPath
    val status get() = change.status
    internal val hasSource get() = change.newMode.startsWith("100")
    val modeChange
        get() = if (change.oldMode != "000000" && change.newMode != "000000" &&
            change.oldMode != change.newMode
        ) "${change.oldMode} → ${change.newMode}" else null
}

data class Snapshot(
    val repo: Repository,
    val revision: Revision,
    val entries: List<Entry>,
    val time: Instant = Instant.now(),
    val warning: String? = null,
    val withheld: Boolean = false,
) {
    val failedCount = entries.count { it.failed }
    val unverifiableCount = entries.count { it.reviewKey == null }

    /** Refresh must not silently discard readable files from the previous page. */
    internal fun checkRefresh(previous: Snapshot) {
        if (warning != null) throw ReviewError(warning)
        if (withheld && !previous.withheld) throw ReviewError(msg("snapshot.withheld"))
        if (failedCount == 0) return
        val unavailable = previous.entries.filter { it.failed }.mapTo(HashSet()) { it.path }
        val failure = entries.firstOrNull { it.failed && it.path !in unavailable } ?: return
        throw ReviewError(msg("snapshot.failed", failedCount, failure.summary.orEmpty()))
    }
}

sealed interface Content {
    data class Text(val comparison: Comparison) : Content
    data class Summary(val message: String) : Content
}

internal suspend fun Repository.tracked(base: String, target: String): List<Change> =
    parseChanges(git.diff(base, target).utf8())

internal fun parseChanges(raw: String): List<Change> {
    if (raw.isEmpty()) return emptyList()
    val tokens = raw.splitToSequence('\u0000').iterator()
    val changes = ArrayList<Change>()
    fun next() = if (tokens.hasNext()) tokens.next() else throw ReviewError(msg("diff.incomplete"))
    while (tokens.hasNext()) {
        val header = next()
        if (header.isEmpty() && !tokens.hasNext()) break
        val h = header.removePrefix(":").split(' ')
        if (!header.startsWith(':') || h.size != 5 || !h[2].isObjectId() || !h[3].isObjectId()) {
            throw ReviewError(msg("diff.invalid"))
        }
        val status = when (h[4].firstOrNull()) {
            'A' -> Status.ADDED
            'D' -> Status.REMOVED
            'M' -> Status.MODIFIED
            'R' -> Status.RENAMED
            'T' -> Status.TYPE
            'U' -> Status.CONFLICT
            else -> throw ReviewError(msg("diff.status"))
        }
        val old = if (status == Status.RENAMED) next() else null
        val path = next()
        if (path.isEmpty()) throw ReviewError(msg("diff.path"))
        changes.add(
            Change(
                path, old, status, h[0], h[1],
                h[2].takeUnless { it.all { c -> c == '0' } }, h[3].takeUnless { it.all { c -> c == '0' } })
        )
    }
    return changes
}

suspend fun Repository.committed(baseRef: String, saved: Revision? = null): Snapshot = coroutineScope {
    val validated = async { validate() }
    val rev = saved ?: revision(baseRef)
    validated.await()
    checkIdentity()
    if (!rev.base.isObjectId() || !rev.head.isObjectId()) throw ReviewError(msg("revision.invalid"))
    val entries = try {
        tracked(rev.base, rev.head).map { Entry(it) }
    } catch (e: ReviewError) {
        if (saved != null) throw ReviewError(msg("revision.missing"), e)
        throw e
    }
    Snapshot(this@committed, rev, entries)
}

/** 查询大小后再取正文。不会因打开一个大对象而把完整内容传入 IDE。 */
suspend fun Snapshot.load(entry: Entry): Content {
    entry.summary?.let { return Content.Summary(it) }
    val change = entry.change
    val ids = listOfNotNull(change.before, change.after.takeIf { entry.bytes == null }).distinct()
    val objects = HashMap<String, ByteArray>()
    if (ids.isNotEmpty()) {
        require(ids.all { it.isObjectId() })
        val checks = repo.git.objects(ids, checkOnly = true).utf8()
            .lineSequence().filter { it.isNotEmpty() }.toList()
        for ((i, id) in ids.withIndex()) {
            val size = checks.getOrNull(i)?.takeIf { it.startsWith("$id blob ") }
                ?.substringAfterLast(' ')?.toLongOrNull()
                ?: throw ReviewError(msg("object.missing", id.take(10)))
            if (size > FILE_LIMIT) return Content.Summary(msg("file.large", size))
            if (size < 0) throw ReviewError(msg("object.length"))
        }
        val data = repo.git.objects(ids, checkOnly = false)
        val stream = ByteArrayInputStream(data)
        for ((i, id) in ids.withIndex()) {
            val header = checks[i] + "\n"
            if (stream.readNBytes(header.length).utf8() != header) throw ReviewError(msg("object.changed"))
            val size = checks[i].substringAfterLast(' ').toInt()
            val bytes = stream.readNBytes(size)
            if (bytes.size != size || stream.read() != 10) throw ReviewError(msg("object.incomplete"))
            objects[id] = bytes
        }
    }
    val before = change.before?.let { objects.getValue(it) } ?: byteArrayOf()
    val after = entry.bytes ?: change.after?.let { objects.getValue(it) } ?: byteArrayOf()
    if (before.contains(0) || after.contains(0)) {
        return Content.Summary(msg("file.binary", before.size, after.size))
    }
    if (before.isEmpty() && after.isEmpty()) return Content.Summary(msg("file.empty"))
    return try {
        val left = decode(before)
        val right = decode(after)
        if (left == right && !before.contentEquals(after)) {
            Content.Summary(msg("file.eol", before.size, after.size))
        } else {
            Content.Text(Comparison(Lines(left), Lines(right)))
        }
    } catch (_: CharacterCodingException) {
        Content.Summary(msg("file.encoding", before.size, after.size))
    }
}

private fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
    .toString().removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
