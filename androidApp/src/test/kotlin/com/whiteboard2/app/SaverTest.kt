package com.whiteboard2.app

import android.database.sqlite.SQLiteFullException
import com.whiteboard2.app.data.MissingPageException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SaverTest {
    private val saver = Saver(CoroutineScope(Dispatchers.Unconfined))
    private val saved = mutableListOf<String>()

    @Test
    fun aFullTabletDelaysInkButKeepsItInOrder() {
        var full = true
        fun save(id: String) = saver.save {
            if (full) throw SQLiteFullException()
            saved += id
        }
        save("a")
        save("b")
        assertTrue(saved.isEmpty())
        assertTrue(saver.problems.tryReceive().getOrNull()!!.contains("full"))
        full = false
        save("c")
        assertEquals(listOf("a", "b", "c"), saved)
    }

    @Test
    fun aMissingPageIsReportedAndDoesNotBlockTheRest() {
        saver.save { throw MissingPageException("p") }
        saver.save { saved += "a" }
        assertEquals(listOf("a"), saved)
        assertTrue(saver.problems.tryReceive().getOrNull()!!.contains("isn't saved"))
    }
}
