package dev.codediffinbox.git

import dev.codediffinbox.msg
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.BitSet
import java.util.HexFormat

internal data class IndexEntry(
    val path: String,
    val mode: String,
    val id: String,
    val stage: Int,
    val skip: Boolean,
    val intent: Boolean,
    val size: Long,
    val mtime: Long,
    val ctime: Long,
    val inode: Int,
)

internal data class GitIndex(val entries: List<IndexEntry>, val fingerprint: String)

internal fun digestFor(width: Int): MessageDigest =
    MessageDigest.getInstance(if (width == 32) "SHA-256" else "SHA-1")

private const val MAX_BYTES = 64 * 1024 * 1024
private const val MAX_ENTRIES = 250_000
private const val MAX_PATH = 32768

private fun invalid(): Nothing = throw ReviewError(msg("index.invalid"))
private fun verify(condition: Boolean) {
    if (!condition) invalid()
}

/**
 * Read only the documented stat, path and stage fields. Letting Git open a split
 * index would refresh the shared file even under --no-optional-locks.
 * https://git-scm.com/docs/gitformat-index
 */
internal class IndexReader(private val admin: Path, private val width: Int) {
    private data class Body(val entries: List<IndexEntry>, val digest: String, val link: ByteBuffer?)

    suspend fun read(): GitIndex {
        return try {
            val index = file(admin.resolve("index")) ?: return GitIndex(emptyList(), "")
            val link = index.link
            val entries = if (link == null) index.entries else combine(index.entries, link)
            verify(entries.none { it.path.isEmpty() })
            GitIndex(entries, index.digest)
        } catch (_: BufferUnderflowException) {
            invalid()
        }
    }

    suspend fun unchanged(index: GitIndex): Boolean {
        val bytes = bytes(admin.resolve("index")) ?: return index.fingerprint.isEmpty()
        return checksum(bytes) == index.fingerprint
    }

    private fun bytes(path: Path): ByteArray? {
        val attr = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        verify(attr.isRegularFile && !attr.isOther && attr.size() in (12 + width).toLong()..MAX_BYTES.toLong())
        val raw = ByteArray(attr.size().toInt())
        Files.newInputStream(path, NOFOLLOW_LINKS).use {
            verify(it.readNBytes(raw, 0, raw.size) == raw.size && it.read() == -1)
        }
        return raw
    }

    private fun checksum(raw: ByteArray): String {
        val length = raw.size - width
        val hash = digestFor(width)
        hash.update(raw, 0, length)
        val actual = hash.digest()
        val stored = raw.copyOfRange(length, raw.size)
        // index.skipHash writes a zero trailer. Still fingerprint it for the final check.
        verify(stored.contentEquals(actual) || stored.all { it == 0.toByte() })
        return HexFormat.of().formatHex(actual)
    }

