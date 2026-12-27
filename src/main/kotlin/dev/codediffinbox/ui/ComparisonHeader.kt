package dev.codediffinbox.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.Snapshot
import dev.codediffinbox.msg
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Keep worktree identity and version visible independently of transient file navigation. */
internal class ComparisonHeader(
    private val file: ReviewFile,
    toolbar: JComponent,
    switch: (Mode) -> Unit,
    retry: () -> Unit,
    settings: () -> Unit,
    filter: () -> Unit,
) : JPanel(BorderLayout()) {
    private val session = file.session
    private val repo = session.repo
    private val target = textLabel().apply {
        text = visible(repo.name) + "  ·  " + visible(repo.root.fileName?.toString().orEmpty())
        toolTipText = visible(repo.root.toString()) + "  ·  " + visible(repo.name)
    }
    private val versions = textLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val mode = ActionLink(session.mode.title).apply {
        setDropDownLinkIcon()
        toolTipText = msg("review.switch")
        addActionListener {
            val choices = Mode.entries.map { it.title }
            JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
                .setSelectedValue(session.mode.title, true)
                .setItemChosenCallback { choice ->
                    val chosen = Mode.entries.first { it.title == choice }
                    if (chosen != session.mode) switch(chosen)
                }.createPopup().showUnderneathOf(this)
        }
    }
    private val progress = ActionLink("").apply {
        isVisible = false
        addActionListener { filter() }
    }
    private val alert = textLabel()
    private val retryLink = ActionLink(msg("review.retry")).apply { addActionListener { retry() } }
    private val baseLink = ActionLink(msg("review.base")).apply { addActionListener { settings() } }
    private val banner = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.empty(1, 10, 5, 8)
        add(alert, BorderLayout.CENTER)
        add(JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            add(retryLink, BorderLayout.WEST)
            add(baseLink, BorderLayout.EAST)
        }, BorderLayout.EAST)
        isVisible = false
    }

    init {
        add(JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            border = JBUI.Borders.empty(2, 10, 2, 5)
            add(mode, BorderLayout.WEST)
            add(AdaptiveRow(target, versions, 240), BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                add(progress, BorderLayout.CENTER)
                add(toolbar, BorderLayout.EAST)
            }, BorderLayout.EAST)
        }, BorderLayout.CENTER)
        add(banner, BorderLayout.SOUTH)
    }

    fun display(page: Snapshot, base: String, time: String) {
        val head = page.revision.head.take(10)
        val version = if (session.mode == Mode.DISK) "$time  ·  $head" else head
        versions.text = "$base   →   $version"
        versions.toolTipText = "$base   ${page.revision.base} → ${page.revision.head}"
    }

    fun progress(reviewed: Int, total: Int, onlyPending: Boolean, unavailable: Int) {
        progress.isVisible = total > 0
        val eligible = (total - unavailable).coerceAtLeast(0)
        val count = if (onlyPending) msg("files.pending.count", (eligible - reviewed).coerceAtLeast(0))
        else msg("files.reviewed.count", reviewed, eligible)
        progress.text = if (unavailable == 0) count else msg("files.unverifiable", count, unavailable)
        progress.toolTipText = msg(if (onlyPending) "files.show.all" else "files.show.pending")
        progress.icon = if (onlyPending) AllIcons.General.Filter else null
    }

    fun message(text: String?, error: Boolean = false) {
        alert.text = text.orEmpty()
        alert.toolTipText = text
        alert.icon = if (error) AllIcons.General.Warning else AllIcons.General.Information
        retryLink.isVisible = error
        baseLink.isVisible = error
        banner.isVisible = !text.isNullOrEmpty()
    }

    private fun textLabel() = JBLabel().apply { putClientProperty("html.disable", true) }
}
