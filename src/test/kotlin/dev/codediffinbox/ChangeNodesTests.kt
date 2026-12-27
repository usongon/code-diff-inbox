package dev.codediffinbox

import dev.codediffinbox.git.Change
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Status
import dev.codediffinbox.ui.DirectoryRow
import dev.codediffinbox.ui.FileRow
import dev.codediffinbox.ui.changeNodes
import javax.swing.tree.DefaultMutableTreeNode

private fun change(path: String, old: String? = null) =
    Entry(Change(path, old, if (old == null) Status.MODIFIED else Status.RENAMED, "100644", "100644", null, null))

private fun DefaultMutableTreeNode.rows() =
    preorderEnumeration().asSequence().mapNotNull { (it as DefaultMutableTreeNode).userObject }.toList()

suspend fun Suite.changeNodesTests() {
    val files = listOf(
        change("notepad/src/main/kotlin/org/example/notes/Document.kt", "source/Draft.kt"),
        change("notepad/src/main/kotlin/org/example/notes/ui/Pane.kt"),
        change("notepad/src/test/kotlin/org/example/notes/Document.kt"),
        change("README.md")
    )
    test("文件树压缩单一目录并保留原路径与顺序") {
        val rows = changeNodes(files, "", false).rows()
        val folders = rows.filterIsInstance<DirectoryRow>()
        check(folders.map { it.label } == listOf("notepad", "main/kotlin/org.example.notes", "ui",
            "test/kotlin/org.example.notes")) { folders }
        check(folders[0].path == "notepad/src")
        check(rows.filterIsInstance<FileRow>().map { it.index } == files.indices.toList())
    }
    test("列表仅给重名文件补充区分信息，搜索支持旧路径和包名") {
        val flat = changeNodes(files, "", true).rows().filterIsInstance<FileRow>()
        check("main" in flat[0].hint && "test" in flat[2].hint)
        check(flat[1].hint.isBlank())
        check(changeNodes(files, "draft.kt", true).rows().size == 1)
        check(changeNodes(files, "org.example.notes", true).rows().size == 3)
        check(changeNodes(files, "no matches", false).rows().isEmpty())
    }
}
