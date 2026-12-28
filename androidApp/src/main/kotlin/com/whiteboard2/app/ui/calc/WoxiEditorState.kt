package com.whiteboard2.app.ui.calc

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whiteboard2.calc.WoxiEdit

/** The text and caret of the cell being typed in. The cell gets the text through [onTextChange]. */
internal class WoxiEditorState(initialText: String, private val onTextChange: (String) -> Unit) {
    var edit by mutableStateOf(WoxiEdit(initialText))
        private set

    /** Texts that the cell has not shown yet. */
    private val sent = ArrayDeque<String>()

    fun update(new: WoxiEdit) {
        val changed = new.text != edit.text
        edit = new
        if (changed) {
            sent += new.text
            onTextChange(new.text)
        }
    }

    /**
     * The cell shows [text] now. That can be an older text of this editor, because the cell follows with a
     * delay. Any other text comes from elsewhere, such as recognized handwriting, and replaces this one.
     */
    fun onCellText(text: String) {
        val index = sent.indexOf(text)
        if (index >= 0) {
            repeat(index + 1) { sent.removeFirst() }
        } else if (text != edit.text) {
            sent.clear()
            edit = WoxiEdit(text)
        }
    }
}
