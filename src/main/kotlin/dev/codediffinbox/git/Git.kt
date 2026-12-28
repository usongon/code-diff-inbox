package dev.codediffinbox.git

import dev.codediffinbox.msg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

class ReviewError(message: String, cause: Throwable? = null) : IOException(message, cause)

internal fun ByteArray.utf8(): String = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(this)).toString()
} catch (e: CharacterCodingException) {
    throw ReviewError(msg("git.encoding"), e)
}

internal fun String.isObjectId() = (length == 40 || length == 64) && all { it in '0'..'9' || it in 'a'..'f' }

/**
 * Every invocation uses a fixed plumbing query. No working-tree diff, external driver,
 * status refresh or real index access. Even a read of a split index can touch its mtime.
 */
internal class Git(private val root: Path) {
    private fun absoluteEnv(key: String) = System.getenv(key)?.takeUnless { it.isBlank() }
        ?.let { Path.of(it) }?.takeIf(Path::isAbsolute)

    private val home = absoluteEnv("HOME") ?: Path.of(System.getProperty("user.home"))
    private val xdg = absoluteEnv("XDG_CONFIG_HOME")

    suspend fun paths() = run("rev-parse", "--path-format=absolute", "--show-toplevel", "--git-common-dir", "--absolute-git-dir")
    suspend fun worktrees() = run("worktree", "list", "--porcelain", "-z")
    suspend fun symbolicHead() = run("symbolic-ref", "-q", "HEAD", missing = true)
    suspend fun shallow() = run("rev-parse", "--is-shallow-repository")
    suspend fun resolve(ref: String) = run("rev-parse", "--quiet", "--verify", "--end-of-options", ref, missing = true)
    suspend fun remotes() = run("remote", limit = 65536).utf8().lines().filter(String::isNotBlank)
    suspend fun upstream(ref: String) = run(
        "for-each-ref", "--format=%(upstream:remotename)%00%(upstream:remoteref)%00%(upstream)", "--", ref,
        limit = 65536
    ).utf8().trimEnd('\n').split('\u0000')

    suspend fun remoteTip(remote: String, ref: String): String? {
        require(ref.startsWith("refs/heads/"))
        val url = run("remote", "get-url", "--", remote, limit = 65536).utf8().removeSuffix("\n")
        if (url.isBlank() || url.startsWith('-') || url.any { it.isISOControl() }) return null
        val endpoint = if (':' in url) url else root.resolve(url).normalize().toString()
        val data = run("ls-remote", "--refs", "--", "inbox", ref, endpoint = endpoint, limit = 65536)
        return data.utf8().lineSequence().firstOrNull { it.substringAfter('\t') == ref }
            ?.substringBefore('\t')?.takeIf { it.isObjectId() }
    }

    suspend fun ancestor(base: String, head: String): ByteArray {
        require(base.isObjectId() && head.isObjectId())
        return run("merge-base", base, head, missing = true)
    }

    suspend fun diff(base: String, target: String): ByteArray {
        require(base.isObjectId() && target.isObjectId())
        return run(
            "diff-tree", "-r", "--no-commit-id", "--raw", "-z", "--no-abbrev", "--no-color",
            "--no-ext-diff", "--no-textconv", "--ignore-submodules=dirty", "-M", "-l1000", base, target, "--"
        )
    }

    suspend fun tree(id: String): ByteArray {
        require(id.isObjectId())
        return run("ls-tree", "-rz", "--full-tree", id, "--")
    }

    // With the real index disconnected, this is the entire non-ignored disk inventory.
    suspend fun inventory(globalIgnore: String?, ignoreCase: Boolean) = run(
        "ls-files", "--others", "--exclude-standard", "-z", "--", globalIgnore = globalIgnore, ignoreCase = ignoreCase
    )

    // Query only these values. Full user configuration is never enabled for a child
    // process (e.g. trace output targets, helpers or hooks are not inherited).
    suspend fun settings(): Map<String, String> {
        val allowSystem = System.getenv("GIT_CONFIG_NOSYSTEM")?.lowercase() !in setOf("1", "true", "yes", "on")
        val defaults = buildList {
            if (allowSystem) absoluteEnv("GIT_CONFIG_SYSTEM")?.let { add(it) }
            val global = System.getenv("GIT_CONFIG_GLOBAL")
            if (global == null) {
                add((xdg ?: home.resolve(".config")).resolve("git/config"))
                add(home.resolve(".gitconfig"))
            } else {
                val config = Path.of(global)
                if (config.isAbsolute) add(config)
            }
        }
        val values = mutableMapOf<String, String>()
        suspend fun read(vararg source: String) {
            val raw = run("config", "--null", *source, "--get-regexp",
                "^core\\.(filemode|autocrlf|ignorecase|symlinks|excludesfile|attributesfile)$", missing = true, limit = 65536)
            for (pair in raw.utf8().splitToSequence('\u0000')) {
                if (pair.isNotEmpty()) values[pair.substringBefore('\n')] = pair.substringAfter('\n', "true")
            }
        }
        if (allowSystem && System.getenv("GIT_CONFIG_SYSTEM") == null) read("--system", "--includes")
        for (file in defaults) if (Files.isRegularFile(file)) read("--file", file.toString(), "--includes")
        read()
        return values
    }

