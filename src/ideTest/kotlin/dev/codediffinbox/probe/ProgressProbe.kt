package dev.codediffinbox.probe

import com.intellij.openapi.util.Disposer
import dev.codediffinbox.git.Change
import dev.codediffinbox.git.Entry
import dev.codediffinbox.git.Mode
import dev.codediffinbox.git.Revision
import dev.codediffinbox.git.Snapshot
import dev.codediffinbox.git.Status
import dev.codediffinbox.ui.Bookmark
import dev.codediffinbox.ui.History
import dev.codediffinbox.ui.ProgressStore
import dev.codediffinbox.ui.Session

/** Two independent editor histories sharing the same real application component. */
internal fun verifySharedProgress(session: Session, log: (String) -> Unit) {
    val state = ProgressStore()
    val owner = Disposer.newDisposable()
    val old = Revision("main", "1".repeat(40), "2".repeat(40))
    val current = old.copy(head = "3".repeat(40))
    val item = Entry(Change("report.md", null, Status.ADDED, "000000", "100644", null, "b".repeat(40)))
    val second = Entry(Change("other.md", null, Status.ADDED, "000000", "100644", null, "a".repeat(40)))
    val bookmark = Bookmark(item.path)
    var eventsA = 0
    var eventsB = 0
    try {
        state.observe(session, owner) { eventsA++ }
        state.observe(session.copy(), owner) { eventsB++ }
        var a = state.remember(session, old, false, bookmark, History(session.id), true)
        check(state.setReviewed(session, item, true))
        val b = state.history(session)
        check(b.reviewed.size == 1)
        check(state.setReviewed(session, item, false))
        state.remember(session.copy(), old, true, Bookmark(second.path), b, false)
        check(state.history(session).reviewed.isEmpty())
        a = state.remember(session, current, false, bookmark, a, true)
        check(state.setReviewed(session, second, true))
        state.remember(session, old, true, bookmark, b, false)
        check(state.history(session).head == current.head)
        val slow = state.startCapture(session)
        val latest = state.startCapture(session.copy())
        check(!state.isCurrent(session, slow) && state.isCurrent(session, latest))
        state.applySnapshot(session, Snapshot(session.repo, old, listOf(item)), slow)
        check(state.history(session).reviewed.size == 1 && state.history(session).head == current.head)
        val partial = Snapshot(session.repo, current, listOf(Entry(second.change, summary = "unavailable", failed = true)))
        check(state.applySnapshot(session, partial, latest).isEmpty())
        check(state.history(session).reviewed.size == 1)
        check(state.applySnapshot(session, partial.copy(entries = listOf(second)), latest).size == 1)
        val x = bookmark.copy(position = dev.codediffinbox.core.Position(line = 600))
        state.remember(session, current, false, x, a, false)
        state.remember(session, current, false, Bookmark(second.path), a, false)
        check(state.history(session).recent.single { it.path == x.path }.position?.line == 600)
        val latestBase = current.copy(base = "4".repeat(40))
        state.remember(session, latestBase, false, x, a, true)
        state.remember(session, current, false, Bookmark(second.path), a, false)
        check(state.history(session).ancestor == latestBase.base)
        val empty = state.remember(session, current, false, null, a, true)
        check(empty.recent.first().path == bookmark.path)
        state.remember(session, latestBase, false, x, a, false)
        check(state.history(session).ancestor.isEmpty())
        check(state.history(session.copy(mode = Mode.DISK)).reviewed.isEmpty())
        check(eventsA == 3 && eventsB == 3)
        repeat(26) {
            val peer = session.copy(base = "topic-$it")
            state.remember(peer, old, false, bookmark, state.history(peer), true)
        }
        check(state.state.sessions.size == 24 && state.history(session).reviewed.size == 1)
        check(state.setReviewed(session, second, false))
        check(state.history(session).reviewed.isEmpty() && eventsA == 4 && eventsB == 4)
        state.clearPositions()
        check(!state.isCurrent(session, latest))
    } finally {
        Disposer.dispose(owner)
    }
    state.clearPositions()
    check(eventsA == 5 && eventsB == 5 && state.state.sessions.isEmpty())
    log("two session observers, unmark vs stale navigation, incomplete capture, release passed")
}
