package dev.codediffinbox

import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.Status
import dev.codediffinbox.git.WorkspaceFiles
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.disk
import dev.codediffinbox.git.safeRelative
import java.nio.file.Files

suspend fun Suite.indexTests() {
    for (format in listOf("sha1", "sha256")) {
        for (version in listOf("2", "4", "split")) {
            test("$format 索引 $version 读前读后逐项校验，含共享索引的时间戳") {
                val f = Fixture(format)
                repeat(145) { f.write("docs/section-$it/文档.md", "line $it") }
                f.write("logs/info.log", "tracked")
                f.commit("pages")
                if (version == "split") {
                    f.git("config", "splitIndex.maxPercentChange", "90")
                    f.git("update-index", "--split-index")
                } else {
                    f.git("update-index", "--index-version=$version")
                }
                f.write("docs/section-85/文档.md", "in the index")
                f.write("odd-α", "new")
                f.git("rm", "-q", "docs/section-122/文档.md")
                f.git("add", "--all")
                f.write(".gitignore", "*.log\n")
                f.write("logs/info.log", "visible")
                f.write("logs/hidden.log", "private")
                f.write("docs/section-85/文档.md", "final")
                val before = f.fingerprint()
                val repo = f.repo()
                if (version == "split") check(before.keys.any { "sharedindex." in it.toString() })
                check(repo.committed("").entries.size == 146)
                check(repo.worktrees().isEmpty())
                ByteBudget().Lease().use {
                    val page = repo.disk("", it)
                    check(page.warning == null && page.entries.size == 147) { page.entries.size }
                    check(page.text("docs/section-85/文档.md") == "final")
                    check(page.text("logs/info.log") == "visible")
                    check(page.entries.none { item -> item.path == "logs/hidden.log" })
                    check(page.entry("odd-α").status == Status.ADDED)
                }
                check(before == f.fingerprint())
            }
        }
    }
    test("Windows 保留名、驱动器、路径穿越、备用数据流与普通路径") {
        for (name in listOf("D:/temp", "//host/share", "dir\\file", ".Git/config", "x:ads",
            "CON.txt", "aux", "dir./file", "bad ", "Lpt1.sys", "a/../b", "a//b")) {
            check(!safeRelative(name, windows = true)) { name }
        }
        check(safeRelative("a b/📚/notes.md", windows = true))
        check(safeRelative("docs/NUL/colon:tab\t", windows = false))
    }
    test("可移植通道不跟随父目录或文件链接") {
        val f = Fixture()
        f.write("doc/sample", "kept")
        Files.writeString(f.dir.resolve("outside"), "hidden")
        Files.createSymbolicLink(f.root.resolve("outside"), f.dir.resolve("outside"))
        Files.createSymbolicLink(f.root.resolve("jump"), f.dir)
        val before = f.fingerprint()
        WorkspaceFiles(f.root, useHandles = false).use { files ->
            ByteBudget().Lease().use {
                check(files.capture("doc/sample", it).bytes?.decodeToString() == "kept")
                check(files.capture("outside", it).bytes == null)
                check(files.capture("jump/outside", it).bytes == null)
            }
        }
        check(before == f.fingerprint())
    }

    test("稀疏索引中的未展开目录按树对象读取，不误报删除") {
        val f = Fixture()
        f.write("visible/one", "present")
        f.write("hidden/two", "stored")
        f.commit()
        f.git("sparse-checkout", "init", "--cone", "--sparse-index")
        f.git("sparse-checkout", "set", "visible")
        check(!Files.exists(f.root.resolve("hidden/two")))
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entries.size == 2) { page.entries.map { entry -> entry.path } }
            check(page.text("hidden/two") == "stored")
        }
        check(before == f.fingerprint())
    }
    test("跳过工作树、意向添加和忽略 stat 标记不遮蔽实际内容") {
        val f = Fixture()
        f.git("update-index", "--skip-worktree", "移除.txt")
        Files.delete(f.root.resolve("移除.txt"))
        f.git("update-index", "--assume-unchanged", "base.txt")
        f.write("base.txt", "real\n")
        f.write("draft", "first")
        f.git("add", "--intent-to-add", "draft")
        f.write("draft", "last")
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.text("base.txt") == "real\n")
            check(page.text("draft") == "last")
            check(page.entries.size == 2)
        }
        check(before == f.fingerprint())
    }
    test("仅改变目录和文件类型时定位净删除，保留部分暂存的改名") {
        val f = Fixture()
        f.git("mv", "base.txt", "renamed.txt")
        f.write("renamed.txt", "later")
        f.git("rm", "-q", "移除.txt")
        f.write("移除.txt/child", "added")
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entry("移除.txt").status == Status.REMOVED)
            check(page.entry("renamed.txt").oldPath == "base.txt")
            check(page.text("renamed.txt") == "later" && page.text("renamed.txt", false) == "base\n")
            check(page.entry("移除.txt/child").status == Status.UNTRACKED)
        }
        check(before == f.fingerprint())
    }
    test("禁用索引校验和后保持可读，损坏的普通索引安全失败") {
        val f = Fixture()
        f.git("config", "index.skipHash", "true")
        f.write("draft", "value")
        f.git("add", "draft")
        ByteBudget().Lease().use { check(f.repo().disk("", it).text("draft") == "value") }
        f.git("config", "index.skipHash", "false")
        f.write("more", "text")
        f.git("add", "more")
        val file = f.root.resolve(".git/index")
        val raw = Files.readAllBytes(file)
        raw[16] = (raw[16].toInt() xor 1).toByte()
        Files.write(file, raw)
        val before = f.fingerprint()
        ByteBudget().Lease().use { expectError("索引") { f.repo().disk("", it) } }
        check(f.repo().committed("").entries.isEmpty())
        check(before == f.fingerprint())
    }
    test("文本属性优先于换行默认值，明确禁用转换时保留纯换行差异") {
        val f = Fixture()
        f.write(".gitattributes", "base.txt -text\n移除.txt text eol=crlf\n")
        f.write("base.txt", "base\r\n")
        f.write("移除.txt", "remove\r\n")
        f.git("config", "core.autocrlf", "true")
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entries.map { item -> item.path } == listOf(".gitattributes", "base.txt"))
            check(page.entry("base.txt").bytes?.decodeToString() == "base\r\n")
        }
        check(before == f.fingerprint())
    }
    test("只读取指定的忽略和换行配置，隔离配置中的跟踪目标及外部程序") {
        val f = Fixture()
        val home = java.nio.file.Path.of(System.getProperty("user.home")).toRealPath()
        check(home == f.dir.parent && home.fileName.toString().startsWith("code-diff-inbox-"))
        val config = java.nio.file.Path.of(System.getenv("GIT_CONFIG_GLOBAL"))
        check(config.parent == home && config.fileName.toString() == "only-test.gitconfig")
        val ignores = home.resolve("test-ignore")
        val log = home.resolve("unexpected-trace")
        val create = java.nio.file.StandardOpenOption.CREATE_NEW
        Files.writeString(ignores, "*.private\n", create)
        Files.writeString(config, "[core]\n  excludesFile = ~/test-ignore\n  autocrlf = true\n  ignoreCase = true\n" +
            "[trace2]\n  eventTarget = " + log.toString().replace('\\', '/') + "\n", create)
        try {
            f.git("config", "core.ignorecase", "false")
            f.git("config", "--unset", "core.ignorecase")
            f.write("note.private", "hidden")
            f.write("other.PRIVATE", "ignore this too")
            f.write("base.txt", "base\r\n")
            f.write("visible", "start\r\nend\r\n")
            val before = f.fingerprint()
            ByteBudget().Lease().use {
                val page = f.repo().disk("", it)
                check(page.entries.single().path == "visible") { page.entries.map { entry -> entry.path } }
                check(page.text("visible") == "start\nend\n")
            }
            check(before == f.fingerprint() && !Files.exists(log))
        } finally {
            Files.delete(config)
            Files.delete(ignores)
        }
    }

    test("自定义全局属性文件能够明确保留唯一的换行差异") {
        val f = Fixture()
        val config = java.nio.file.Path.of(System.getenv("GIT_CONFIG_GLOBAL"))
        check(config.parent == f.dir.parent && config.fileName.toString() == "only-test.gitconfig")
        val attributes = config.resolveSibling("text-rules")
        val create = java.nio.file.StandardOpenOption.CREATE_NEW
        Files.writeString(attributes, "base.txt -text\n", create)
        Files.writeString(config, "[core]\n  attributesFile = ~/text-rules\n  autocrlf = true\n", create)
        try {
            f.write("base.txt", "base\r\n")
            val before = f.fingerprint()
            ByteBudget().Lease().use { check(f.repo().disk("", it).entries.single().path == "base.txt") }
            check(f.fingerprint() == before)
        } finally {
            Files.delete(config)
            Files.delete(attributes)
        }
    }

    test("隔离的系统配置来源生效，但不会启用其日志追踪") {
        val f = Fixture()
        val config = java.nio.file.Path.of(System.getenv("GIT_CONFIG_SYSTEM"))
        check(config.parent == f.dir.parent && config.fileName.toString() == "test-system.config")
        val ignores = config.resolveSibling("system-test-ignore")
        val trace = config.resolveSibling("system-test-trace")
        val create = java.nio.file.StandardOpenOption.CREATE_NEW
        Files.writeString(ignores, "*.skip\n", create)
        Files.writeString(config, "[core]\n  excludesFile = ~/system-test-ignore\n" +
            "[trace2]\n  eventTarget = " + trace.toString().replace('\\', '/') + "\n", create)
        try {
            f.write("item.skip", "ignored")
            f.write("visible", "safe")
            val before = f.fingerprint()
            ByteBudget().Lease().use { check(f.repo().disk("", it).entries.single().path == "visible") }
            check(before == f.fingerprint() && !Files.exists(trace))
        } finally {
            Files.delete(config)
            Files.delete(ignores)
        }
    }

    test("未初始化的子模块也保持边界，不吞掉同名前缀的邻接目录") {
        val f = Fixture()
        val id = f.git("rev-parse", "HEAD")
        f.git("update-index", "--add", "--cacheinfo", "160000", id, "child")
        f.git("commit", "-qm", "module")
        f.write("child/private.txt", "nested data")
        f.write("child-two/own.txt", "own")
        val native = f.git("ls-files", "--others", "--exclude-standard", "-z")
        check("child/private.txt" !in native && "child-two/own.txt" in native)
        val before = f.fingerprint()
        val budget = ByteBudget()
        budget.Lease().use {
            val page = f.repo().disk("", it)
            check(page.entries.map { entry -> entry.path }.toSet() == setOf("child", "child-two/own.txt"))
            check(budget.used == 3)
        }
        check(before == f.fingerprint())
    }

    test("缺失稀疏忽略规则时不读受影响目录中的未跟踪正文") {
        val f = Fixture()
        f.write("notes/.gitignore", "*.private\n")
        f.write("notes/tracked", "base")
        f.commit()
        f.git("update-ref", "refs/remotes/origin/master", "HEAD")
        f.git("update-index", "--skip-worktree", "notes/.gitignore")
        Files.delete(f.root.resolve("notes/.gitignore"))
        f.write("notes/item.private", "never read")
        f.write("notes/more", "also uncertain")
        f.write("notes/tracked", "changed")
        f.write("outside", "ok")
        val before = f.fingerprint()
        val budget = ByteBudget()
        budget.Lease().use {
            val page = f.repo().disk("", it)
            check(page.withheld && page.entries.map { entry -> entry.path } == listOf("notes/tracked", "outside"))
            check(page.text("notes/tracked") == "changed" && budget.used == 9)
        }
        check(before == f.fingerprint())
    }
}
