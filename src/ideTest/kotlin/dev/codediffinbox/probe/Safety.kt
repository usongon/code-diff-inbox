package dev.codediffinbox.probe

import com.intellij.openapi.actionSystem.ActionGroupWrapper
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import dev.codediffinbox.ui.GoToSourceAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal suspend fun fingerprint(root: Path) = withContext(Dispatchers.IO) {
    val files = sortedMapOf<String, String>()
    for (name in listOf("project", "审查 分支")) {
        val tree = root.resolve(name)
        Files.walk(tree).use { paths ->
            paths.filter { !it.startsWith(tree.resolve(".idea")) && Files.isRegularFile(it) }.forEach {
                val bytes = Files.readAllBytes(it)
                files[root.relativize(it).toString()] = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes)
                )
            }
        }
    }
    files
}

/** 所有编辑命令只定向到已核对的临时查看器，绝不向系统级焦点发送按键。 */
internal suspend fun verifyReadOnly(root: Path, editors: List<EditorEx>, log: (String) -> Unit) {
    val before = fingerprint(root)
    val manager = ActionManager.getInstance()
    check(editors.isNotEmpty())
    for (editor in editors) {
        check(editor.isViewer && !editor.document.isWritable)
        check(FileDocumentManager.getInstance().getFile(editor.document)?.isInLocalFileSystem != true)
        val original = editor.document.text
        val component = editor.contentComponent
        val click = MouseEvent(
            component, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(),
            0, 60, 40, 1, true, MouseEvent.BUTTON3
        )
        val popup = editor.getPopupActionGroup(EditorMouseEvent(editor, click, EditorMouseEventArea.EDITING_AREA))
        val group = if (popup is ActionGroupWrapper) popup.delegate else popup
        val items = (group as DefaultActionGroup).childActionsOrStubs
        check(items.first() is GoToSourceAction && items[1] is Separator)
        val ids = items.drop(2).map { manager.getId(it) }
        check(ids == listOf(IdeActions.ACTION_COPY, IdeActions.ACTION_SELECT_ALL, IdeActions.ACTION_FIND)) { ids }
        val ctx = editor.dataContext
        TypedAction.getInstance().actionPerformed(editor, 'Q', ctx)
        for (id in listOf(IdeActions.ACTION_EDITOR_DELETE, IdeActions.ACTION_EDITOR_BACKSPACE)) {
            EditorActionManager.getInstance().getActionHandler(id).execute(editor, editor.caretModel.currentCaret, ctx)
        }
        for (id in listOf(
            IdeActions.ACTION_PASTE,
            IdeActions.ACTION_DELETE,
            IdeActions.ACTION_UNDO,
            IdeActions.ACTION_REDO
        )) {
            manager.tryToExecute(manager.getAction(id), null, component, "CodeDiffInbox.Test", true)
        }
        delay(180)
        check(original == editor.document.text && editor.isViewer && !editor.document.isWritable)
    }
    val after = fingerprint(root)
    check(before == after) { (before.keys + after.keys).filter { before[it] != after[it] } }
    log("readonly editors=${editors.size}, input/delete/backspace/paste/undo/redo, popup, files=${after.size}")
}

internal suspend fun commitAtTop(root: Path) = withContext(Dispatchers.IO) {
    val project = root.resolve("project")
    val path = project.resolve("File17.kt")
    check(Files.isDirectory(project.resolve(".git")) && path.toRealPath().startsWith(root))
    val rows = (1..80).joinToString("") { "// new $it\n" }
    Files.writeString(path, rows + Files.readString(path))
    val process = ProcessBuilder(
        dev.codediffinbox.git.SystemGit.path.toString(), "-C", project.toString(), "-c", "user.name=Test",
        "-c", "user.email=test@example.invalid", "-c", "core.hooksPath=$root/no-hooks",
        "commit", "-qm", "80 lines from agent", "--", "File17.kt"
    ).start()
    check(process.waitFor() == 0)
}

internal suspend fun changeBaseVisibility(root: Path, visible: Boolean) = withContext(Dispatchers.IO) {
    val project = root.resolve("project")
    check(Files.isDirectory(project.resolve(".git")) && project.toRealPath().startsWith(root))
    fun git(vararg options: String) {
        val process = ProcessBuilder(
            dev.codediffinbox.git.SystemGit.path.toString(), "-C", project.toString(), "-c", "core.hooksPath=$root/no-hooks",
            *options
        ).start()
        check(process.waitFor() == 0)
    }
    if (visible) {
        git("branch", "-m", "baseline-hidden", "master")
        git("update-ref", "refs/remotes/origin/master", "master")
    } else {
        git("update-ref", "-d", "refs/remotes/origin/master")
        git("branch", "-m", "master", "baseline-hidden")
    }
}
