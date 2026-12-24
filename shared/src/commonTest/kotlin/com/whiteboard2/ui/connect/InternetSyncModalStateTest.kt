package com.whiteboard2.ui.connect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class InternetSyncModalStateTest {

    @Test
    fun defaultStateIsUnpairedWithZeroHardcodedServerUrl() {
        val state = InternetSyncUiState()
        assertFalse(state.paired)
        assertEquals("", state.serverUrl)
        assertEquals("Not Paired", state.role)
        assertEquals(0L, state.writerEpoch)
        assertFalse(state.isConnected)
        assertFalse(state.isBusy)
    }
}
