package dev.codediffinbox.ui

import dev.codediffinbox.git.Change
import dev.codediffinbox.git.Entry
import javax.swing.tree.DefaultMutableTreeNode

internal sealed interface TreeItem

/** 换模型时 Swing 仍会绘制旧行。节点只保存元数据，绘制时无需访问新清单和文件内容。 */
internal data class FileRow(
    val index: Int,
    val name: String,
    val change: Change,
    val summary: Boolean,
    val hint: String = "",
) : TreeItem {
    override fun toString() = name
}

internal data class DirectoryRow(val path: String, val label: String) {
    override fun toString() = label
}

private class Folder(val path: String) : TreeItem {
    private val directories = HashMap<String, Folder>()
    val children = ArrayList<TreeItem>()

    fun subfolder(name: String, file: String, end: Int) = directories.getOrPut(name) {
        Folder(file.substring(0, end)).also { children.add(it) }
    }
}

internal fun changeNodes(
    entries: List<Entry>,
    query: String,
    flat: Boolean,
    hints: Map<Int, String> = if (flat) duplicateHints(entries) else emptyMap(),
    hideReviewed: ReviewedFiles? = null,
): DefaultMutableTreeNode {
    val root = DefaultMutableTreeNode()
    val folders = Folder("")
    val files = ArrayList<FileRow>()
    val term = query.trim()
    fun matches(path: String) = path.contains(term, true) ||
            ('.' in term && path.replace('/', '.').contains(term, true))

    for ((index, entry) in entries.withIndex()) {
        if (hideReviewed != null && entry in hideReviewed) continue
        if (!matches(entry.path) && entry.oldPath?.let(::matches) != true) continue
        val path = entry.path.trimEnd('/')
        val leaf = FileRow(index, path.substringAfterLast('/'), entry.change, entry.summary != null)
        if (flat) {
            files.add(leaf)
            continue
        }
        var parent = folders
        var start = 0
        while (true) {
            val end = path.indexOf('/', start)
            if (end < 0) break
            parent = parent.subfolder(path.substring(start, end), path, end)
            start = end + 1
        }
        parent.children.add(leaf)
    }
    if (flat) {
        for (file in files) {
            val row = hints[file.index]?.let { file.copy(hint = it) } ?: file
            root.add(DefaultMutableTreeNode(row, false))
        }
    } else {
        appendChildren(root, folders)
    }
    return root
}

private fun appendChildren(node: DefaultMutableTreeNode, parent: Folder) {
    for (item in parent.children) {
        if (item is FileRow) {
            node.add(DefaultMutableTreeNode(item, false))
            continue
        }
        var end = item as Folder
        while (end.children.size == 1) {
            val child = end.children.first() as? Folder ?: break
            end = child
        }
        val relative = end.path.removePrefix(parent.path).trimStart('/')
        val label = folderLabel(relative, end)
        val child = DefaultMutableTreeNode(DirectoryRow(end.path, label))
        node.add(child)
        appendChildren(child, end)
    }
}

private val sourceRoot = Regex("""(?:^|/)(?:main|test)/(?:java|kotlin|scala|groovy)/""")

private fun folderLabel(relative: String, folder: Folder): String {
    if (relative.endsWith("/src") && folder.children.all {
            it is Folder && (it.path.endsWith("/main") || it.path.endsWith("/test"))
        }) {
        return relative.removeSuffix("/src")
    }
    val start = sourceRoot.find(relative)?.range?.last?.plus(1) ?: return relative
    return relative.take(start) + relative.drop(start).replace('/', '.')
}

/** 去掉同名文件共有的目录前缀和后缀，优先露出 main/test 等真正能区分文件的部分。 */
internal fun duplicateHints(files: List<Entry>): Map<Int, String> {
    val hints = HashMap<Int, String>()
    for (group in files.withIndex().groupBy { it.value.path.substringAfterLast('/') }.values) {
        if (group.size < 2) continue
        val dirs = group.map { it.value.path.substringBeforeLast('/', ".").split('/') }
        val limit = dirs.minOf { it.size } - 1
        var prefix = 0
        var suffix = 0
        while (prefix < limit && dirs.all { it[prefix] == dirs.first()[prefix] }) prefix++
        while (prefix + suffix < limit) {
            val name = dirs.first()[dirs.first().lastIndex - suffix]
            if (dirs.any { it[it.lastIndex - suffix] != name }) break
            suffix++
        }
        group.forEachIndexed { index, file ->
            val path = dirs[index]
            hints[file.index] = path.subList(prefix, path.size - suffix).joinToString("/")
        }
    }
    return hints
}

/** 按实际字体从中间省略，优先保留开头和扩展名。按码点切分，避免截断代理对。 */
internal inline fun clipMiddle(text: String, available: Int, width: (String) -> Int): String {
    if (width(text) <= available) return text
    if (width("…") > available) return ""
    var low = 0
    var high = text.codePointCount(0, text.length)
    var result = "…"
    while (low < high) {
        val count = (low + high + 1) / 2
        val tail = maxOf(count / 3, minOf(6, count / 2))
        val left = text.offsetByCodePoints(0, count - tail)
        val right = text.offsetByCodePoints(text.length, -tail)
        val candidate = text.take(left) + "…" + text.substring(right)
        if (width(candidate) <= available) {
            result = candidate
            low = count
        } else high = count - 1
    }
    return result
}