    // Attribute lookup never runs the configured clean or smudge filter.
    suspend fun textAttributes(paths: List<String>, attributes: String?): Map<String, Map<String, String>> {
        require(paths.size in 1..512 && paths.all { safeRelative(it) })
        val fields = arrayOf("text", "eol", "crlf", "ident", "filter", "working-tree-encoding")
        val data = run("check-attr", "-z", "--stdin", *fields, attributes = attributes,
            input = paths.joinToString("\u0000", postfix = "\u0000")).utf8().splitToSequence('\u0000').iterator()
        fun next() = if (data.hasNext()) data.next() else throw ReviewError(msg("git.incomplete"))
        val result = paths.associateWith { path ->
            fields.associateWith { key ->
                if (next() != path || next() != key) throw ReviewError(msg("git.incomplete"))
                next()
            }
        }
        if (next().isNotEmpty() || data.hasNext()) throw ReviewError(msg("git.incomplete"))
        return result
    }

    suspend fun objects(ids: List<String>, checkOnly: Boolean): ByteArray {
        require(ids.size in 1..2 && ids.all(String::isObjectId))
        return run("cat-file", if (checkOnly) "--batch-check" else "--batch",
            input = ids.joinToString("\n", postfix = "\n"), limit = if (checkOnly) 2048 else ids.size * (FILE_LIMIT + 128))
    }

    private suspend fun run(
        vararg args: String,
        input: String = "",
        missing: Boolean = false,
        globalIgnore: String? = null,
        ignoreCase: Boolean? = null,
        attributes: String? = null,
        limit: Int = 32 * 1024 * 1024,
        endpoint: String? = null,
    ): ByteArray {
        val config = buildList {
            if (globalIgnore != null) addAll(listOf("-c", "core.excludesFile=$globalIgnore"))
            if (ignoreCase != null) addAll(listOf("-c", "core.ignoreCase=$ignoreCase"))
            if (attributes != null) addAll(listOf("-c", "core.attributesFile=$attributes"))
        }
        while (true) {
            val output = execute(args, input, missing, limit, config, endpoint)
            if (output != null) return output
        }
    }

