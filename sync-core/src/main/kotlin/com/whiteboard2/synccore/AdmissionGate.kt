package com.whiteboard2.synccore

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Two-stage HTTP admission control (modeled on Aven's `http_admission.rs`):
 * - `ingress`: fails fast with 503 OVERLOADED when concurrent sync HTTP calls exceed capacity.
 * - `operations`: bounds concurrent heavy storage/SQLite/blob operations.
 */
class AdmissionGate(
    ingressPermits: Int = 16,
    operationPermits: Int = 2,
) {
    private val ingress = Semaphore(ingressPermits)
    private val operations = Semaphore(operationPermits)

    suspend fun <T> withIngress(block: suspend () -> T): T {
        if (!ingress.tryAcquire()) {
            throw SyncException(503, "OVERLOADED", "Sync ingress capacity exceeded")
        }
        try {
            return block()
        } finally {
            ingress.release()
        }
    }

    suspend fun <T> withOperation(block: suspend () -> T): T =
        withIngress {
            operations.withPermit {
                block()
            }
        }
}
