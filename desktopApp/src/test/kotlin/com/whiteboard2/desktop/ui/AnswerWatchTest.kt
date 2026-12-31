package com.whiteboard2.desktop.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnswerWatchTest {
    @Test
    fun `only questions without an answer count`() {
        val watch = AnswerWatch(mostSilentTicks = 5)
        repeat(20) { assertFalse(watch.tick { watch.answered() }) }
        var asked = 0
        repeat(5) { assertFalse(watch.tick { asked += 1 }) }
        assertTrue(watch.tick { asked += 1 })
        assertEquals(1, asked, "one question is enough")
        watch.answered()
        assertFalse(watch.tick {}, "a late answer is an answer")
    }
}