    private suspend fun execute(
        args: Array<out String>, input: String, missing: Boolean, limit: Int, config: List<String>, endpoint: String?,
    ): ByteArray? = slots.withPermit {
        withContext(Dispatchers.IO) {
            val executable = SystemGit.path
            if (executable.startsWith(root)) throw ReviewError(msg("git.unsafe"))
            val command = listOf(
                executable.toString(), "--no-optional-locks", "--no-lazy-fetch", "--no-pager",
                "--no-replace-objects", "--literal-pathspecs",
                "-c", "core.fsmonitor=false", "-c", "core.hooksPath=$unused", "-c", "core.untrackedCache=false",
                "-c", "maintenance.auto=false", "-c", "gc.auto=0", "-c", "core.quotePath=false",
                "-c", "protocol.allow=never", "-c", "submodule.recurse=false", "-c", "diff.autoRefreshIndex=false",
                "-c", "core.preloadIndex=false", "-c", "core.precomposeUnicode=true", "-c", "core.longpaths=true"
            ) + (if (endpoint == null) listOf("-C", root.toString()) else emptyList()) + config + args
            val pb = ProcessBuilder(command).directory(executable.parent.toFile())
            pb.environment().apply {
                clear()
                if (SystemGit.windows) {
                    for (key in listOf("SystemRoot", "WINDIR", "SystemDrive", "TEMP", "TMP", "USERPROFILE", "LOCALAPPDATA")) {
                        System.getenv(key)?.let { put(key, it) }
                    }
                }
                put("PATH", executable.parent.toString())
                put("HOME", home.toString())
                xdg?.let { put("XDG_CONFIG_HOME", it.toString()) }
                put("LC_ALL", "C")
                put("GIT_TERMINAL_PROMPT", "0")
                put("GIT_INDEX_FILE", unused.resolve("index").toString())
                put("GIT_CONFIG_NOSYSTEM", "1")
                put("GIT_CONFIG_GLOBAL", unused.resolve("config").toString())
                put("GIT_OPTIONAL_LOCKS", "0")
                put("GIT_NO_LAZY_FETCH", "1")
                put("GIT_ALLOW_PROTOCOL", "")
                put("GIT_ATTR_NOSYSTEM", "1")
                put("GIT_DISCOVERY_ACROSS_FILESYSTEM", "0")
                if (endpoint != null) {
                    // Advertise refs outside the repository. Do not inherit its helpers, SSH command,
                    // HTTP headers or upload-pack options, or expose a URL in the command line.
                    check(args.first() == "ls-remote")
                    put("GIT_CEILING_DIRECTORIES", executable.parent.parent.toString())
                    put("GIT_CONFIG_COUNT", "1")
                    put("GIT_CONFIG_KEY_0", "remote.inbox.url")
                    put("GIT_CONFIG_VALUE_0", endpoint)
                    put("GIT_ALLOW_PROTOCOL", "file:git:http:https:ssh")
                    put("GIT_SSH_COMMAND", "ssh -oBatchMode=yes -oStrictHostKeyChecking=yes -oUpdateHostKeys=no")
                    put("GIT_SSH_VARIANT", "ssh")
                    System.getenv("SSH_AUTH_SOCK")?.let { put("SSH_AUTH_SOCK", it) }
                    if (!SystemGit.windows) put("PATH", "/usr/bin:/bin:${executable.parent}")
                }
            }
            val process = try {
                pb.start()
            } catch (e: IOException) {
                throw ReviewError(msg("git.start"), e)
            }
            try {
                val out = async { process.inputStream.bounded(limit) }
                val err = async { process.errorStream.bounded(256 * 1024) }
                val stdin = if (input.isEmpty()) {
                    process.outputStream.close()
                    null
                } else async { process.outputStream.use { it.write(input.toByteArray()) } }
                if (!runInterruptible { process.waitFor(if (endpoint == null) 30 else 6, TimeUnit.SECONDS) }) {
                    throw ReviewError(msg("git.timeout", args.first()))
                }
                stdin?.await()
                val status = process.exitValue()
                val warning = err.await().toString(Charsets.UTF_8)
                if (status == 1 && missing && warning.isBlank()) return@withContext byteArrayOf()
                if (status != 0 && warning.lineSequence().first().startsWith("unknown option: --no-lazy-fetch")) {
                    // Never drop the safety flag to accommodate an older Git.
                    SystemGit.incompatible(executable)
                    return@withContext null
                }
                if (warning.contains("could not open directory") || warning.contains("unable to access") ||
                    warning.contains("Permission denied") || warning.contains("Operation not permitted")
                ) {
                    throw ReviewError(msg("git.incomplete"))
                }
                if (status != 0 || warning.contains("fatal:") || warning.contains("error:")) {
                    val reason = when {
                        warning.contains("not a git repository") -> msg("git.not.root")
                        warning.contains("dubious ownership") -> msg("git.owner")
                        warning.contains("no-lazy-fetch") -> msg("git.version", executable)
                        else -> msg("git.exit", status)
                    }
                    throw ReviewError(msg("git.failed", args.first(), reason))
                }
                out.await()
            } finally {
                // 取消协程时先打断 waitFor，再关闭管道，避免后台读取卡住。
                if (process.isAlive) {
                    // Git for Windows can use a launcher whose child holds the pipes.
                    try {
                        if (SystemGit.windows || endpoint != null) process.descendants().use { children ->
                            children.forEach { it.destroyForcibly() }
                        }
                    } finally {
                        process.destroyForcibly()
                    }
                }
            }
        }
    }

    private fun InputStream.bounded(max: Int): ByteArray = use {
        val buffer = ByteArray(8192)
        val bytes = ByteArrayOutputStream()
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (count > max - bytes.size()) throw ReviewError(msg("git.limit"))
            bytes.write(buffer, 0, count)
        }
        bytes.toByteArray()
    }

    private companion object {
        val slots = Semaphore(4)
        val unused = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().resolve("code-diff-inbox-" + UUID.randomUUID())
    }
}

internal object SystemGit {
    val windows = java.io.File.separatorChar == '\\'

    @Volatile private var current: Path? = null
    private val obsolete = mutableSetOf<Path>()

    @Synchronized
    fun incompatible(executable: Path) {
        obsolete.add(executable)
        if (current == executable) current = null
    }

    val path: Path get() = current ?: choose()

    @Synchronized
    private fun choose(): Path {
        current?.let { return it }
        val fixed = if (windows) {
            listOfNotNull(
                System.getenv("ProgramW6432")?.let { Path.of(it, "Git", "cmd", "git.exe") },
                System.getenv("ProgramFiles")?.let { Path.of(it, "Git", "cmd", "git.exe") },
                System.getenv("LOCALAPPDATA")?.let { Path.of(it, "Programs", "Git", "cmd", "git.exe") }
            )
        } else {
            listOf(
                "/opt/homebrew/bin/git", "/usr/local/bin/git",
                "/Applications/Xcode.app/Contents/Developer/usr/bin/git",
                "/Library/Developer/CommandLineTools/usr/bin/git",
                "/usr/bin/git", "/bin/git"
            ).map(Path::of)
        }
        val fromPath = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparatorChar)
            .mapNotNull { runCatching { Path.of(it.trim('"')) }.getOrNull()?.takeIf(Path::isAbsolute) }
            .map { it.resolve(if (windows) "git.exe" else "git") }
        for (candidate in (fixed + fromPath).distinct()) {
            if (!candidate.isAbsolute || !Files.isRegularFile(candidate) || !Files.isExecutable(candidate)) continue
            val binary = candidate.toRealPath()
            if (binary !in obsolete) return binary.also { current = it }
        }
        val old = obsolete.firstOrNull()
        throw ReviewError(if (old == null) msg("git.missing") else msg("git.version", old))
    }
}
