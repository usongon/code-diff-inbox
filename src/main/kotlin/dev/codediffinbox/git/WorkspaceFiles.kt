package dev.codediffinbox.git

import dev.codediffinbox.msg
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

/** 所有工程、标签和正在刷新的候选快照共享原始字节限额。 */
class ByteBudget(private val maximum: Int = 32 * 1024 * 1024) {
    private val owners = IdentityHashMap<ByteArray, Int>()

    @Volatile
    var used: Int = 0
        private set

    inner class Lease : AutoCloseable {
        private val held = HashSet<ByteArray>()

        fun allocate(size: Int): ByteArray? = synchronized(this@ByteBudget) {
            if (size > maximum - used) return null
            ByteArray(size).also { retain(it) }
        }

        fun retain(bytes: ByteArray): Boolean = synchronized(this@ByteBudget) {
            val count = owners[bytes] ?: 0
            if (count == 0 && bytes.size > maximum - used) return false
            if (held.add(bytes)) {
                if (count == 0) used += bytes.size
                owners[bytes] = count + 1
            }
            true
        }

        fun release(bytes: ByteArray) = synchronized(this@ByteBudget) {
            if (!held.remove(bytes)) return@synchronized
            val remaining = owners.getValue(bytes) - 1
            if (remaining > 0) {
                owners[bytes] = remaining
            } else {
                owners.remove(bytes)
                used -= bytes.size
            }
        }

        override fun close() = synchronized(this@ByteBudget) { held.toList().forEach(::release) }
    }

    companion object {
        val global = ByteBudget()
    }
}

internal data class Stamp(
    val key: Any?,
    val size: Long,
    val modified: FileTime,
    val regular: Boolean,
    val link: Boolean,
    val directory: Boolean,
    val executable: Boolean,
    val changed: FileTime? = null,
    val inode: Int? = null,
) {
    fun matches(index: IndexEntry): Boolean = !index.intent && index.stage == 0 && index.mtime != 0L &&
        regular && index.size == size && index.mtime == modified.to(TimeUnit.NANOSECONDS) &&
        (inode == null || index.inode == inode) &&
        (changed == null || index.ctime == changed.to(TimeUnit.NANOSECONDS))
}

internal data class Capture(
    val stamp: Stamp?,
    val bytes: ByteArray? = null,
    val note: String? = null,
    val failed: Boolean = false,
)

internal val UNSTABLE get() = msg("snapshot.unstable")
internal val QUOTA get() = msg("snapshot.quota")

private val devices = Regex("(?i)(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³]|conin\\$|conout\\$)")

internal fun safeRelative(name: String, windows: Boolean = SystemGit.windows): Boolean =
    name.isNotEmpty() && '\u0000' !in name && name.split('/').none {
        it.isEmpty() || it == "." || it == ".." || it.equals(".git", true) ||
            (windows && (it.any { c -> c.code < 32 || c in "\\:\"*?<>|" } ||
                it.endsWith(' ') || it.endsWith('.') || devices.matches(it.substringBefore('.').trimEnd()) ||
                it.equals("git~1", true)))
    }

/** Resolve only the reviewed worktree's current path. Never fall back to a rename's old name. */
internal suspend fun Repository.sourcePath(entry: Entry): Path {
    if (!entry.hasSource) throw ReviewError(msg("source.unavailable"))
    checkIdentity()
    val stamp = WorkspaceFiles(root, useHandles = false).use { it.probe(entry.path).stamp }
    if (stamp?.regular != true || stamp.link) throw ReviewError(msg("source.unavailable"))
    val file = root.resolve(entry.path)
    if (file.toRealPath() != file || !Files.isReadable(file)) throw ReviewError(msg("source.unavailable"))
    return file
}

/**
 * Inspect a single worktree through public NIO. Use directory-relative handles
 * where available, and revalidate the full parent chain around portable reads.
 * No writable channel, no VFS document, no symlink or junction traversal.
 */
internal class WorkspaceFiles(private val root: Path, useHandles: Boolean = true) : AutoCloseable {
    private val unix = "unix" in root.fileSystem.supportedFileAttributeViews()
    private val handle: SecureDirectoryStream<Path>? = if (useHandles) {
        Files.newDirectoryStream(root).let {
            if (it is SecureDirectoryStream<Path>) it else {
                it.close()
                null
            }
        }
    } else null
    private val parents = HashSet<Path>()

    fun nextPass() = parents.clear()

    private fun resolve(name: String): Path {
        if (!safeRelative(name)) throw ReviewError(msg("path.invalid"))
        return root.resolve(name)
    }

    private fun verifyParent(parent: Path, cache: Boolean) {
        if (cache && parent in parents) return
        var cursor = parent
        val chain = ArrayDeque<Path>()
        while (!cache || cursor !in parents) {
            chain.addFirst(cursor)
            if (cursor == root) break
            cursor = cursor.parent ?: throw IOException()
        }
        for (dir in chain) {
            val attr = Files.readAttributes(dir, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attr.isSymbolicLink || attr.isOther) throw IOException()
            if (!attr.isDirectory) throw NoSuchFileException(dir.toString())
            if (cache) parents.add(dir)
        }
    }

