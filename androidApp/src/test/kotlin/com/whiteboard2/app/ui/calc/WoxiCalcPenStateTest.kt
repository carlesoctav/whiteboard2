package com.whiteboard2.app.ui.calc

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class WoxiCalcPenStateTest {

    @Test
    fun penDownAndUpDoNotEmitNewUiState() = runBlocking {
        val idle = WoxiCalcUiState(activeCellId = "c1")
        val states = flowOf(
            idle,
            idle.copy(isWriting = true),
            idle.copy(isWriting = false),
            idle.copy(isWriting = true, isRecognizing = true),
        ).ignoringPenState().toList()

        assertEquals(listOf(idle, idle.copy(isRecognizing = true)), states)
    }
}
