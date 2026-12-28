package dev.codediffinbox.git

import dev.codediffinbox.msg
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

enum class Mode {
    COMMITTED, DISK;

    val title get() = if (this == COMMITTED) msg("mode.committed") else msg("mode.disk")
}

data class Worktree(
    val path: Path,
    val branch: String?,
    val head: String,
    val locked: Boolean,
    val unavailable: String?,
) {
    val name get() = branch ?: msg("head.detached")
}

data class Revision(val baseRef: String, val base: String, val head: String, val fallback: Boolean = false)

data class Repository(val root: Path, val common: Path, val admin: Path, val branch: String) {
    val name
        get() = branch.removePrefix("refs/heads/").let {
            if (branch.isObjectId()) msg("head.id", branch.take(10)) else it
        }

    companion object {
        /** 取最近的 .git 边界，避免把嵌套仓库错误归入父工程。仅用于本地根定位和已开页去重。 */
        suspend fun discover(path: Path): Repository? {
            val canonical = (if (Files.isSymbolicLink(path)) path.parent ?: return null else path).toRealPath()
            val root = generateSequence(canonical) { it.parent }
                .firstOrNull { Files.exists(it.resolve(".git"), NOFOLLOW_LINKS) } ?: return null
            val marker = root.resolve(".git")
            val admin = when {
                Files.isDirectory(marker, NOFOLLOW_LINKS) -> marker
                Files.isRegularFile(marker, NOFOLLOW_LINKS) -> {
                    val line = metadata(marker)
                    if (!line.startsWith("gitdir: ")) throw ReviewError(msg("repo.pointer"))
                    root.resolve(line.removePrefix("gitdir: ")).toRealPath()
                }

                else -> throw ReviewError(msg("repo.marker"))
            }
            val shared = admin.resolve("commondir")
            val common =
                if (Files.exists(shared, NOFOLLOW_LINKS)) admin.resolve(metadata(shared)).toRealPath() else admin
            val rawHead = metadata(admin.resolve("HEAD")).removePrefix("ref: ")
            // The reftable backend leaves a placeholder in HEAD, including in detached mode.
            val ref = if (rawHead == "refs/heads/.invalid") {
                val git = Git(root)
                git.symbolicHead().utf8().trim().ifEmpty { git.resolve("HEAD").utf8().trim() }
            } else rawHead
            if (!ref.startsWith("refs/") && !ref.isObjectId()) throw ReviewError(msg("repo.head"))
            return Repository(root, common, admin, ref)
        }

        private fun metadata(file: Path): String {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw ReviewError(msg("repo.incomplete"))
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(8193) }
            if (bytes.size > 8192) throw ReviewError(msg("repo.meta"))
            return bytes.utf8().removeSuffix("\n").removeSuffix("\r")
        }
    }

    internal val git = Git(root)

    suspend fun checkIdentity() {
        if (discover(root) != this) throw ReviewError(msg("repo.changed"))
    }

    /** 包含换行的根目录也能精确核对，避免对 rev-parse 的多行结果做 split。 */
    suspend fun validate() {
        val paths = git.paths().utf8()
        val expected = listOf(root, common, admin).joinToString("\n", postfix = "\n") {
            it.toString().replace(java.io.File.separatorChar, '/')
        }
        if (!paths.equals(expected, ignoreCase = SystemGit.windows)) throw ReviewError(msg("repo.paths"))
    }

    suspend fun worktrees(includeRoot: Boolean = false): List<Worktree> {
        val raw = git.worktrees().utf8()
        return raw.split("\u0000\u0000").filter(String::isNotEmpty).mapNotNull { record ->
            val fields = record.split('\u0000').associate { it.substringBefore(' ') to it.substringAfter(' ', "") }
            val path = Path.of(fields["worktree"] ?: throw ReviewError(msg("trees.missing")))
            if ((!includeRoot && path == root) || "bare" in fields) return@mapNotNull null
            val failure = when {
                "prunable" in fields -> msg("trees.stale")
                Files.isSymbolicLink(path) -> msg("trees.link")
                !Files.isDirectory(path, NOFOLLOW_LINKS) -> msg("trees.moved")
                !Files.isReadable(path) -> msg("trees.denied")
                else -> null
            }
            Worktree(
                path, fields["branch"]?.removePrefix("refs/heads/"), fields["HEAD"].orEmpty(),
                "locked" in fields, failure
            )
        }
    }

    suspend fun select(item: Worktree, allowRoot: Boolean = false): Repository {
        item.unavailable?.let { throw ReviewError(it) }
        val other = try {
            discover(item.path)
        } catch (e: IOException) {
            throw ReviewError(msg("trees.access"), e)
        }
        if (other == null || other.root != item.path.normalize() || other.common != common || (!allowRoot && other.root == root)) {
            throw ReviewError(msg("trees.target"))
        }
        val expected = item.branch?.let { "refs/heads/$it" } ?: item.head
        if (other.branch != expected) throw ReviewError(msg("trees.branch"))
        return other
    }

    suspend fun head(): String = resolve("HEAD") ?: throw ReviewError(msg("repo.unborn"))

    internal suspend fun resolve(ref: String): String? {
        val id = git.resolve("$ref^{commit}").utf8().trim()
        if (id.isObjectId()) return id
        val raw = git.resolve(ref)
        if (raw.isNotEmpty()) throw ReviewError(msg("repo.object", ref))
        return null
    }

    internal suspend fun baseTip(configuredRef: String): Pair<String, String>? {
        resolve(configuredRef)?.let { return configuredRef to it }
        return if (configuredRef == DEFAULT_BASE) resolve(LOCAL_MASTER)?.let { LOCAL_MASTER to it } else null
    }

    suspend fun revision(configured: String): Revision = coroutineScope {
        checkIdentity()
        val head = async { head() }
        val configuredRef = baseName(configured)
        val base = async { baseTip(configuredRef) }
        val target = head.await()
        checkIdentity()
        val (ref, baseId) = base.await() ?: throw ReviewError(
            if (configuredRef == DEFAULT_BASE) msg("base.none")
            else msg("base.missing", configuredRef)
        )
        val ancestor = git.ancestor(baseId, target).utf8().trim()
        if (!ancestor.isObjectId()) {
            val shallow = git.shallow().utf8().trim() == "true"
            throw ReviewError(if (shallow) msg("base.shallow") else msg("base.unrelated"))
        }
        Revision(ref, ancestor, target, ref == LOCAL_MASTER && configuredRef == DEFAULT_BASE)
    }
}

const val DEFAULT_BASE = "refs/remotes/origin/master"
private const val LOCAL_MASTER = "refs/heads/master"

fun baseName(input: String): String {
    val name = input.trim()
    if (name.isEmpty()) return DEFAULT_BASE
    if (name.length > 512 || name.startsWith('-') || ".." in name || "@{" in name ||
        name.any { it.code <= 32 || it.code == 127 || it in "~^:?*[\\" } ||
        name.split('/').any { it.isEmpty() || it.startsWith('.') || it.endsWith(".lock") || it.endsWith('.') }
    ) {
        throw ReviewError(msg("base.invalid"))
    }
    return when {
        name.startsWith("refs/") -> name
        name.startsWith("origin/") -> "refs/remotes/$name"
        else -> "refs/heads/$name"
    }
}
