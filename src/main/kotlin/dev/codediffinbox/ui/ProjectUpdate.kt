package dev.codediffinbox.ui

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.update.UpdatedFilesListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Path
import javax.swing.JComponent

/** Run the user's Update Project action, including its normal confirmation and update strategy. */
internal suspend fun Project.updateForReview(file: ReviewFile, component: JComponent): Boolean {
    val vcs = ProjectLevelVcsManager.getInstance(this)
    val repo = file.session.repo
    val applicable = readAction {
        vcs.getAllVcsRoots().any { root ->
            root.vcs?.name == "Git" && Path.of(root.path.path).let { it == repo.root || it == file.origin }
        }
    }
    if (!applicable) return false
    withContext(Dispatchers.IO) { repo.checkIdentity() }
    if (!component.isShowing || !TrustedProjects.isProjectTrusted(this) || vcs.isBackgroundVcsOperationRunning) return false
    val actions = ActionManager.getInstance()
    val update = actions.getAction("Vcs.UpdateProject") ?: return false
    val finished = CompletableDeferred<Unit>()
    val connection = messageBus.connect()
    try {
        connection.subscribe(UpdatedFilesListener.UPDATED_FILES, UpdatedFilesListener { finished.complete(Unit) })
        val dispatch = actions.tryToExecute(update, null, component, "CodeDiffInbox.Update", true)
        while (!dispatch.isProcessed) delay(50)
        if (!dispatch.isDone) return false
        // The action returns before the VCS job starts. A dismissed options dialog starts no job.
        // Bound only the wait for startup. Never infer a successful update from elapsed time.
        var idleChecks = 0
        while (!finished.isCompleted && idleChecks < 60) {
            if (!vcs.isBackgroundVcsOperationRunning) idleChecks++
            delay(50)
        }
        return finished.isCompleted
    } finally {
        connection.disconnect()
    }
}
