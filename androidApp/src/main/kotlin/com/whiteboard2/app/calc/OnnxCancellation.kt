package com.whiteboard2.app.calc

import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs [block], and makes ONNX Runtime abort calls that use [runOptions] when the coroutine is cancelled. */
internal suspend fun <T> terminateOnCancel(
    runOptions: OrtSession.RunOptions,
    block: suspend () -> T,
): T = coroutineScope {
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            runOptions.setTerminate(true)
        }
    }
    try {
        block()
    } catch (e: OrtException) {
        ensureActive() // a terminated run is a cancellation, not an error
        throw e
    } finally {
        withContext(NonCancellable) { watcher.cancelAndJoin() }
    }
}
