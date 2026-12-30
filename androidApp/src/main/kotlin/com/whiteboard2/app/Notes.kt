package com.whiteboard2.app

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.whiteboard2.app.data.AndroidWhiteboardDatabase
import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.app.data.CannotOpenNotesException
import com.whiteboard2.app.data.MissingPageException
import com.whiteboard2.app.data.conversionMessage
import com.whiteboard2.app.data.isStorageProblem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

const val PREFS_NAME = "whiteboard2_app_prefs"
const val KEY_IS_DARK = "is_dark"
const val KEY_CONVERSION_NOTICE = "conversion_notice"

/**
 * The open database. It lives as long as the process, not the screen, so that leaving the app can't
 * cut off a stroke that is still to be saved. All its work runs on [dispatcher], one after the other.
 */
class Notes(val store: AndroidWhiteboardStore) {
    val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    val saver = Saver(CoroutineScope(SupervisorJob() + dispatcher))

    sealed interface State {
        data object Opening : State
        class Failed(val message: String) : State
        class Ready(val notes: Notes) : State
    }

    companion object {
        private val _state = MutableStateFlow<State?>(null)
        val state: StateFlow<State?> = _state.asStateFlow()

        /** Opens the notes, once per process. After a failure it tries again. */
        fun open(context: Context) {
            if (_state.value is State.Opening || _state.value is State.Ready) return
            _state.value = State.Opening
            val app = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch { _state.value = openNow(app) }
        }

        // The app doesn't work without it, so the notice must be on disk before the user can leave.
        @SuppressLint("ApplySharedPref")
        private fun openNow(app: Context): State = try {
            File(app.filesDir, "course").deleteRecursively() // From the time the app had courses.
            val db = AndroidWhiteboardDatabase.open(app)
            db.conversion?.let(::conversionMessage)?.let { notice ->
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit(commit = true) { putString(KEY_CONVERSION_NOTICE, notice) }
            }
            State.Ready(Notes(AndroidWhiteboardStore(db)))
        } catch (e: Exception) {
            Log.e("Notes", "Can't open the notes", e)
            State.Failed((e as? CannotOpenNotesException)?.message ?: "Your notes are still on this tablet. (${e.message})")
        }
    }
}

/**
 * Saves changes of the canvas in the order they were made. When the tablet has no space, a change
 * waits here and is tried again before the next one.
 */
class Saver(private val scope: CoroutineScope) {
    private val waiting = ArrayDeque<() -> Unit>()

    /** What to tell the user. */
    val problems = Channel<String>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun save(write: () -> Unit) {
        scope.launch {
            waiting += write
            retry()
        }
    }

    /** Call it only where the changes are saved, on the dispatcher of [Notes]. */
    fun retry() {
        while (waiting.isNotEmpty()) {
            try {
                waiting.first()()
            } catch (e: Exception) {
                if (isStorageProblem(e)) {
                    problems.trySend("Couldn't save what you wrote last. The tablet may be full. Free up some space and keep the app open.")
                    return
                }
                Log.e("Saver", "A change can't be saved", e)
                problems.trySend(
                    if (e is MissingPageException) {
                        "This page isn't in your notes any more, so new ink on it isn't saved. Write on another page."
                    } else {
                        "Couldn't save your last change. (${e.message})"
                    },
                )
            }
            waiting.removeFirst()
        }
    }
}
