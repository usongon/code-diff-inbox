package dev.codediffinbox.ui

import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.codediffinbox.git.BaseChange
import dev.codediffinbox.git.baseChange
import dev.codediffinbox.git.updatedBase
import dev.codediffinbox.msg
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.io.IOException
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

internal data class ReviewBase(val ref: String, val fresh: Boolean = false, val notice: String? = null)

/** The choice stays attached to the requesting tab if the user switches away during the query. */
internal class BaseCheck : JPanel(GridBagLayout()) {
    private val choice = CompletableDeferred<Boolean>()
    private val row = GridBagConstraints().apply {
        gridx = 0
        weightx = 1.0
        insets = JBUI.insets(4, 10)
    }

    private fun display(vararg rows: JComponent) {
        removeAll()
        for (component in rows) add(component, row)
        revalidate()
        repaint()
    }

    private fun buttons(sync: Boolean) = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        if (sync) add(JButton(msg("base.sync")).apply {
            addActionListener { choice.complete(true) }
        }, BorderLayout.WEST)
        add(JButton(msg("base.local")).apply { addActionListener { choice.complete(false) } }, BorderLayout.EAST)
    }

    private suspend fun check(session: Session): BaseChange? = coroutineScope {
        val scan = async(Dispatchers.IO) { session.repo.baseChange(session.base) }
        val slow = launch {
            delay(250)
            display(JBLabel(msg("base.checking")), buttons(sync = false))
        }
        try {
            select<BaseChange?> {
                scan.onAwait { it }
                choice.onAwait { null }
            }
        } finally {
            slow.cancel()
            scan.cancel()
        }
    }

    suspend fun choose(session: Session, update: suspend () -> Boolean): ReviewBase {
        display(JBLabel(msg("base.checking")))
        val change = try {
            check(session)
        } catch (_: IOException) {
            return ReviewBase(session.base, notice = msg("base.offline"))
        } ?: return ReviewBase(session.base, fresh = choice.isCompleted)

        val key = if (change.behind) "base.behind" else "base.changed"
        val title = msg(key, visible(change.remoteBranch), change.localId.take(10), change.remoteId.take(10))
        display(JBLabel(title).apply {
            icon = AllIcons.General.Warning
            toolTipText = title
            minimumSize = Dimension(10, preferredSize.height)
        }, JBLabel(msg("base.scope")).apply {
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = text
            minimumSize = Dimension(10, preferredSize.height)
        }, buttons(sync = true))
        if (!choice.await()) return ReviewBase(session.base, fresh = true)

        display(JBLabel(msg("base.updating")))
        if (update()) {
            val ref = withContext(Dispatchers.IO) { session.repo.updatedBase(session.base, change) }
            if (ref != null) return ReviewBase(ref, fresh = true)
        }
        return ReviewBase(session.base, fresh = true, notice = msg("base.not.updated"))
    }
}
