package com.whiteboard2.app.ui.items

import com.whiteboard2.app.ui.PageTurn
import com.whiteboard2.app.ui.items.ItemDrag.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemDragTest {
    private val drag = ItemDrag(touchSlop = 10f)

    private fun drag(atTop: Boolean, atEnd: Boolean, vararg to: Pair<Float, Float>): Kind {
        drag.down(500f, 500f, atTop, atEnd)
        for ((x, y) in to) drag.move(500f + x, 500f + y)
        return drag.kind
    }

    @Test
    fun anExplanationDecidesOnlyWhenItsPageHasAnswered() {
        drag.downSomewhere(500f, 500f)
        drag.move(400f, 500f)
        assertEquals(Kind.UNDECIDED, drag.kind)
        drag.found(free = true, atTop = false, atEnd = false)
        drag.move(390f, 500f)
        assertEquals("the way before the answer counts", Kind.TURN, drag.kind)
        drag.found(free = false, atTop = false, atEnd = false)
        assertEquals("an answer that comes twice changes nothing", Kind.TURN, drag.kind)

        drag.downSomewhere(500f, 500f)
        drag.found(free = true, atTop = false, atEnd = true)
        drag.move(500f, 400f)
        assertEquals(Kind.PULL_UP, drag.kind)
    }

    @Test
    fun aFingerOnAButtonOrAGameBelongsToIt() {
        drag.downSomewhere(500f, 500f)
        drag.found(free = false, atTop = true, atEnd = true)
        drag.move(100f, 500f)
        assertEquals(Kind.SCROLL, drag.kind)
        assertEquals("the next touch is on its own", Kind.TURN, drag(atTop = true, atEnd = true, -20f to 5f))
    }

    @Test
    fun aTapIsNoDrag() {
        assertEquals(Kind.UNDECIDED, drag(atTop = true, atEnd = true, 5f to 5f))
    }

    @Test
    fun aSidewaysSwipeTurnsAnywhereInTheText() {
        assertEquals(Kind.TURN, drag(atTop = false, atEnd = false, -20f to 5f))
        assertEquals("and stays a turn", Kind.TURN, drag(atTop = true, atEnd = true, -20f to 5f, -20f to 300f))
        assertEquals(0f, drag.pull, 0f)
    }

    @Test
    fun swipingUpAtTheEndPullsAndLettingBackCancels() {
        assertEquals(Kind.PULL_UP, drag(atTop = false, atEnd = true, 0f to -20f, 0f to -200f))
        assertEquals(-200f, drag.pull, 0f)
        drag.move(500f, 700f)
        assertEquals("never turns into the other pull", 0f, drag.pull, 0f)
    }

    @Test
    fun swipingDownAtTheTopPullsAndPushingBackCancels() {
        assertEquals(Kind.PULL_DOWN, drag(atTop = true, atEnd = false, 0f to 20f, 0f to 150f))
        assertEquals(150f, drag.pull, 0f)
        drag.move(500f, 300f)
        assertEquals("never turns into PULL_UP", 0f, drag.pull, 0f)
    }

    @Test
    fun aShortTextPullsBothWays() {
        assertEquals(Kind.PULL_UP, drag(atTop = true, atEnd = true, 0f to -20f))
        assertEquals(Kind.PULL_DOWN, drag(atTop = true, atEnd = true, 0f to 20f))
    }

    @Test
    fun scrollingThatArrivesAtAnEndDoesNotPull() {
        assertEquals(Kind.SCROLL, drag(atTop = true, atEnd = false, 0f to -20f, 0f to -900f))
        assertEquals(0f, drag.pull, 0f)
        assertEquals(Kind.SCROLL, drag(atTop = false, atEnd = true, 0f to 20f, 0f to 900f))
        assertEquals(0f, drag.pull, 0f)
        assertEquals(Kind.SCROLL, drag(atTop = false, atEnd = false, 0f to -20f, 0f to -900f))
        assertEquals(0f, drag.pull, 0f)
    }

    @Test
    fun aSecondFingerEndsThePullAndNextGestureStartsFresh() {
        drag(atTop = true, atEnd = true, 0f to -200f)
        drag.ignore()
        drag.move(500f, 100f)
        assertEquals(Kind.IGNORE, drag.kind)
        assertEquals(0f, drag.pull, 0f)
        assertEquals(Kind.PULL_DOWN, drag(atTop = true, atEnd = true, 0f to 30f))
        assertEquals(30f, drag.pull, 0f)
    }

    @Test
    fun sidewaysSwipeResistsWithoutNeighbourAndTurnsOnlyWithVelocityOrDistance() {
        assertEquals(-25f, PageTurn.offset(-100f, hasPage = false), 0f)
        assertEquals(-100f, PageTurn.offset(-100f, hasPage = true), 0f)
        assertTrue(PageTurn.turns(dx = -250f, velocityX = 0f, width = 1000, density = 2f))
        assertFalse(PageTurn.turns(dx = -100f, velocityX = 0f, width = 1000, density = 2f))
        assertTrue(PageTurn.turns(dx = -10f, velocityX = -800f, width = 1000, density = 2f))
        assertFalse("flick opposite to drag cancels turn", PageTurn.turns(dx = -10f, velocityX = 800f, width = 1000, density = 2f))
    }

    @Test
    fun thePullSaysWhereItLeads() {
        assertEquals(PullTarget.SOURCE, PullTarget.of(-1f))
        assertEquals(PullTarget.PAGE, PullTarget.of(1f))
        assertNull(PullTarget.of(0f))
        assertEquals("Pull up to open the textbook", PullTarget.SOURCE.message(isFarEnough = false))
        assertEquals("Release to go back to your page", PullTarget.PAGE.message(isFarEnough = true))
    }
}
