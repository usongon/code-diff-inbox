package dev.codediffinbox

import dev.codediffinbox.core.Lines
import dev.codediffinbox.core.Position
import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.disk
import dev.codediffinbox.ui.Bookmark
import dev.codediffinbox.ui.History
import dev.codediffinbox.ui.select
import java.nio.file.Files

suspend fun Suite.selectionTests() {
    test("刷新跟随改名并插入行的已提交文件，忽略同内容的旧文件") {
        val f = Fixture()
        val body = (1..600).joinToString("\n") { "stable context $it" }
        f.write("A", body)
        f.write("B", body)
        f.commit()
        val original = f.repo().committed("")
        val history = History(
            head = original.revision.head, recent = listOf(
                Bookmark("A", position = Position(line = 200, context = Lines(body).context(200)))
            )
        )
        f.git("mv", "A", "new")
        f.write("new", "new\n".repeat(80) + body)
        f.commit()
        val current = f.repo().committed("")
        val selected = current.select(history, null, original)
        check(current.entries[selected.index].path == "new")
        check(selected.position?.line == 280 && selected.notice == null)
        f.git("rm", "new")
        f.commit()
        val removed = f.repo().committed("").select(history, null, original)
        check(removed.notice?.contains("相邻文件") == true && removed.position == null)
    }

    test("未暂存的改名拆为删除与未跟踪时，刷新定位到新文件") {
        val f = Fixture()
        f.write("base.txt", "local modified\n")
        f.write("duplicate.txt", "local modified\n")
        val pool = ByteBudget()
        pool.Lease().use { first ->
            val original = f.repo().disk("", first)
            Files.move(f.root.resolve("base.txt"), f.root.resolve("renamed.txt"))
            pool.Lease().use { next ->
                val page = f.repo().disk("", next, previous = original)
                val selected = page.select(History(recent = listOf(Bookmark("base.txt"))), null, original)
                check(page.entries[selected.index].path == "renamed.txt")
                check(selected.notice == null)
            }
        }
        check(pool.used == 0)
    }

    test("二次改名且旧路径被重建，刷新与重开都跟随实际目标文件") {
        val f = Fixture()
        f.git("mv", "base.txt", "second.txt")
        f.commit()
        val original = f.repo().committed("")
        val mark = History(head = original.revision.head, recent = listOf(Bookmark("second.txt", "base.txt")))
        f.git("mv", "second.txt", "third.txt")
        f.write("base.txt", "new implementation")
        f.commit()
        val page = f.repo().committed("")
        check(page.entries[page.select(mark, null, original).index].path == "third.txt")
        ByteBudget().Lease().use { lease ->
            val disk = f.repo().disk("", lease)
            check(disk.entries[disk.select(mark, null, null).index].path == "third.txt")
        }
    }

    test("改名后又重建中间文件，跟随原改动的唯一来源") {
        val f = Fixture()
        f.git("mv", "base.txt", "middle.txt")
        f.commit()
        val earlier = f.repo().committed("")
        val mark = History(head = earlier.revision.head, recent = listOf(Bookmark("middle.txt", "base.txt")))
        f.git("mv", "middle.txt", "final.txt")
        f.write("middle.txt", "independent body")
        f.commit()
        val page = f.repo().committed("")
        check(page.entries[page.select(mark, null, earlier).index].path == "final.txt")
        check(page.entries[page.select(mark, null, null).index].path == "final.txt")
    }
}
