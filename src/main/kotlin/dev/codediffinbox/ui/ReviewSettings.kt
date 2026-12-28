package dev.codediffinbox.ui

import com.intellij.DynamicBundle
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ThreeState
import com.intellij.util.ui.FormBuilder
import com.intellij.util.xmlb.annotations.Property
import dev.codediffinbox.core.Position
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Snapshot
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.Repository
import dev.codediffinbox.git.ReviewError
import dev.codediffinbox.git.Revision
import dev.codediffinbox.git.baseName
import dev.codediffinbox.msg
import dev.codediffinbox.useLocale
import java.security.MessageDigest
import java.util.HexFormat
import com.intellij.ui.components.JBCheckBox
import com.intellij.openapi.keymap.KeymapUtil
import javax.swing.JComponent
import javax.swing.JPanel

data class Session(val repo: Repository, val mode: Mode, val base: String) {
    val id = digest(repo.common, repo.root, repo.branch, mode.name, baseName(base))
}

internal fun digest(vararg parts: Any): String = HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray())
)

data class Bookmark(
    @field:Property val path: String = "",
    @field:Property val oldPath: String? = null,
    @field:Property val index: Int = 0,
    @field:Property val position: Position? = null,
)

data class History(
    @field:Property val id: String = "",
    @field:Property val ancestor: String = "",
    @field:Property val head: String = "",
    @field:Property val base: String = "",
    @field:Property val fallback: Boolean = false,
    @field:Property val split: Boolean = false,
    @field:Property val recent: List<Bookmark> = emptyList(),
    @field:Property val reviewed: List<String> = emptyList(),
) {
    fun revision() = if (ancestor.isEmpty() || head.isEmpty()) null else Revision(base, ancestor, head, fallback)
}

data class LastTree(@field:Property val common: String = "", @field:Property val path: String = "")

data class Preferences(
    @field:Property val base: String = "",
    @field:Property val checkRemote: Boolean = true,
    @field:Property val flat: Boolean = false,
    @field:Property val sessions: List<History> = emptyList(),
    @field:Property val trees: List<LastTree> = emptyList(),
)

@Service(Service.Level.APP)
@State(
    name = "CodeDiffInboxProgress", storages = [
        Storage(
            "codeDiffInboxProgress.xml",
            roamingType = RoamingType.DISABLED,
            exportable = false,
            useSaveThreshold = ThreeState.NO
        )
    ], exportable = false
)
class ProgressStore : SerializablePersistentStateComponent<Preferences>(Preferences()) {
    // Shared across project windows. Scrolling must never write a stale set of review decisions.
    private class OpenSession {
        val observers = mutableSetOf<(List<String>?) -> Unit>()
        var record: History? = null
        var capture: Any? = null
        var published: Revision? = null
    }

    private val open = mutableMapOf<String, OpenSession>()

    fun startCapture(session: Session): Any = Any().also { open[session.id]?.capture = it }

    fun isCurrent(session: Session, ticket: Any) = open[session.id]?.capture === ticket

    fun observe(session: Session, parent: Disposable, listener: (List<String>?) -> Unit) {
        val group = open.getOrPut(session.id) { OpenSession().apply { record = history(session) } }
        group.observers.add(listener)
        Disposer.register(parent, Disposable {
            group.observers.remove(listener)
            if (group.observers.isEmpty()) open.remove(session.id)
        })
    }

    fun clearPositions() {
        updateState { it.copy(sessions = emptyList(), trees = emptyList()) }
        open.values.toList().forEach { group ->
            group.record = null
            group.capture = null
            group.published = null
            group.observers.toList().forEach { it(null) }
        }
    }

    private fun save(value: History) {
        open[value.id]?.record = value
        updateState { s ->
            s.copy(sessions = listOf(value) + s.sessions.filterNot { it.id == value.id }.take(23))
        }
    }

    private fun publish(history: History, keys: List<String>) {
        if (history.reviewed == keys) return
        save(history.copy(reviewed = keys))
        open[history.id]?.observers?.toList()?.forEach { it(keys) }
    }

    fun setReviewed(session: Session, entry: Entry, done: Boolean): Boolean {
        val stored = history(session)
        val decisions = ReviewedFiles(stored.reviewed)
        if ((entry in decisions) != done && !decisions.toggle(entry)) return false
        publish(stored, decisions.saved)
        return true
    }

    /** A partial capture cannot prove that an older decision is obsolete. */
    fun applySnapshot(session: Session, page: Snapshot, ticket: Any): List<String> {
        val stored = history(session)
        val active = ReviewedFiles(stored.reviewed)
        active.retain(page.entries)
        if (isCurrent(session, ticket) && page.warning == null && !page.withheld && page.failedCount == 0) publish(stored, active.saved)
        return active.saved
    }

