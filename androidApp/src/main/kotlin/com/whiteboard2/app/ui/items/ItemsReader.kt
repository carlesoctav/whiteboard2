package com.whiteboard2.app.ui.items

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import android.view.ViewGroup
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID

/**
 * Starts the Typst compiler, which takes a few seconds, so that the items of a note open at once later.
 * Call it on the main thread when a note with items is on the canvas. Calling it again costs nothing.
 */
fun prepareItems(context: Context) = ItemsReader.start(context)

/** Keeps the one web view with the compiler while the app is open. */
@SuppressLint("StaticFieldLeak") // It only knows the application context.
internal object ItemsReader {
    var webView by mutableStateOf<ItemsWebView?>(null)
        private set

    /** Bodies of explanations whose script never ended. They are tried again when the app starts again. */
    var stuckBodies by mutableStateOf(emptySet<String>())
        private set
    private var wasStopped = false
    private val session = UUID.randomUUID().toString()
    private var watchesMemory = false
    private var blockedServiceWorkers = false

    fun start(context: Context) {
        if (webView != null) return
        val app = context.applicationContext
        if (!blockedServiceWorkers) {
            try {
                ServiceWorkerController.getInstance().apply {
                    serviceWorkerWebSettings.blockNetworkLoads = true
                    setServiceWorkerClient(object : ServiceWorkerClient() {
                        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse = blockedResponse()
                    })
                }
                blockedServiceWorkers = true
            } catch (e: RuntimeException) {
                Log.w("ItemsReader", "No ServiceWorkerController", e)
            }
        }
        webView = try {
            ItemsWebView(app, session, wasStopped, onGone = ::onGone)
        } catch (e: RuntimeException) {
            Log.w("ItemsReader", "No WebView", e) // Android is just updating it, or it is switched off.
            return
        }
        if (!watchesMemory) app.registerComponentCallbacks(Memory)
        watchesMemory = true
    }

    private fun onGone(old: ItemsWebView, stuckBody: String?) {
        wasStopped = stuckBody != null
        if (stuckBody != null) stuckBodies = stuckBodies + stuckBody
        release(old)
    }

    private fun release(old: ItemsWebView) {
        if (webView === old) webView = null
        old.listener = null
        (old.parent as? ViewGroup)?.removeView(old)
        old.destroy()
    }

    private object Memory : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            // Leaving the app for a moment is no reason to start again.
            if (level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) releaseUnused()
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = releaseUnused()

        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        private fun releaseUnused() {
            webView?.takeIf { it.parent == null }?.let(::release)
        }
    }
}
