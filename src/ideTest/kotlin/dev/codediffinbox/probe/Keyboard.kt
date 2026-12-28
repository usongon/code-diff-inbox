package dev.codediffinbox.probe

import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.delay
import java.awt.Component
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowEvent
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

internal suspend fun Component.focusForKeys() {
    requestFocusInWindow()
    delay(120)
    if (!isFocusOwner) {
        val window = SwingUtilities.getWindowAncestor(this)
        window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_GAINED_FOCUS))
        dispatchEvent(FocusEvent(this, FocusEvent.FOCUS_GAINED))
        delay(120)
    }
    check(isFocusOwner) { "Focus unavailable for ${javaClass.name}" }
}

/** Post only to this sandbox JVM's IDEA event queue, including its shortcut dispatcher. */
internal suspend fun Component.pressKey(code: Int, modifiers: Int = 0, char: Char = KeyEvent.CHAR_UNDEFINED) {
    check(isShowing && isFocusOwner) { "No focus for ${javaClass.name}, key=$code" }
    val queue = Toolkit.getDefaultToolkit().systemEventQueue
    val time = System.currentTimeMillis()
    queue.postEvent(KeyEvent(this, KeyEvent.KEY_PRESSED, time, modifiers, code, char))
    if (char != KeyEvent.CHAR_UNDEFINED && modifiers == 0) {
        queue.postEvent(KeyEvent(this, KeyEvent.KEY_TYPED, time, 0, KeyEvent.VK_UNDEFINED, char))
    }
    queue.postEvent(KeyEvent(this, KeyEvent.KEY_RELEASED, time, modifiers, code, char))
    delay(90)
}

internal suspend fun verifyInput(name: String, field: JTextComponent, log: (String) -> Unit) {
    val toolkit = Toolkit.getDefaultToolkit()
    val shortcut = toolkit.menuShortcutKeyMaskEx
    field.focusForKeys()
    val original = field.text
    val results = linkedMapOf<String, Boolean>()
    field.text = "row4"
    // Let the native Find bar finish its initial select-all and live preview.
    delay(400)
    check(!field.visibleRect.isEmpty) { "$name has no room for input" }
    field.caretPosition = 4
    field.pressKey(KeyEvent.VK_BACK_SPACE, char = '\b')
    results["backspace"] = field.text == "row"
    field.text = "row"
    field.caretPosition = 3
    field.pressKey(KeyEvent.VK_LEFT)
    results["left"] = field.caretPosition == 2
    field.caretPosition = 2
    field.pressKey(KeyEvent.VK_RIGHT)
    results["right"] = field.caretPosition == 3
    field.caretPosition = 2
    field.pressKey(KeyEvent.VK_DELETE, char = '\u007f')
    results["delete"] = field.text == "ro"
    field.text = "row"
    field.caretPosition = 3
    field.pressKey(KeyEvent.VK_4, char = '4')
    results["type"] = field.text == "row4"
    field.pressKey(KeyEvent.VK_Z, shortcut)
    results["undo"] = field.text == "row"
    field.pressKey(KeyEvent.VK_Z, shortcut or InputEvent.SHIFT_DOWN_MASK)
    results["redo"] = field.text == "row4"
    field.text = "row"
    field.pressKey(KeyEvent.VK_A, shortcut)
    results["selectAll"] = field.selectedText == "row"

    // Keep all synthetic copies and pastes off the desktop clipboard.
    if (SystemInfo.isMac) {
        val slot = Class.forName("sun.lwawt.LWToolkit").getDeclaredField("clipboard").apply { isAccessible = true }
        val saved = slot.get(toolkit)
        val clipboard = Clipboard("Code Diff Inbox test")
        slot.set(toolkit, clipboard)
        try {
            check(toolkit.systemClipboard === clipboard)
            clipboard.setContents(StringSelection("row3"), null)
            field.selectAll()
            field.pressKey(KeyEvent.VK_V, shortcut)
            results["paste"] = field.text == "row3"
            field.text = "row"
            field.selectAll()
            field.pressKey(KeyEvent.VK_C, shortcut)
            results["copy"] = clipboard.getData(DataFlavor.stringFlavor) == "row"
            field.select(1, 3)
            field.pressKey(KeyEvent.VK_X, shortcut)
            results["cut"] = field.text == "r" && clipboard.getData(DataFlavor.stringFlavor) == "ow"
        } finally {
            slot.set(toolkit, saved)
        }
    }
    field.text = original
    log("keys $name $results")
    check(results.values.all { it }) { "$name failed: ${results.filterValues { !it }.keys}" }
}