    private suspend fun file(path: Path): Body? {
        val raw = bytes(path) ?: return null
        val digest = checksum(raw)
        val buf = ByteBuffer.wrap(raw, 0, raw.size - width)
        verify(buf.int == 0x44495243) // DIRC
        val version = buf.int
        val count = buf.int
        verify(version in 2..4 && count in 0..minOf(MAX_ENTRIES, buf.remaining() / (43 + width)))
        val entries = ArrayList<IndexEntry>(count)
        var previous = byteArrayOf()
        var totalPaths = 0
        val context = currentCoroutineContext()
        repeat(count) {
            if (it % 256 == 0) context.ensureActive()
            val start = buf.position()
            val ctime = buf.timestamp()
            val mtime = buf.timestamp()
            buf.int // device
            val inode = buf.int
            val mode = Integer.toOctalString(buf.int)
            buf.long // uid, gid
            val size = buf.unsigned()
            val id = buf.hex(width)
            val flags = buf.short.toInt() and 0xffff
            val extra = if (flags and 0x4000 == 0) 0 else buf.short.toInt() and 0xffff
            verify(extra and 0x9fff == 0)
            val keep = if (version == 4) previous.size - buf.cutLength() else 0
            verify(keep >= 0)
            val nameStart = buf.position()
            while (buf.get() != 0.toByte()) verify(buf.position() - nameStart <= MAX_PATH)
            val suffix = buf.position() - nameStart - 1
            val length = keep + suffix
            totalPaths += length
            verify(length <= MAX_PATH && totalPaths <= MAX_BYTES && (flags and 4095) == minOf(length, 4095))
            val path = previous.copyOf(length)
            raw.copyInto(path, keep, nameStart, nameStart + suffix)
            previous = path
            if (version < 4) {
                val padding = (start - buf.position()) and 7
                repeat(padding) { verify(buf.get() == 0.toByte()) }
            }
            entries += IndexEntry(path.utf8(), mode, id, (flags ushr 12) and 3,
                extra and 0x4000 != 0, extra and 0x2000 != 0, size, mtime, ctime, inode)
        }
        var link: ByteBuffer? = null
        while (buf.hasRemaining()) {
            val type = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
            val length = buf.int
            verify(length in 0..buf.remaining())
            when (type) {
                "link" -> {
                    verify(link == null && length >= width)
                    link = buf.slice(buf.position(), length)
                }
                "sdir" -> Unit // Sparse directories are expanded from their tree ids.
                else -> verify(type[0] in 'A'..'Z')
            }
            buf.position(buf.position() + length)
        }
        return Body(entries, digest, link)
    }

    private suspend fun combine(overlay: List<IndexEntry>, link: ByteBuffer): List<IndexEntry> {
        val hash = link.hex(width)
        if (hash.all { it == '0' }) return overlay
        val shared = file(admin.resolve("sharedindex.$hash")) ?: invalid()
        verify(shared.link == null && shared.digest == hash)
        val base = shared.entries
        val deleted = link.bitmap(base.size)
        val replaced = link.bitmap(base.size)
        verify(!link.hasRemaining() && !deleted.intersects(replaced) && replaced.cardinality() <= overlay.size)
        val result = ArrayList<IndexEntry>()
        var next = 0
        for ((i, item) in base.withIndex()) {
            when {
                deleted[i] -> continue
                replaced[i] -> {
                    val entry = overlay[next++]
                    result += if (entry.path.isEmpty()) entry.copy(path = item.path) else entry
                }
                else -> result += item
            }
        }
        result.addAll(overlay.subList(next, overlay.size))
        verify(result.size <= MAX_ENTRIES)
        return result
    }
}

private fun ByteBuffer.unsigned() = int.toLong() and 0xffffffffL
private fun ByteBuffer.timestamp() = unsigned() * 1_000_000_000 + unsigned()
private fun ByteBuffer.hex(length: Int) = HexFormat.of().formatHex(ByteArray(length).also { get(it) })

private fun ByteBuffer.cutLength(): Int {
    var b = get().toInt() and 255
    var value = b and 127
    while (b >= 128) {
        verify(value <= MAX_PATH)
        b = get().toInt() and 255
        value = ((value + 1) shl 7) or (b and 127)
    }
    return value
}

// Git's EWAH stream stores 64-bit runs followed by literal words.
private fun ByteBuffer.bitmap(capacity: Int): BitSet {
    val bits = int
    val words = int
    verify(bits in 0..capacity && words in 1..remaining() / 8)
    val output = BitSet(bits)
    var used = 0
    var cursor = 0
    while (used < words) {
        val header = long
        used++
        val runs = (header ushr 1) and 0xffffffffL
        val literals = (header ushr 33).toInt()
        verify(literals <= words - used && cursor + (runs + literals) * 64 <= bits + 63L)
        val end = cursor + runs.toInt() * 64
        if (header and 1L != 0L) output.set(cursor, end)
        cursor = end
        repeat(literals) {
            var word = long
            while (word != 0L) {
                output.set(cursor + word.countTrailingZeroBits())
                word = word and (word - 1)
            }
            cursor += 64
        }
        used += literals
    }
    verify(int in 0 until words && output.length() <= bits && cursor >= bits)
    return output
}
