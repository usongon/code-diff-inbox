package dev.codediffinbox.probe

import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.codediffinbox.core.Comparison
import dev.codediffinbox.core.Lines
import dev.codediffinbox.core.Position
import dev.codediffinbox.ui.NativeDiff
import dev.codediffinbox.ui.Viewport
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.awt.Point
import javax.swing.JDialog
import javax.swing.JFrame

internal suspend fun folding(project: Project, frame: JFrame, log: (String) -> Unit) {
    val old = (0..1100).map { "row$it " + "context ".repeat(28) }
    val changed = old.toMutableList()
    changed[90] = "updated"
    changed[940] = "another"
    val comparison = Comparison(Lines(old.joinToString("\n")), Lines(changed.joinToString("\n")))
    var saved: Position? = null
    for (split in listOf(false, true, false)) {
        val diff = NativeDiff(project, "example.txt", comparison, "B", "HEAD", split)
        val tracker = Viewport(diff) {}
        val dialog = JDialog(frame, "折叠与横向滚动", false)
        try {
            dialog.contentPane.add(diff.component)
            dialog.setSize(870, 530)
            dialog.isVisible = true
            diff.editors.forEach { it.settings.isUseSoftWraps = false }
            diff.start { tracker.start(saved) }
            withTimeout(15000) { while (!diff.ready) delay(25) }
            delay(300)
            val editor = diff.editor(true)
            if (saved == null) {
                diff.expandAll(false)
                delay(120)
                val target = editor.document.getLineStartOffset(diff.display(true, 480))
                val folds = editor.foldingModel
                check(folds.allFoldRegions.isNotEmpty())
                folds.runBatchFoldingOperation({
                    for (region in folds.allFoldRegions) {
                        if (target in region.startOffset until region.endOffset) region.isExpanded = true
                    }
                }, true, false)
                delay(120)
                val y = editor.logicalPositionToXY(LogicalPosition(diff.display(true, 480), 0)).y
                tracker.userInput(editor)
                editor.scrollingModel.disableAnimation()
                editor.scrollingModel.scroll(72, y + 4)
                delay(250)
            }
            val area = editor.scrollingModel.visibleArea
            val row = editor.xyToLogicalPosition(Point(0, area.y)).line
            val mark = requireNotNull(tracker.flush())
            log(
                "folds split=$split x=${area.x} top=${diff.source(editor, row)} px=${mark.pixel} " +
                        "expanded=${mark.folds.count { it > 0 }} collapsed=${mark.folds.count { it < 0 }}"
            )
            check(mark.line == 480 && mark.pixel == 4 && mark.horizontal == 72 && area.x == 72)
            check(mark.folds.any { it < 0 } && mark.folds.any { it > 0 })
            saved = mark
        } finally {
            Disposer.dispose(diff)
            dialog.dispose()
        }
    }
}
