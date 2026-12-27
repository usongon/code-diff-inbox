package dev.codediffinbox.git

import dev.codediffinbox.msg
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.util.HexFormat

private data class Blob(val mode: String, val id: String)

private fun tree(raw: ByteArray): Map<String, Blob> = buildMap {
    for (item in raw.utf8().splitToSequence('\u0000')) {
        if (item.isEmpty()) continue
        val parts = item.substringBefore('\t').split(' ')
        val path = item.substringAfter('\t', "")
        if (parts.size != 3 || !parts[2].isObjectId() || !safeRelative(path) ||
            put(path, Blob(parts[0], parts[2])) != null
        ) throw ReviewError(msg("tree.invalid"))
    }
}

private suspend fun Repository.expand(index: GitIndex): Map<String, IndexEntry> = buildMap {
    for (entry in index.entries) {
        if (entry.mode == "40000" && entry.skip && entry.path.endsWith('/')) {
            for ((name, blob) in tree(git.tree(entry.id))) {
                val path = entry.path + name
                put(path, entry.copy(path = path, mode = blob.mode, id = blob.id))
            }
        } else {
            put(entry.path, entry)
        }
    }
}

private data class Options(
    val fileMode: Boolean,
    val crlf: Boolean,
    val foldCase: Boolean,
    val symlinks: Boolean,
    val globalIgnore: String?,
    val attributes: String?,
)

private fun options(values: Map<String, String>): Options {
    fun enabled(key: String, default: Boolean): Boolean =
        values["core.$key"]?.lowercase()?.let { it !in listOf("false", "no", "0", "off") } ?: default
    return Options(enabled("filemode", !SystemGit.windows), enabled("autocrlf", false),
        enabled("ignorecase", SystemGit.windows), enabled("symlinks", !SystemGit.windows), values["core.excludesfile"],
        values["core.attributesfile"])
}

/**
 * The isolated Git process intentionally has no index. Restore the two boundaries
 * it cannot infer: gitlinks and ignore files present only in a sparse index.
 */
private class Inventory(
    root: java.nio.file.Path,
    private val index: Map<String, IndexEntry>,
    private val foldCase: Boolean,
) {
    private fun key(name: String) = if (foldCase) name.lowercase() else name
    private val tracked = if (foldCase) index.keys.associateBy(::key) else emptyMap()
    private val modules = HashSet<String>()
    private val uncertain = HashSet<String>()
    var withheld = false
        private set

    init {
        for ((path, item) in index) {
            if (item.mode == "160000") modules.add(key(path))
            if (item.skip && path.substringAfterLast('/') == ".gitignore") {
                if (!safeRelative(path)) throw ReviewError(msg("path.invalid"))
                if (!java.nio.file.Files.isRegularFile(root.resolve(path), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    uncertain.add(key(path.substringBeforeLast('/', "")))
                }
            }
        }
    }

    fun parse(raw: ByteArray): Set<String> = buildSet {
        for (name in raw.utf8().splitToSequence('\u0000')) {
            if (name.isEmpty()) continue
            val path = name.removeSuffix("/")
            if (!safeRelative(path)) throw ReviewError(msg("path.invalid"))
            val normalized = key(path)
            val matched = tracked[normalized] ?: path
            if ((modules.isNotEmpty() || uncertain.isNotEmpty()) && matched !in index) {
                var parent = normalized.substringBeforeLast('/', "")
                var excluded = false
                while (true) {
                    if (parent in modules || parent in uncertain) {
                        if (parent in uncertain) withheld = true
                        excluded = true
                        break
                    }
                    if (parent.isEmpty()) break
                    parent = parent.substringBeforeLast('/', "")
                }
                if (excluded) continue
            }
            add(matched)
        }
    }
}

private fun objectId(width: Int, bytes: ByteArray): String {
    val digest = digestFor(width)
    digest.update("blob ${bytes.size}\u0000".toByteArray())
    return HexFormat.of().formatHex(digest.digest(bytes))
}

internal fun sameObject(id: String, bytes: ByteArray) = objectId(id.length / 2, bytes) == id

private fun sameAfterCrLf(id: String, bytes: ByteArray): Boolean {
    if (13 !in bytes || 0 in bytes) return false
    var count = 0
    for (i in 0 until bytes.lastIndex) {
        if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte()) count++
    }
    if (count == 0) return false
    val digest = digestFor(id.length / 2)
    digest.update("blob ${bytes.size - count}\u0000".toByteArray())
    var start = 0
    for (i in 0 until bytes.lastIndex) {
        if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte()) {
            digest.update(bytes, start, i - start)
            start = i + 1
        }
    }
    digest.update(bytes, start, bytes.size - start)
    return HexFormat.of().formatHex(digest.digest()) == id
}

