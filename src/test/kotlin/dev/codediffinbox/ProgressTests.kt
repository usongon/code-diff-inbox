package dev.codediffinbox

import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.Content
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.disk
import dev.codediffinbox.ui.Bookmark
import dev.codediffinbox.ui.History
import dev.codediffinbox.ui.ReviewedFiles
import dev.codediffinbox.ui.changeNodes
import dev.codediffinbox.ui.select
import java.nio.file.Files

suspend fun Suite.progressTests() {
    test("百文件乱序审查、重建已审集合与增量更新相互独立") {
        val f = Fixture()
        repeat(100) { f.write("notes/$it.txt", "line $it") }
        f.commit()
        val page = f.repo().committed("")
        val marks = ReviewedFiles(emptyList())
        repeat(37) { check(marks.toggle(page.entries[it * 11 % 100])) }
        val before = f.fingerprint()
        val stored = History(reviewed = marks.saved, recent = (40..63).map { Bookmark("file $it") })
        check(stored.reviewed.size == 37 && stored.reviewed.none { "notes" in it })
        val after = ReviewedFiles(stored.reviewed)
        after.retain(page.entries)
        check(changeNodes(page.entries, "", true, hideReviewed = after).childCount == 63)
        check(before == f.fingerprint())
        for (index in listOf(0, 11)) f.write(page.entries[index].path, "revised body $index")
        f.commit()
        val updated = f.repo().committed("")
        after.retain(updated.entries)
        check(after.size == 35)
        check(changeNodes(updated.entries, "", true, hideReviewed = after).childCount == 65)
        check(updated.entries[0] !in after && updated.entries[22] in after)
        after.clear()
        check(after.size == 0 && after.saved.isEmpty())
    }

    test("同路径的磁盘新内容不能继承已审，失败数据不能标记") {
        val f = Fixture()
        f.write("note", "today")
        val marks = ReviewedFiles(emptyList())
        ByteBudget().Lease().use {
            val item = f.repo().disk("", it).entry("note")
            check(marks.toggle(item) && item in marks)
        }
        ByteBudget(0).Lease().use {
            val failed = f.repo().disk("", it).entry("note")
            check(failed.failed && !marks.toggle(failed))
        }
        f.write("note", "other")
        ByteBudget().Lease().use {
            val updated = f.repo().disk("", it)
            marks.retain(updated.entries)
            check(marks.size == 0)
        }
    }

    test("首文件缺失对象保留完整清单并允许继续审查") {
        val f = Fixture()
        f.write("first", "missing example")
        f.write("second", "still available")
        f.commit()
        val id = f.git("rev-parse", "HEAD:first")
        Files.move(f.root.resolve(".git/objects/${id.take(2)}/${id.drop(2)}"), f.dir.resolve("aside"))
        val before = f.fingerprint()
        val page = f.repo().committed("")
        val first = page.select(History(), null, null)
        check(page.entries.size == 2 && first.unavailable && first.content is Content.Summary)
        check(page.select(History(), 1, page).content is Content.Text)
        check(page.text("second") == "still available")
        check(before == f.fingerprint())
    }
}
