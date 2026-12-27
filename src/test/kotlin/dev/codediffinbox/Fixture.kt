package dev.codediffinbox

import dev.codediffinbox.git.Content
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Repository
import dev.codediffinbox.git.Snapshot
import dev.codediffinbox.git.SystemGit
import dev.codediffinbox.git.load
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

val oddName = if (SystemGit.windows) "重命名 含 空格.kt" else "重命名\t含 空格\n.kt"
val oddTree = if (SystemGit.windows) "其他 工作树 汉字" else "其他 工作树\t\n汉字"
val oddFile = if (SystemGit.windows) "untracked file" else "untracked\nfile\t"

class Fixture(val format: String = "sha1", refs: String = "files") {
    val dir: Path = Files.createTempDirectory("fixture-").toRealPath()
    val main: Path = Files.createDirectory(dir.resolve("主 仓库"))
    var root = main
    suspend fun repo() = requireNotNull(Repository.discover(root))

    init {
        git("init", "-q", "-b", "master", "--object-format=$format", "--ref-format=$refs")
        write("base.txt", "base\n")
        write("移除.txt", "remove\n")
        commit("baseline")
        git("update-ref", "refs/remotes/origin/master", "HEAD")
        git("switch", "-q", "-c", "feature")
    }

    fun git(vararg args: String, success: Boolean = true): String {
        check(root.toRealPath().startsWith(dir))
        val command = listOf(
            SystemGit.path.toString(), "-C", root.toString(), "-c", "user.name=Test",
            "-c", "user.email=test@example.invalid", "-c", "core.hooksPath=$dir/no-hooks",
            "-c", "core.fsmonitor=false", "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false",
            "-c", "maintenance.auto=false", "-c", "gc.auto=0"
        ) + args
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            for (key in listOf("SystemRoot", "WINDIR", "SystemDrive", "TEMP", "TMP")) {
                System.getenv(key)?.let { put(key, it) }
            }
            put("PATH", SystemGit.path.parent.toString() + java.io.File.pathSeparator + System.getenv("PATH"))
            put("GIT_CONFIG_COUNT", "0")
            put("HOME", dir.toString())
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", dir.resolve("empty.gitconfig").toString())
            put("GIT_OPTIONAL_LOCKS", "0")
            put("GIT_ALLOW_PROTOCOL", "file")
        }
        val process = builder.start()
        process.outputStream.close()
        val content = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        check(process.waitFor(20, TimeUnit.SECONDS) && (process.exitValue() == 0) == success) { content }
        return content.removeSuffix("\n")
    }

    fun write(path: String, text: String) {
        require(root.resolve(path).normalize().startsWith(dir))
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    fun commit(message: String = "change") {
        git("add", "--all")
        git("commit", "-qm", message)
    }

    fun tree(name: String, branch: String = "agent", from: String = "HEAD"): Path {
        val target = dir.resolve(name)
        git("worktree", "add", "-q", "-b", branch, target.toString(), from)
        return target
    }

    /** 覆盖未跟踪文件、index、refs、日志和对象库，并比较修改时间。 */
    fun fingerprint(): Map<Path, String> {
        val result = sortedMapOf<Path, String>()
        val posix = "posix" in dir.fileSystem.supportedFileAttributeViews()
        Files.walk(dir).use { paths ->
            paths.forEach { path ->
                val value = when {
                    Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                    Files.isRegularFile(path, NOFOLLOW_LINKS) -> {
                        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
                        java.util.HexFormat.of().formatHex(digest)
                    }

                    else -> "other"
                }
                val permissions = if (posix) Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).sorted() else emptyList()
                result[dir.relativize(path)] = "$value $permissions " + Files.getLastModifiedTime(path, NOFOLLOW_LINKS)
            }
        }
        return result
    }
}

fun Snapshot.entry(path: String): Entry = entries.singleOrNull { it.path == path }
    ?: error("缺少或重复的变更 $path，实际为 ${entries.map { it.path }}")

suspend fun Snapshot.text(path: String, right: Boolean = true): String =
    (load(entry(path)) as Content.Text).comparison.lines(right).text
