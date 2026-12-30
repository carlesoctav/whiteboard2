package com.whiteboard2.app

import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.whiteboard2.app.ui.AndroidWhiteboardScreen
import com.whiteboard2.app.ui.OpenFailedScreen
import com.whiteboard2.app.ui.OpeningScreen
import com.whiteboard2.ui.theme.WhiteboardTheme

class MainActivity : ComponentActivity() {

    @Volatile
    private var penKeyEventHandler: ((KeyEvent) -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedDark = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_IS_DARK, true)
        applyEdgeToEdge(savedDark)
        Notes.open(this)

        setContent {
            val notes by Notes.state.collectAsStateWithLifecycle()
            when (val state = notes) {
                is Notes.State.Ready -> Whiteboard(state.notes)
                is Notes.State.Failed -> WhiteboardTheme(darkTheme = savedDark) {
                    OpenFailedScreen(state.message, onRetry = { Notes.open(this) })
                }
                else -> WhiteboardTheme(darkTheme = savedDark) { OpeningScreen() }
            }
        }
    }

    @Composable
    private fun Whiteboard(notes: Notes) {
        val viewModel = viewModel { AndroidWhiteboardViewModel(application, notes) }
        val uiState by viewModel.uiState.collectAsStateWithLifecycle()

        LaunchedEffect(uiState.isDark) { applyEdgeToEdge(uiState.isDark) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onAppForegrounded() }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { viewModel.flushActiveDocument() }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.onAppBackgrounded() }

        WhiteboardTheme(darkTheme = uiState.isDark) {
            AndroidWhiteboardScreen(
                viewModel = viewModel,
                onRegisterPenKeyHandler = { handler -> penKeyEventHandler = handler },
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        penKeyEventHandler?.invoke(event) == true || super.dispatchKeyEvent(event)

    private fun applyEdgeToEdge(isDark: Boolean) {
        val barStyle = if (isDark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
        hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