// A stat-clean checkout can differ from its object (ident, LFS, encoding).
// Query attributes only for files that would otherwise be displayed from a blob.
private suspend fun Git.convertedPaths(committed: List<Change>, attributesFile: String?): Set<String> = buildSet {
    val candidates = committed.filter { it.newMode.startsWith("100") }.map { it.path }
    for (batch in candidates.chunked(512)) {
        for ((path, values) in textAttributes(batch, attributesFile)) {
            fun active(key: String) = values[key] != "unspecified" && values[key] != "unset"
            if (active("ident") || active("filter") || active("working-tree-encoding")) add(path)
        }
    }
}

private class Collector(
    val files: WorkspaceFiles,
    val lease: ByteBudget.Lease,
    val prior: Map<String, Entry>,
    val options: Options,
    val width: Int,
    val committed: Map<String, String?>,
    val converted: Set<String>,
) {
    val stamps = HashMap<String, Capture>()
    val unstable = HashSet<String>()
    val links = HashMap<String, String>()
    private val lineEndings = ArrayList<String>()
    val hasPendingLineEndings get() = lineEndings.isNotEmpty()

    // Batch only ambiguous CRLF-only changes. Explicit -text takes precedence
    // over core.autocrlf, including on Windows.
    suspend fun resolveLineEndings(git: Git, entries: MutableMap<String, Entry>) {
        for (paths in lineEndings.chunked(64)) {
            for ((name, attributes) in git.textAttributes(paths, options.attributes)) {
                val text = attributes["text"]?.takeUnless { it == "unspecified" } ?: attributes["crlf"]
                val normalize = when (text) {
                    "unset" -> false
                    "set", "auto", "input" -> true
                    else -> attributes["eol"] in listOf("lf", "crlf") || options.crlf
                }
                if (normalize) entries.remove(name)?.bytes?.let(lease::release)
            }
        }
        lineEndings.clear()
    }

    suspend fun collect(path: String, base: Blob?, index: IndexEntry?, listed: Boolean): Entry? {
        val probe = if (listed || index != null) files.probe(path).also { stamps[path] = it } else Capture(null)
        val stamp = probe.stamp
        val conflict = index != null && index.stage != 0
        val old = base?.mode ?: "000000"
        var note = probe.note
        var failed = probe.failed
        var bytes: ByteArray? = null
        var id: String? = null
        val mode = when {
            failed -> index?.mode ?: "100644"
            stamp == null && index?.skip == true -> {
                id = index.id
                index.mode
            }
            stamp == null -> "000000"
            stamp.link || (!options.symlinks && index?.mode == "120000") -> {
                if (stamp.link && index?.mode == "120000" && stamp.size == index.size &&
                    stamp.modified.to(java.util.concurrent.TimeUnit.NANOSECONDS) == index.mtime
                ) id = index.id
                // On Git for Windows a symlink can be checked out as a plain text placeholder.
                // Hash its bytes for comparison but never interpret them as a path.
                if (!stamp.link && stamp.regular) {
                    val placeholder = files.capture(path, lease, expected = stamp)
                    if (placeholder.note == UNSTABLE) unstable.add(path)
                    note = placeholder.note
                    failed = placeholder.failed
                    placeholder.bytes?.let {
                        id = objectId(width, it)
                        lease.release(it)
                    }
                }
                "120000"
            }
            stamp.directory && index?.mode == "160000" -> {
                id = files.gitlink(path, index.id)
                links[path] = id
                "160000"
            }
            stamp.directory && base != null -> "000000"
            !stamp.regular -> {
                note = msg("file.special")
                "040000"
            }
            else -> {
                val regularMode = when {
                    !options.fileMode -> index?.mode?.takeIf { it == "100755" } ?: "100644"
                    stamp.executable -> "100755"
                    else -> "100644"
                }
                // A staged-only blob can disappear after a reset and garbage collection.
                // Keep a byte snapshot for it. Only committed objects may be loaded lazily.
                val headId = committed.getOrDefault(path, base?.id)
                val immutable = index != null && (index.id == headId || index.id == base?.id)
                if (index != null && immutable && index.mode.startsWith("100") && path !in converted && stamp.matches(index)) {
                    id = index.id
                } else {
                    val data = files.capture(path, lease, prior[path]?.bytes, stamp)
                    if (data.note == UNSTABLE || data.stamp != stamp) unstable.add(path)
                    bytes = data.bytes
                    note = data.note
                    failed = data.failed
                    if (bytes != null) {
                        id = objectId(width, bytes)
                        if (base != null && !conflict && old == regularMode && id != base.id && sameAfterCrLf(base.id, bytes)) {
                            lineEndings.add(path)
                        }
                        if (immutable && id == index.id && !index.intent && !conflict) {
                            lease.release(bytes)
                            bytes = null
                        }
                    }
                }
                regularMode
            }
        }
        if (!conflict && note == null && mode == old && id == base?.id) {
            bytes?.let(lease::release)
            return null
        }
        if (bytes != null && 0 in bytes) {
            // A binary summary only needs the object identity and length.
            note = msg("file.binary.disk", bytes.size)
            lease.release(bytes)
            bytes = null
        }
        val status = when {
            conflict -> Status.CONFLICT
            base == null && index == null -> Status.UNTRACKED
            base == null -> Status.ADDED
            mode == "000000" -> Status.REMOVED
            mode.take(3) != old.take(3) -> Status.TYPE
            else -> Status.MODIFIED
        }
        val change = Change(path, null, status, old, mode, base?.id, id)
        return Entry(change, bytes, note ?: change.summary, failed)
    }
}

