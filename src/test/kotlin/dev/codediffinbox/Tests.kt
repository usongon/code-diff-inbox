package dev.codediffinbox

import dev.codediffinbox.core.Lines
import dev.codediffinbox.core.Position
import dev.codediffinbox.git.Content
import dev.codediffinbox.git.Repository
import dev.codediffinbox.git.ReviewError
import dev.codediffinbox.git.Status
import dev.codediffinbox.git.baseName
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.disk
import dev.codediffinbox.git.load
import dev.codediffinbox.git.sourcePath
import kotlinx.coroutines.runBlocking
import java.nio.file.Files

class Suite {
    var passed = 0
    suspend fun test(name: String, run: suspend () -> Unit) {
        print("$name … ")
        run()
        println("通过")
        passed++
    }
}

suspend fun expectError(key: String, run: suspend () -> Unit) {
    try {
        run()
    } catch (e: ReviewError) {
        check(key in e.message.orEmpty()) { e.toString() }
        return
    }
    error("未抛出预期错误 $key")
}

fun main(args: Array<String>) = runBlocking {
    if (args.firstOrNull() == "bench") return@runBlocking benchmark()
    val suite = Suite()
    suite.test("基准前进、已推送、净变化、固定历史及只读") {
        val f = Fixture()
        f.write("base.txt", "feature\n")
        f.git("mv", "移除.txt", oddName)
        f.write("empty", "")
        f.commit()
        f.git("update-ref", "refs/remotes/origin/feature", "HEAD")
        f.git("switch", "-q", "master")
        f.write("master.txt", "new\n")
        f.commit()
        f.git("update-ref", "refs/remotes/origin/master", "HEAD")
        f.git("switch", "-q", "feature")
        f.write("base.txt", "staged\n")
        f.git("add", "base.txt")
        f.write("base.txt", "disk\n")
        f.write("untracked", "hidden from D")
        val before = f.fingerprint()
        val page = f.repo().committed("")
        check(page.entries.size == 3)
        check(page.text("base.txt", false) == "base\n")
        check(page.text("base.txt") == "feature\n")
        check(page.entry(oddName).oldPath == "移除.txt")
        check(page.load(page.entry("empty")) is Content.Summary)
        check(f.fingerprint() == before)
        f.commit("later")
        check(f.repo().committed("", page.revision).text("base.txt") == "feature\n")
        check(page.text("base.txt") == "feature\n")
        f.git("merge", "--no-edit", "master")
        val merged = f.repo().committed("")
        check(merged.entries.none { it.path == "master.txt" })
        check(merged.text("base.txt") == "disk\n")
        f.git("rm", "-q", "base.txt")
        f.commit()
        check(f.repo().committed("").entry("base.txt").status == Status.REMOVED)
    }
    suite.test("本地回退、空差异、无基准、游离、非法基准及无共同祖先") {
        val f = Fixture()
        f.git("update-ref", "-d", "refs/remotes/origin/master")
        val page = f.repo().committed("")
        check(page.entries.isEmpty() && page.revision.fallback)
        f.git("branch", "-D", "master")
        expectError("没有 origin/master") { f.repo().committed("") }
        expectError("请输入") { baseName("--output=/tmp/example") }
        f.git("switch", "--detach")
        check(f.repo().committed("feature").entries.isEmpty() && f.repo().name.contains("游离"))
        f.git("switch", "--orphan", "orphan")
        f.write("other", "x")
        f.commit()
        expectError("共同祖先") { f.repo().committed("feature") }
    }
    suite.test("W 的特殊路径、嵌套工作树、锁定及失效目录") {
        val f = Fixture()
        val external = f.tree(oddTree)
        f.git("worktree", "lock", external.toString())
        val nested = f.tree("主 仓库/sub/review", "nested")
        val stale = f.tree("missing", "stale")
        Files.move(stale, f.dir.resolve("moved"))
        val before = f.fingerprint()
        val repos = f.repo().worktrees()
        check(repos.size == 3)
        val locked = repos.single { it.path == external }
        check(locked.locked && locked.unavailable == null)
        check(f.repo().select(locked).committed("").entries.isEmpty())
        check(Repository.discover(nested.resolve("base.txt"))?.root == nested)
        check(repos.single { it.path == stale }.unavailable != null)
        check(before == f.fingerprint())
    }
    suite.test("跳转只使用审查工作树中改名后的普通文件，拒绝失效路径和切换后的分支") {
        val f = Fixture()
        val other = f.tree(oddTree)
        f.root = other
        f.git("mv", "base.txt", oddName)
        f.git("rm", "-q", "移除.txt")
        f.write("sub/file.kt", "sample")
        f.commit()
        val page = f.repo().committed("")
        val renamed = page.entry(oddName)
        val nested = page.entry("sub/file.kt")
        f.write("base.txt", "old name reused")
        f.write("移除.txt", "unrelated")
        check(page.repo.sourcePath(renamed) == other.resolve(oddName))
        check(!page.entry("移除.txt").hasSource)
        expectError("无法打开源文件") { page.repo.sourcePath(page.entry("移除.txt")) }
        Files.delete(other.resolve(oddName))
        expectError("无法打开源文件") { page.repo.sourcePath(renamed) }
        Files.createSymbolicLink(other.resolve(oddName), f.main.resolve("base.txt"))
        expectError("无法打开源文件") { page.repo.sourcePath(renamed) }
        Files.move(other.resolve("sub"), f.main.resolve("sub"))
        Files.createSymbolicLink(other.resolve("sub"), f.main.resolve("sub"))
        expectError("无法打开源文件") { page.repo.sourcePath(nested) }
        f.git("switch", "-q", "-c", "different")
        expectError("已切换") { page.repo.sourcePath(nested) }
    }
    suite.test("位置按邻近上下文平移，整段消失不虚报匹配") {
        val text = (1..1200).joinToString("\n") { "item $it" }
        val mark = Position(line = 613, context = Lines(text).context(613))
        check(Lines("new\n".repeat(80) + text).locate(mark) == 693)
        check(Lines("other\n".repeat(1300)).locate(mark) == null)
        val empty = Position(line = 2, context = Lines("a\nb\n\nc\nd").context(2))
        check(Lines("x\ny\n\nz\nw").locate(empty) == null)
    }
    suite.test("文件链接归属原仓库、工作树登记被换成链接、切分支的身份校验") {
        val f = Fixture()
        val repo = f.repo()
        val other = f.tree("another")
        val gone = f.tree("gone", "gone")
        val record = repo.worktrees().single { it.path == gone }
        Files.createSymbolicLink(f.root.resolve("pointer"), other.resolve("base.txt"))
        check(Repository.discover(f.root.resolve("pointer")) == repo)
        Files.move(gone, f.dir.resolve("moved"))
        Files.createSymbolicLink(gone, other)
        expectError("目标目录") { repo.select(record) }
        f.git("switch", "master")
        expectError("已切换") { repo.committed("") }
    }
    suite.test("W 选择时分支已切换，禁止按过期的分支名打开其他分支") {
        val f = Fixture()
        val repo = f.repo()
        f.root = f.tree("another")
        val selected = repo.worktrees().single()
        f.write("later", "same branch")
        f.commit()
        check(repo.select(selected).head() != selected.head)
        f.git("switch", "-q", "-c", "switched")
        expectError("分支已变化") { repo.select(selected) }
        f.git("switch", "--detach")
        val detached = repo.worktrees().single()
        check(repo.select(detached).name.contains("游离"))
        f.git("switch", "--detach", "master")
        expectError("分支已变化") { repo.select(detached) }
    }
    suite.test("空仓库与浅克隆历史不全显示不同提示") {
        val f = Fixture()
        f.write("new", "feature")
        f.commit()
        f.git(
            "clone", "-q", "--no-local", "--depth=1", "--no-single-branch",
            f.root.toUri().toString(), f.dir.resolve("shallow").toString()
        )
        f.root = f.dir.resolve("shallow")
        expectError("浅克隆") { f.repo().committed("") }
        f.root = Files.createDirectory(f.dir.resolve("empty"))
        f.git("init", "-q", "-b", "master")
        expectError("尚无提交") { f.repo().committed("") }
    }
    suite.test("历史对象消失后拒绝读取更新的工作区或隐式获取") {
        val f = Fixture()
        f.write("old", "saved object")
        f.commit()
        val page = f.repo().committed("")
        f.write("old", "new version")
        val id = f.git("rev-parse", "HEAD:old")
        val loose = f.root.resolve(".git/objects/${id.take(2)}/${id.drop(2)}")
        Files.move(loose, f.dir.resolve("quarantined"))
        val before = f.fingerprint()
        expectError("不可用") { page.load(page.entry("old")) }
        check(f.fingerprint() == before)
    }
    suite.test("reftable 的分支、工作树、游离 HEAD 和会话身份互不串用") {
        val f = Fixture(refs = "reftable")
        val old = f.repo()
        check(old.name == "feature")
        f.write("new", "version")
        f.commit()
        val path = f.tree("other root", "peer")
        val before = f.fingerprint()
        val selected = old.select(old.worktrees().single())
        check(selected.root == path && selected.name == "peer")
        check(selected.committed("").text("new") == "version")
        dev.codediffinbox.git.ByteBudget().Lease().use {
            check(selected.disk("", it).text("new") == "version")
        }
        check(before == f.fingerprint())
        f.git("switch", "-q", "-c", "different")
        expectError("已切换") { old.checkIdentity() }
        check(f.repo().name == "different")
        f.git("switch", "--detach", "master")
        check(f.repo().branch == f.git("rev-parse", "HEAD"))
    }
    suite.remoteBaseTests()
    suite.diskTests()
    suite.indexTests()
    suite.selectionTests()
    suite.progressTests()
    suite.changeNodesTests()
    println("共通过 ${suite.passed} 项")
}
