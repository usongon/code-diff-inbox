package dev.codediffinbox.ui

import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Give the file or branch a readable width before fitting secondary actions.
 * A narrow editor gains a second line without recreating its toolbar or diff. */
internal class AdaptiveRow(
    private val primary: JComponent,
    private val secondary: JComponent,
    private val reserved: Int,
) : JPanel(BorderLayout(JBUI.scale(8), 0)) {
    private var stacked = false

    init {
        add(primary, BorderLayout.CENTER)
        add(secondary, BorderLayout.EAST)
    }

    override fun doLayout() {
        val available = width - insets.left - insets.right
        val stack = available < secondary.preferredSize.width + JBUI.scale(reserved)
        if (stacked != stack) {
            stacked = stack
            remove(secondary)
            add(secondary, if (stack) BorderLayout.SOUTH else BorderLayout.EAST)
            revalidate()
        }
        super.doLayout()
    }
}