// Use Git's rename when the old path actually disappeared. For newly staged
// moves, pair only unambiguous identical blobs. Never hide a recreated old path.
private fun renames(entries: MutableMap<String, Entry>, history: List<Change>, index: Map<String, IndexEntry>) {
    val originals = history.mapNotNull { item -> item.oldPath?.let { item.path to it } }.toMap()
    val removed = entries.values.filter { it.status == Status.REMOVED }.groupBy { it.change.before }
    val added = entries.values.filter { it.status == Status.ADDED }
    fun source(entry: Entry) = index[entry.path]?.takeUnless { it.intent }?.id ?: entry.change.after
    val counts = added.groupingBy(::source).eachCount()
    for (entry in added) {
        if (entry.failed) continue
        val path = entry.path
        val id = source(entry)
        val old = originals[path] ?: id?.takeIf { counts[it] == 1 }?.let { removed[it]?.singleOrNull()?.path }
        val original = entries[old]?.takeIf { it.status == Status.REMOVED && !it.failed } ?: continue
        val change = entry.change.copy(oldPath = old, oldMode = original.change.oldMode,
            before = original.change.before, status = Status.RENAMED)
        entries.remove(old)
        entries[path] = Entry(change, entry.bytes, entry.summary ?: change.summary)
    }
}

private suspend fun Repository.attempt(
    baseRef: String,
    lease: ByteBudget.Lease,
    prior: Map<String, Entry>,
): Snapshot = coroutineScope {
    val valid = async { validate() }
    val config = async { options(git.settings()) }
    val rev = revision(baseRef)
    valid.await()
    val started = Instant.now()
    val width = rev.head.length / 2
    val reader = IndexReader(admin, width)
    val base = async { tree(git.tree(rev.base)) }
    val listing = async { config.await().let { git.inventory(it.globalIgnore, it.foldCase) } }
    val history = async { if (rev.head == rev.base) emptyList() else tracked(rev.base, rev.head) }
    val converted = async { git.convertedPaths(history.await(), config.await().attributes) }
    val index = reader.read()
    val items = expand(index)
    val options = config.await()
    val inventory = Inventory(root, items, options.foldCase)
    val names = inventory.parse(listing.await())
    val original = base.await()
    val committed = history.await()
    val committedIds = committed.associate { it.path to it.after }
    val paths = (original.keys + items.keys + names).sorted()
    val entries = linkedMapOf<String, Entry>()
    val changed = HashSet<String>()
    WorkspaceFiles(root).use { files ->
        val collector = Collector(files, lease, prior, options, width, committedIds, converted.await())
        for (path in paths) {
            ensureActive()
            var item = collector.collect(path, original[path], items[path], path in names)
            if (item?.failed == true && collector.hasPendingLineEndings) {
                collector.resolveLineEndings(git, entries)
                item = collector.collect(path, original[path], items[path], path in names)
            }
            if (item != null) entries[path] = item
        }
        collector.resolveLineEndings(git, entries)
        changed.addAll(collector.unstable)
        val finalNames = inventory.parse(git.inventory(options.globalIgnore, options.foldCase))
        files.nextPass()
        for ((path, probe) in collector.stamps) {
            ensureActive()
            if (files.probe(path) != probe) changed.add(path)
        }
        for ((path, id) in collector.links) {
            if (path !in changed && files.gitlink(path, items.getValue(path).id) != id) changed.add(path)
        }
        changed.addAll(names - finalNames)
        changed.addAll(finalNames - names)
    }
    val moved = !reader.unchanged(index) || head() != rev.head
    checkIdentity()
    if (moved) changed.addAll(entries.keys)
    for (path in changed) {
        val current = entries[path]
        current?.bytes?.let(lease::release)
        val change = current?.change ?: Change(path, null, Status.MODIFIED, "000000", "000000", null, null)
        entries[path] = Entry(change, summary = UNSTABLE, failed = true)
    }
    renames(entries, committed, items)
    val warning = if (moved || changed.isNotEmpty()) msg("snapshot.moved", changed.size) else null
    Snapshot(this@attempt, rev, entries.values.sortedBy { it.path }, started, warning, inventory.withheld)
}

/** The caller retains the lease for the lifetime of the tab. Retry a moving snapshot only once. */
suspend fun Repository.disk(
    baseRef: String,
    lease: ByteBudget.Lease,
    previous: Snapshot? = null,
): Snapshot {
    val prior = previous?.entries?.associateBy { it.path }.orEmpty()
    val first = attempt(baseRef, lease, prior)
    if (first.warning == null) return first
    lease.close()
    return attempt(baseRef, lease, prior)
}
