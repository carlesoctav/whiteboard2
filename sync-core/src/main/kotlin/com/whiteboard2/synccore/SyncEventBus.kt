package com.whiteboard2.synccore

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter

class SyncEventBus {
    private val events = MutableSharedFlow<SyncEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun emit(event: SyncEvent) {
        events.tryEmit(event)
    }

    fun eventsForVault(vaultId: String): Flow<SyncEvent> =
        events.filter { it.vaultId == vaultId }
}