    private fun stat(file: Path): Stamp {
        if (unix) {
            val a = Files.readAttributes(file,
                "unix:ino,dev,ctime,size,lastModifiedTime,isRegularFile,isSymbolicLink,isDirectory,mode", NOFOLLOW_LINKS)
            val ino = a["ino"] as Long
            return Stamp(ino to a["dev"], a["size"] as Long, a["lastModifiedTime"] as FileTime,
                a["isRegularFile"] as Boolean, a["isSymbolicLink"] as Boolean, a["isDirectory"] as Boolean,
                (a["mode"] as Int) and 64 != 0, a["ctime"] as FileTime, ino.toInt())
        }
        val a = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return Stamp(a.fileKey(), a.size(), a.lastModifiedTime(), a.isRegularFile && !a.isOther,
            a.isSymbolicLink || a.isOther, a.isDirectory, a is PosixFileAttributes && OWNER_EXECUTE in a.permissions())
    }

    fun probe(name: String): Capture {
        val file = resolve(name)
        return try {
            verifyParent(file.parent, true)
            Capture(stat(file))
        } catch (_: NoSuchFileException) {
            Capture(null)
        } catch (_: IOException) {
            unreadable()
        }
    }

    /** For an initialized submodule only the checked-out commit is relevant. */
    suspend fun gitlink(name: String, staged: String): String {
        val directory = resolve(name)
        verifyParent(directory, false)
        if (!Files.exists(directory.resolve(".git"), NOFOLLOW_LINKS)) return staged
        val repo = Repository.discover(directory)
        if (repo == null || repo.root != directory) throw ReviewError(msg("repo.changed"))
        return if (repo.branch.isObjectId()) repo.branch else repo.head()
    }

    private fun unreadable() = Capture(null, note = msg("file.access"), failed = true)

    private fun <T> read(file: Path, action: (SeekableByteChannel) -> T): T {
        val options = setOf(READ, NOFOLLOW_LINKS)
        val rootDir = handle
        if (rootDir == null) {
            verifyParent(file.parent, false)
            if (file.toRealPath() != file) throw IOException()
            return Files.newByteChannel(file, options).use { channel ->
                val value = action(channel)
                verifyParent(file.parent, false)
                if (file.toRealPath() != file) throw IOException()
                value
            }
        }
        val name = root.relativize(file)
        var current: SecureDirectoryStream<Path> = rootDir
        try {
            for (i in 0 until name.nameCount - 1) {
                val child = current.newDirectoryStream(name.getName(i), NOFOLLOW_LINKS)
                if (current !== rootDir) current.close()
                current = child
            }
            return current.newByteChannel(name.fileName, options).use(action)
        } finally {
            if (current !== rootDir) current.close()
        }
    }

    fun capture(name: String, lease: ByteBudget.Lease, prior: ByteArray? = null, expected: Stamp? = null): Capture {
        val file = resolve(name)
        val found = probe(name)
        if (found.failed) return found
        val stamp = found.stamp ?: return Capture(null, note = UNSTABLE)
        if (expected != null && stamp != expected) return Capture(stamp, note = UNSTABLE)
        if (stamp.link) return Capture(stamp, note = msg("file.link"))
        if (!stamp.regular) return Capture(stamp, note = msg("file.special"))
        if (stamp.size > FILE_LIMIT) return Capture(stamp, note = msg("file.large", stamp.size))
        var held: ByteArray? = null
        try {
            if (prior != null && prior.size.toLong() == stamp.size &&
                read(file) { sameBytes(it, prior) } && lease.retain(prior)
            ) {
                held = prior
            } else {
                val bytes = lease.allocate(stamp.size.toInt())
                    ?: return Capture(stamp, note = msg("snapshot.skipped", QUOTA, stamp.size), failed = true)
                held = bytes
                val complete = read(file) { channel ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) if (channel.read(buffer) <= 0) return@read false
                    channel.size() == stamp.size
                }
                if (!complete) return Capture(stamp, note = UNSTABLE)
            }
            if (stamp != stat(file)) return Capture(stamp, note = UNSTABLE)
            return Capture(stamp, held).also { held = null }
        } catch (_: NoSuchFileException) {
            return Capture(null, note = UNSTABLE)
        } catch (_: IOException) {
            return unreadable().copy(stamp = stamp)
        } finally {
            held?.let(lease::release)
        }
    }

    private fun sameBytes(channel: SeekableByteChannel, prior: ByteArray): Boolean {
        val buffer = ByteBuffer.allocate(minOf(8192, prior.size))
        var offset = 0
        while (offset < prior.size) {
            buffer.clear()
            val count = channel.read(buffer)
            if (count <= 0 || count > prior.size - offset ||
                !java.util.Arrays.equals(buffer.array(), 0, count, prior, offset, offset + count)
            ) return false
            offset += count
        }
        return channel.size() == prior.size.toLong()
    }

    override fun close() {
        handle?.close()
    }
}
