package dev.codediffinbox

import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.Content
import dev.codediffinbox.git.FILE_LIMIT
import dev.codediffinbox.git.Status
import dev.codediffinbox.git.WorkspaceFiles
import dev.codediffinbox.git.disk
import dev.codediffinbox.git.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Files

suspend fun Suite.diskTests() {
    test("S 部分暂存、已提交、忽略、净变化、变更后仍保留原快照") {
        val f = Fixture()
        f.write(".gitignore", "*.secret\n")
        f.write("历史", "committed")
        f.commit()
        f.write("base.txt", "staged")
        f.git("add", "base.txt")
        f.write("base.txt", "actual")
        f.write(oddFile, "untracked")
        f.write("empty", "")
        f.write("key.secret", "ignored")
        f.git("rm", "-q", "移除.txt")
        f.write("移除.txt", "rebuilt")
        val before = f.fingerprint()
        val budget = ByteBudget()
        budget.Lease().use { lease ->
            val page = f.repo().disk("", lease)
            check(page.warning == null)
            check(page.entries.size == 6) { page.entries.map { it.path } }
            check(page.entry("历史").bytes == null)
            check(page.entry("移除.txt").status == Status.MODIFIED)
            check(page.load(page.entry("empty")) is Content.Summary)
            check(f.fingerprint() == before)
            f.write("base.txt", "later")
            f.write("历史", "later")
            f.write(oddFile, "later")
            f.write("移除.txt", "remove\n")
            check(page.text("base.txt") == "actual")
            check(page.text("历史") == "committed")
            check(page.text(oddFile) == "untracked")
            check(page.text("移除.txt") == "rebuilt")
            budget.Lease().use { other ->
                check(f.repo().disk("", other).entries.none { it.path == "移除.txt" })
            }
        }
        check(budget.used == 0)
    }

    test("暂存区唯一对象被替换并清理后仍能读取打开时的正文") {
        val f = Fixture()
        f.write("draft.txt", "frozen")
        f.git("add", "draft.txt")
        val id = f.git("rev-parse", ":draft.txt")
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(before == f.fingerprint())
            f.git("rm", "-q", "--cached", "draft.txt")
            f.write("draft.txt", "another")
            Files.move(f.root.resolve(".git/objects/${id.take(2)}/${id.drop(2)}"), f.dir.resolve("moved-object"))
            check(page.text("draft.txt") == "frozen")
        }
    }

    test("已初始化子模块仅显示提交变化，不递归展示子模块内部文件") {
        val f = Fixture()
        val parent = f.root
        val child = Files.createDirectory(parent.resolve("child"))
        f.root = child
        f.git("init", "-q", "-b", "master")
        f.write("note", "before")
        f.commit()
        val first = f.git("rev-parse", "HEAD")
        f.root = parent
        f.git("update-index", "--add", "--cacheinfo", "160000", first, "child")
        f.git("commit", "-qm", "child pointer")
        f.git("update-ref", "refs/remotes/origin/master", "HEAD")
        f.root = child
        f.write("note", "new")
        f.commit()
        val second = f.git("rev-parse", "HEAD")
        f.write("local", "hidden")
        f.root = parent
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val entry = f.repo().disk("", it).entries.single()
            check(entry.path == "child" && entry.change.after == second && entry.change.before == first)
            check(entry.summary?.contains("子模块") == true && entry.bytes == null)
        }
        check(before == f.fingerprint())
    }

    test("S 有冲突标识，正文是磁盘最终状态") {
        val f = Fixture()
        f.write("base.txt", "left\n")
        f.commit()
        f.git("switch", "-q", "-c", "right", "master")
        f.write("base.txt", "right\n")
        f.commit()
        f.git("merge", "feature", success = false)
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entry("base.txt").status == Status.CONFLICT)
            check("<<<<<<<" in page.text("base.txt"))
        }
        check(before == f.fingerprint())
        f.write("base.txt", "base\n")
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entry("base.txt").status == Status.CONFLICT)
            check(page.text("base.txt", false) == "base\n")
            check(page.text("base.txt") == "base\n")
        }
    }

    test("暂存改名后重建原路径，区分相同和不同内容") {
        val f = Fixture()
        f.git("mv", "base.txt", "renamed.txt")
        f.write("base.txt", "base\n")
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entries.single().status == Status.ADDED)
            check(page.text("renamed.txt") == "base\n")
        }
        f.write("base.txt", "rebuilt\n")
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entries.size == 2)
            check(page.text("base.txt", false) == "base\n")
            check(page.text("base.txt") == "rebuilt\n")
        }
    }

    test("旧页占满额度时刷新共享相同内容，末页释放后额度归零") {
        val f = Fixture()
        f.write("shared", "12345")
        val pool = ByteBudget(5)
        val one = pool.Lease()
        pool.Lease().use { two ->
            val old = f.repo().disk("", one)
            val refreshed = f.repo().disk("", two, previous = old)
            check(old.entry("shared").bytes === refreshed.entry("shared").bytes)
            one.close()
            check(pool.used == 5 && refreshed.text("shared") == "12345")
            f.write("shared", "98765")
            pool.Lease().use { three ->
                val newer = f.repo().disk("", three, previous = refreshed)
                check(newer.entry("shared").summary?.contains("额度") == true)
                check(refreshed.text("shared") == "12345")
            }
        }
        check(pool.used == 0)
    }

    test("二进制、非法编码、大对象、符号链接、子模块、祖先链接及路径越界") {
        val f = Fixture()
        Files.write(f.root.resolve("large-history"), ByteArray(FILE_LIMIT + 1) { 32 })
        f.commit()
        f.git("update-index", "--add", "--cacheinfo", "160000", f.git("rev-parse", "HEAD"), "sub")
        f.git("commit", "-qm", "gitlink")
        // 模拟检出后尚未初始化的子模块。工作区里连目录都没有时，新增和删除互相抵消。
        Files.createDirectory(f.root.resolve("sub"))
        check(f.git("diff", "--raw", "--ignore-submodules=dirty", "master", "--").contains("160000"))
        Files.write(f.root.resolve("large"), ByteArray(FILE_LIMIT + 10))
        Files.write(f.root.resolve("bad"), byteArrayOf(-1, 81))
        Files.write(f.root.resolve("binary"), byteArrayOf(1, 0, 2))
        Files.createSymbolicLink(f.root.resolve("link"), f.dir.resolve("outside"))
        Files.createSymbolicLink(f.root.resolve("jump"), f.dir)
        Files.writeString(f.dir.resolve("outside"), "never read")
        val before = f.fingerprint()
        ByteBudget().Lease().use { lease ->
            val page = f.repo().disk("", lease)
            for (name in listOf("bad", "binary", "large", "large-history", "link", "sub")) {
                check(page.load(page.entry(name)) is Content.Summary) { name }
            }
            WorkspaceFiles(f.root).use {
                check(it.capture("jump/outside", lease).bytes == null)
                expectError("不安全") { it.capture("../outside", lease) }
            }
        }
        check(before == f.fingerprint())
    }

    test("过滤器、fsmonitor、textconv 和外部 Diff 都不能执行") {
        val f = Fixture()
        f.write(".gitattributes", "*.txt filter=probe diff=probe\n")
        f.commit()
        for (key in listOf(
            "filter.probe.clean", "filter.probe.process", "core.fsmonitor", "diff.probe.textconv",
            "diff.external", "diff.probe.command"
        )) f.git("config", key, "touch unexpected")
        f.git("config", "filter.probe.required", "true")
        f.write("base.txt", "test\n")
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            check(f.repo().disk("", it).text("base.txt") == "test\n")
        }
        check(f.fingerprint() == before)
    }

    test("并发快照共享字节限额，关闭后归还") {
        val f = Fixture()
        f.write("item", "12345")
        val pool = ByteBudget(5)
        pool.Lease().use { first ->
            pool.Lease().use { second ->
                coroutineScope {
                    val pages = listOf(first, second).map { async { f.repo().disk("", it) } }.map { it.await() }
                    check(pool.used == 5)
                    check(pages.count { it.entry("item").bytes != null } == 1)
                    check(pages.count { it.entry("item").summary?.contains("额度") == true } == 1)
                }
            }
        }
        check(pool.used == 0)
    }

    test("采集中持续同长度改写，变化项不混进快照") {
        val f = Fixture()
        f.write("changing", "0000000")
        val budget = ByteBudget()
        coroutineScope {
            val writer = launch(Dispatchers.IO) {
                var n = 0
                while (isActive) {
                    f.write("changing", (n++).toString().padStart(7, '0'))
                    delay(1)
                }
            }
            try {
                budget.Lease().use {
                    val page = f.repo().disk("", it)
                    check(page.warning != null && page.entry("changing").summary?.contains("已变化") == true)
                }
            } finally {
                writer.cancelAndJoin()
            }
        }
        check(budget.used == 0)
    }

    test("快速取消并发采集后归还额度，无遗留 Git 子进程") {
        val f = Fixture()
        repeat(200) { f.write("jobs/$it", "dirty") }
        val pool = ByteBudget()
        coroutineScope {
            val jobs = List(5) { launch(Dispatchers.IO) { pool.Lease().use { f.repo().disk("", it) } } }
            delay(40)
            jobs.forEach { it.cancel() }
            jobs.forEach { it.join() }
        }
        check(pool.used == 0)
        kotlinx.coroutines.withTimeout(4000L) {
            while (ProcessHandle.current().children().use { it.anyMatch { child -> child.isAlive } }) delay(25)
        }
    }

    test("刷新时未选中文件额度不足也不能替换可读旧快照") {
        val f = Fixture()
        f.write("a", "11111")
        f.write("b", "22222")
        val pool = ByteBudget(10)
        pool.Lease().use { first ->
            val original = f.repo().disk("", first)
            f.write("b", "33333")
            pool.Lease().use { next ->
                val update = f.repo().disk("", next, previous = original)
                check(update.failedCount == 1 && !update.entry("a").failed)
                expectError("额度") { update.checkRefresh(original) }
                check(original.text("b") == "22222" && original.text("a") == "11111")
            }
        }
        check(pool.used == 0)
    }

    test("干净检出也按实际磁盘显示 ident 展开内容") {
        val f = Fixture()
        f.write(".gitattributes", "notes.txt ident\n")
        f.write("notes.txt", "record \$Id\$\n")
        f.commit()
        Files.delete(f.root.resolve("notes.txt"))
        f.git("checkout-index", "-u", "--", "notes.txt")
        val diskText = Files.readString(f.root.resolve("notes.txt")).replace("\r\n", "\n")
        check("\$Id: " in diskText)
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.text("notes.txt") == diskText)
        }
        check(f.fingerprint() == before)
    }

    test("自定义 XDG 目录下的忽略规则不会被绕开") {
        val f = Fixture()
        val xdg = java.nio.file.Path.of(System.getenv("XDG_CONFIG_HOME")).toAbsolutePath()
        check(xdg.parent == f.dir.parent)
        val ignore = Files.createDirectories(xdg.resolve("git")).resolve("ignore")
        Files.writeString(ignore, "*.excluded\n", java.nio.file.StandardOpenOption.CREATE_NEW)
        try {
            f.write("hidden.excluded", "sensitive example")
            f.write("kept", "shown")
            val before = f.fingerprint()
            ByteBudget().Lease().use { check(f.repo().disk("", it).entries.single().path == "kept") }
            check(before == f.fingerprint())
        } finally {
            Files.delete(ignore)
        }
    }

    test("Git 链接占位符仅在文字变化时显示摘要，不读取链接目标") {
        val f = Fixture()
        f.write("pointer", "target")
        val oid = f.git("hash-object", "-w", "pointer")
        f.git("update-index", "--add", "--cacheinfo", "120000", oid, "pointer")
        f.git("commit", "-qm", "symlink entry")
        f.git("update-ref", "refs/remotes/origin/master", "HEAD")
        f.git("config", "core.symlinks", "false")
        Files.delete(f.root.resolve("pointer"))
        f.git("checkout-index", "-u", "--", "pointer")
        check(!Files.isSymbolicLink(f.root.resolve("pointer")))
        val before = f.fingerprint()
        ByteBudget().Lease().use { check(f.repo().disk("", it).entries.isEmpty()) }
        check(before == f.fingerprint())
        f.write("pointer", "another")
        ByteBudget().Lease().use {
            val item = f.repo().disk("", it).entries.single()
            check(item.path == "pointer" && item.summary?.contains("符号链接") == true && item.bytes == null)
        }
    }

    test("旧式 -crlf 明确禁用转换时不遗漏换行变化") {
        val f = Fixture()
        f.write(".gitattributes", "base.txt -crlf\n")
        f.write("base.txt", "base\r\n")
        f.git("config", "core.autocrlf", "true")
        check("base.txt" in f.git("-c", "core.autocrlf=true", "diff", "--name-only", "HEAD", "--", "base.txt"))
        val before = f.fingerprint()
        ByteBudget().Lease().use { check(f.repo().disk("", it).entry("base.txt").bytes != null) }
        check(before == f.fingerprint())
    }

    test("纯改名后的磁盘属性与正文保真") {
        val f = Fixture()
        f.write(".gitattributes", "*.md ident\n")
        f.write("note.md", "item \$Id\$\n")
        f.commit()
        f.git("update-ref", "refs/remotes/origin/master", "HEAD")
        f.git("mv", "note.md", "guide.md")
        f.commit()
        Files.delete(f.root.resolve("guide.md"))
        f.git("checkout-index", "-u", "--", "guide.md")
        val text = Files.readString(f.root.resolve("guide.md")).replace("\r\n", "\n")
        check("\$Id: " in text)
        val before = f.fingerprint()
        ByteBudget().Lease().use {
            val page = f.repo().disk("", it)
            check(page.entry("guide.md").oldPath == "note.md" && page.text("guide.md") == text)
        }
        check(before == f.fingerprint())
    }

    test("二进制和纯换行文件不会耗尽后续文本的快照额度") {
        val f = Fixture()
        f.write(".gitattributes", "*.txt text\n")
        f.write("a.txt", "base\n")
        f.commit()
        f.git("update-ref", "refs/remotes/origin/master", "HEAD")
        f.write("a.txt", "base\r\n")
        Files.write(f.root.resolve("b.bin"), ByteArray(6))
        f.write("z.kt", "code")
        val before = f.fingerprint()
        val pool = ByteBudget(6)
        pool.Lease().use { lease ->
            val page = f.repo().disk("", lease)
            check(page.entries.size == 2 && page.failedCount == 0)
            check(page.entry("b.bin").bytes == null && page.entry("b.bin").summary?.contains("二进制") == true)
            check(page.text("z.kt") == "code" && pool.used == 4)
        }
        check(pool.used == 0 && before == f.fingerprint())
    }
}
