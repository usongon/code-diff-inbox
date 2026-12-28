package dev.codediffinbox.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import dev.codediffinbox.git.Entry
import dev.codediffinbox.msg
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent

/** Use the original Git name rather than the rendered, possibly compacted tree label. */
internal fun JComponent.installPathMenu(openSource: (Entry) -> Unit, resolve: (MouseEvent) -> Entry?) {
    addMouseListener(object : MouseAdapter() {
        override fun mousePressed(e: MouseEvent) = showMenu(e)
        override fun mouseReleased(e: MouseEvent) = showMenu(e)

        private fun showMenu(e: MouseEvent) {
            if (!e.isPopupTrigger) return
            val entry = resolve(e) ?: return
            val actions = DefaultActionGroup(GoToSourceAction({ entry }, openSource))
            actions.addSeparator()
            fun copy(label: String, path: String) {
                actions.add(object : DumbAwareAction(label) {
                    override fun actionPerformed(e: AnActionEvent) {
                        CopyPasteManager.getInstance().setContents(StringSelection(path))
                    }
                })
            }
            copy(msg("files.copy.path"), entry.path)
            entry.oldPath?.let { copy(msg("files.copy.old.path"), it) }
            ActionManager.getInstance().createActionPopupMenu("CodeDiffInbox.File", actions)
                .component.show(this@installPathMenu, e.x, e.y)
            e.consume()
        }
    })
}