    fun setBase(value: String, checkRemote: Boolean = state.checkRemote) {
        updateState { it.copy(base = value.trim(), checkRemote = checkRemote) }
    }

    fun setFlat(value: Boolean) {
        updateState { it.copy(flat = value) }
    }

    fun lastTree(repo: Repository) = state.trees.firstOrNull { it.common == digest(repo.common) }?.path

    fun rememberTree(repo: Repository) {
        val tree = LastTree(digest(repo.common), digest(repo.root))
        updateState { s -> s.copy(trees = listOf(tree) + s.trees.filterNot { it.common == tree.common }.take(31)) }
    }

    fun history(session: Session): History = open[session.id]?.record
        ?: state.sessions.firstOrNull { it.id == session.id } ?: History(id = session.id)

    fun remember(
        session: Session,
        revision: Revision,
        split: Boolean,
        mark: Bookmark?,
        earlier: History,
        adopting: Boolean,
    ): History {
        val stored = history(session)
        val binding = open[session.id]
        if (adopting) binding?.published = revision
        val fixed = revision.takeIf { session.mode == Mode.COMMITTED && mark != null }
        val recent = if (mark == null) earlier.recent else {
            listOf(mark) + earlier.recent.asSequence().filterNot { it.path == mark.path }.take(255).toList()
        }
        val current = History(
            session.id, fixed?.base.orEmpty(), if (mark == null) earlier.head else revision.head,
            fixed?.baseRef.orEmpty(), fixed?.fallback == true, split, recent, stored.reviewed
        )
        if (current == earlier && !adopting) return earlier
        // An older pinned tab may stay open after a second window refreshes the session.
        if (!adopting && binding?.published != null && binding.published != revision) return current
        if (!adopting && binding?.published == null && stored.head.isNotEmpty() && stored.head != revision.head) return current
        // Busy reviews keep a larger in-memory window. Only a compact tail goes to IDE settings.
        val merged = if (mark == null) stored.recent else {
            listOf(mark) + stored.recent.filterNot { it.path == mark.path }.take(23)
        }
        val saved = current.copy(recent = merged)
        if (saved != stored) save(saved)
        return current
    }
}

class ReviewSettings : Configurable {
    init {
        useLocale(DynamicBundle.getLocale())
    }

    private var field: JBTextField? = null
    private var remote: JBCheckBox? = null
    private var clear: JBCheckBox? = null
    private val store get() = service<ProgressStore>()

    override fun getDisplayName() = msg("settings.title")

    override fun createComponent(): JComponent {
        val input = JBTextField(32)
        input.emptyText.text = "origin/master"
        field = input
        val checkRemote = JBCheckBox(msg("settings.remote"), store.state.checkRemote)
        remote = checkRemote
        val clearHistory = JBCheckBox(msg("settings.clear"))
        clear = clearHistory
        val builder = FormBuilder.createFormBuilder()
            .addLabeledComponent(msg("settings.base"), input)
            .addComponentToRightColumn(JBLabel(msg("settings.default")))
            .addComponentToRightColumn(JBLabel(msg("settings.hint")))
            .addComponentToRightColumn(checkRemote)
            .addSeparator()
        for (action in listOf("Committed", "Disk", "Worktrees")) {
            val shortcut = KeymapUtil.getFirstKeyboardShortcutText("dev.codediffinbox.$action")
            builder.addLabeledComponent(msg("settings.$action"), JBLabel(shortcut.ifBlank { msg("settings.no.key") }))
        }
        return builder.addComponentToRightColumn(JBLabel(msg("settings.shortcuts")))
            .addSeparator()
            .addComponentToRightColumn(clearHistory)
            .addComponentToRightColumn(JBLabel(msg("settings.scope")))
            .addComponentFillVertically(JPanel(), 0).panel
    }

    override fun isModified() = field?.text?.trim() != store.state.base ||
        remote?.isSelected != store.state.checkRemote || clear?.isSelected == true

    override fun apply() {
        val value = field?.text ?: return
        try {
            baseName(value)
        } catch (e: ReviewError) {
            throw ConfigurationException(e.message)
        }
        store.setBase(value, remote?.isSelected ?: store.state.checkRemote)
        if (clear?.isSelected == true) {
            clear?.isSelected = false
            store.clearPositions()
        }
    }

    override fun reset() {
        field?.text = store.state.base
        remote?.isSelected = store.state.checkRemote
        clear?.isSelected = false
    }

    override fun disposeUIResources() {
        field = null
        remote = null
        clear = null
    }
}
