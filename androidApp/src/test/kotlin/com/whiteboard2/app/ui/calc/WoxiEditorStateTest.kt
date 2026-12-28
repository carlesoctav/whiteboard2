package com.whiteboard2.app.ui.calc

import org.junit.Assert.assertEquals
import org.junit.Test

class WoxiEditorStateTest {
    @Test
    fun lateCellTextsDoNotUndoTypingButOtherTextsReplaceIt() {
        val written = mutableListOf<String>()
        val editor = WoxiEditorState("", written::add)
        for (key in "abc") editor.update(editor.edit.type(key))
        assertEquals(listOf("a", "ab", "abc"), written)
        editor.onCellText("ab") // "a" was skipped
        assertEquals("abc", editor.edit.text)
        editor.onCellText("abc")
        editor.update(editor.edit.moveLeft())
        editor.onCellText("abc")
        assertEquals(2, editor.edit.start)
        editor.onCellText("Integrate[x, x]")
        assertEquals("Integrate[x, x]", editor.edit.text)
        assertEquals(3, written.size)
    }
}
