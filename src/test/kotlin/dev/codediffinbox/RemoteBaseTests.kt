package dev.codediffinbox

import dev.codediffinbox.git.DEFAULT_BASE
import dev.codediffinbox.git.baseChange
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.updatedBase
import java.io.IOException
import java.nio.file.Files

private fun Fixture.remote(name: String = "origin") {
    val path = dir.resolve("远端 $name.git").toString()
    git("clone", "--bare", "-q", "--no-hardlinks", ".", path)
    git("remote", "add", name, path)
}

suspend fun Suite.remoteBaseTests() {
    test("没有远端、基准相同、本地领先或配置标签时无需同步") {
        val f = Fixture()
        val repo = f.repo()
        check(repo.baseChange("") == null)
        f.remote()
        check(repo.baseChange("") == null)
        f.write("local.txt", "local")
        f.commit()
        f.git("branch", "-f", "master", "HEAD")
        f.git("tag", "release")
        check(repo.baseChange("master") == null)
        check(repo.baseChange("refs/tags/release") == null)
    }
    test("未拉取的远端提交只能判定有变化，检查不修改任何仓库或工作树") {
        val f = Fixture()
        f.remote()
        val repo = f.repo()
        val peer = f.dir.resolve("peer")
        f.git("clone", "-q", f.dir.resolve("远端 origin.git").toString(), peer.toString())
        f.root = peer
        f.write("new.txt", "remote")
        f.commit()
        f.git("push", "origin", "HEAD:master")
        val remote = f.git("rev-parse", "HEAD")
        f.root = f.main
        val before = f.fingerprint()
        val change = checkNotNull(repo.baseChange(""))
        check(change.remoteId == remote && !change.behind && change.localRef == DEFAULT_BASE)
        check(repo.updatedBase("", change) == null)
        check(repo.committed("").entries.isEmpty())
        check(f.fingerprint() == before)
        f.git("fetch", "-q", "origin")
        check(repo.updatedBase("", change) == DEFAULT_BASE && repo.baseChange("") == null)
    }
    test("本地 master 回退、工作树及同步后按新跟踪引用重新计算共同祖先") {
        val f = Fixture()
        f.remote()
        val peer = f.tree("other")
        f.write("new.txt", "remote")
        f.commit()
        f.git("push", "origin", "HEAD:master")
        f.git("update-ref", "-d", DEFAULT_BASE)
        val repo = f.repo()
        val old = repo.committed("").revision
        val change = checkNotNull(repo.baseChange(""))
        check(change.behind && change.localRef == "refs/heads/master" && old.fallback)
        f.root = peer
        check(f.repo().baseChange("") == change)
        f.root = f.main
        f.git("fetch", "-q", "origin")
        val ref = checkNotNull(repo.updatedBase("", change))
        check(ref == DEFAULT_BASE && repo.updatedBase("master", change) == ref)
        check(repo.committed(ref).entries.isEmpty())
        check(repo.committed("", old).entries.single().path == "new.txt")
        check(f.git("rev-parse", "master") == change.localId)
    }
    test("自定义远端、不同名的上游与已分叉的主干") {
        val f = Fixture()
        f.remote("upstream")
        f.git("fetch", "-q", "upstream")
        f.git("branch", "--track", "main", "upstream/master")
        f.write("remote.txt", "first")
        f.commit()
        f.git("push", f.dir.resolve("远端 upstream.git").toString(), "HEAD:master")
        val repo = f.repo()
        val change = checkNotNull(repo.baseChange("main"))
        check(change.behind && change.remoteBranch == "upstream/master")
        check(repo.baseChange("refs/remotes/upstream/master")?.behind == true)
        f.git("switch", "-q", "-c", "fork", "master")
        f.write("fork.txt", "second")
        f.commit()
        f.git("branch", "-f", "main", "HEAD")
        check(f.repo().baseChange("main")?.behind == false)
    }
    test("远端不可用或使用外部传输命令时保留本地审查，禁用远端助手") {
        val f = Fixture()
        val repo = f.repo()
        val marker = f.dir.resolve("helper")
        f.git("remote", "add", "origin", f.dir.resolve("missing").toString())
        f.git("config", "protocol.ext.allow", "always")
        for (url in listOf(f.dir.resolve("missing").toString(), "ext::touch $marker")) {
            f.git("remote", "set-url", "origin", url)
            try {
                repo.baseChange("")
                error("远端检查应失败")
            } catch (_: IOException) {
                check(!Files.exists(marker))
                check(repo.committed("").entries.isEmpty())
            }
        }
    }
}
