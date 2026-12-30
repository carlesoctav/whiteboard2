package com.whiteboard2.app.ui.items

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewPropertyAnimator
import android.view.animation.DecelerateInterpolator
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.whiteboard2.app.ui.PageTurn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.roundToInt

/** An origin of its own, which doesn't exist: every request to it is answered from assets/typst. */
private const val HOST = "2sigma-items.invalid"
private const val OPEN_PATH = "/open/"

/** The page has the same policy in its head. The worker only has this one. */
internal const val CONTENT_POLICY = "default-src 'none'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; " +
    "worker-src 'self'; connect-src 'self'; style-src 'self' 'unsafe-inline'; img-src blob: data:; " +
    "font-src 'self'; child-src 'self'; frame-src 'self'; base-uri 'none'; form-action 'none'"

/** How long a turned page may take to be drawn before it slides in anyway. */
private const val LONGEST_WAIT_MS = 400L
private const val FRAME_MS = 16L

/** A script that keeps the page busy this long never ends, or might as well not. */
private const val LONGEST_SILENCE_S = 5
private const val SECOND_MS = 1000L

/** The answer of touched() in page.js. */
@Serializable
internal class TouchedPlace(val free: Boolean, val atTop: Boolean, val atEnd: Boolean)

internal fun touchedPlace(answer: String?): TouchedPlace? =
    if (answer == null || answer == "null") null else PageJson.decodeFromString(TouchedPlace.serializer(), answer)

private val PageJson = Json { encodeDefaults = true }

/** The packaged file that answers a request, and its type. Null when the request is refused. */
internal fun assetFor(scheme: String?, host: String?, path: String?, port: Int = -1): Pair<String, String>? {
    if (scheme != "https" || host != HOST || port != -1 || path == null) return null
    if (!path.startsWith("/") || ".." in path || '\\' in path || "//" in path) return null
    val type = when (path.substringAfterLast('.', missingDelimiterValue = "")) {
        "html" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "wasm" -> "application/wasm"
        "otf" -> "font/otf"
        "ttf" -> "font/ttf"
        else -> return null
    }
    return "typst$path" to type
}

internal fun isOpenLink(scheme: String?, host: String?, path: String?, port: Int, render: Int): Boolean =
    scheme == "https" && host == HOST && port == -1 && path == "$OPEN_PATH$render"

internal fun pageScript(page: WebPage): String {
    val json = PageJson.encodeToString(WebPage.serializer(), page)
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
    return "showItems($json)"
}

internal fun blockedResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    403,
    "Blocked",
    mapOf("Content-Security-Policy" to CONTENT_POLICY, "X-Content-Type-Options" to "nosniff"),
    ByteArrayInputStream(ByteArray(0)),
)

/**
 * Shows items, whose Typst is compiled inside this view, see assets/typst/page.js. The texts are
 * untrusted. The page has a strict policy and no bridge object, a request gets a packaged file or
 * nothing, and the page can't navigate. A tap on a statement is a link that is stopped here.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
internal class ItemsWebView(
    context: Context,
    /** The same while the app runs, so a text that ends the web process isn't tried again. */
    session: String,
    /** The last view was stopped because of a stuck script, so no text is to blame for its end. */
    wasStopped: Boolean,
    /** The web process has ended, so this view is dead. With the body of the explanation whose script never ended, if that is why. */
    private val onGone: (ItemsWebView, stuckBody: String?) -> Unit,
) : WebView(context) {
    interface Listener {
        /** Whether there is an item one step on (1) or back (-1). */
        fun canTurn(direction: Int): Boolean

        /** The item has slid out, and the next [show] slides in. */
        fun onTurn(direction: Int)

        /** The finger pulls the text past its end (negative) or its top (positive). 0 when it lets go. */
        fun onPull(px: Float)

        /** The finger was lifted after pulling this far. */
        fun onPullReleased(px: Float)

        fun onStatementTapped()
    }

    var listener: Listener? = null

    private data class Shown(
        val items: List<WebItem>,
        val column: Column,
        val dark: Boolean,
        val colors: Map<String, String>,
        val textZoom: Int,
    )

    private var shown: Shown? = null
    private var render = 0
    private var ready = false
    private var pending: String? = null

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        with(settings) {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            domStorageEnabled = true // For the cache of finished pictures.
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            setSupportZoom(false)
            setGeolocationEnabled(false)
        }
        // While nobody sees it, Android may end the web process when it needs the memory.
        setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, true)
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER // Pulling past the end moves the whole page instead.
        isHapticFeedbackEnabled = false
        webViewClient = Client()
        loadUrl("https://$HOST/page.html?session=$session" + if (wasStopped) "&stopped" else "")
    }

    /** [items] as from [itemsToDraw]. */
    fun show(
        items: List<WebItem>,
        column: Column,
        dark: Boolean,
        colors: Map<String, String>,
        fontScale: Float = resources.configuration.fontScale,
    ) {
        if (items.isEmpty()) return
        val textZoom = (100 * fontScale.coerceAtLeast(0.1f)).roundToInt()
        val next = Shown(items, column, dark, colors, textZoom)
        if (shown == next) return
        shown = next
        render += 1
        settings.textZoom = textZoom
        val page = webPage(render, items, column, dark, colors)
        pending = pageScript(page)
        runPending()
    }

    private fun runPending() {
        val script = pending ?: return
        if (!ready || width == 0) return
        pending = null
        val explanation = shown?.items?.firstOrNull()?.takeIf { it.interactive && !it.stuck }
        evaluateJavascript(script) {
            running = explanation
            if (explanation != null) watch()
            if (turning != 0 && shown?.items?.firstOrNull()?.id != turningFromId) slideInWhenDrawn()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        runPending()
        if (running != null) watch()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        runPending()
    }

    /** The explanation whose scripts the page runs now. */
    private var running: WebItem? = null
    private val seconds = Handler(Looper.getMainLooper())
    private var isWatching = false

    /** How many seconds the page hasn't answered. Null when it isn't asked. */
    private var silentSeconds: Int? = null

    /**
     * Asks the page every second whether it is still there. Counted in ticks and not by the clock, since
     * Android can freeze the whole app in the background.
     */
    private fun watch() {
        if (isWatching) return
        isWatching = true
        seconds.postDelayed(::watchTick, SECOND_MS)
    }

    private fun watchTick() {
        isWatching = false
        val silent = silentSeconds
        when {
            silent == null -> {
                if (running == null || !isAttachedToWindow) return
                silentSeconds = 0
                evaluateJavascript("0") { silentSeconds = null }
            }
            silent + 1 >= LONGEST_SILENCE_S -> return stop()
            else -> silentSeconds = silent + 1
        }
        watch()
    }

    /** Only the end of the web process ends a script. */
    private fun stop() {
        stuckBody = running?.body
        val ends = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && webViewRenderProcess?.terminate() == true
        if (!ends) onGone(this, stuckBody)
    }

    private var stuckBody: String? = null

    override fun destroy() {
        seconds.removeCallbacksAndMessages(null)
        super.destroy()
    }

    private val checkDrawn = Runnable { slideInWhenDrawn() }

    private fun slideInWhenDrawn() {
        if (turning == 0 || !isAttachedToWindow) return
        val targetRender = render
        evaluateJavascript("isDrawn()") { answer ->
            when {
                turning == 0 || !isAttachedToWindow -> Unit // It took too long or closed.
                render != targetRender -> Unit // A newer show() will schedule its own check.
                answer != "true" -> postDelayed(checkDrawn, FRAME_MS)
                else -> postVisualStateCallback(
                    targetRender.toLong(),
                    object : VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (requestId == render.toLong()) slideIn()
                        }
                    },
                )
            }
        }
    }

    // The page moves under the finger, so every distance is measured on the screen.
    private val drag = ItemDrag(ViewConfiguration.get(context).scaledTouchSlop.toFloat())
    private val density = resources.displayMetrics.density
    private var velocityTracker: VelocityTracker? = null
    private var slide: ViewPropertyAnimator? = null
    private var slidingOut = false

    /** The direction of a turn that has slid out and whose new item isn't drawn yet, else 0. */
    private var turning = 0
    private var turningFromId: String? = null

    @SuppressLint("ClickableViewAccessibility") // Taps are handled by the web page.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val isExplanation = shown?.items?.firstOrNull()?.interactive == true
        val before = drag.kind
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (isExplanation) {
                    drag.downSomewhere(event.rawX, event.rawY)
                    touch += 1
                    findTouched(touch, event.x / density, event.y / density)
                } else {
                    drag.down(event.rawX, event.rawY, atTop = !canScrollVertically(-1), atEnd = !canScrollVertically(1))
                }
                if (slidingOut || turning != 0) drag.ignore() else finishSlide()
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
                trackVelocity(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (isExplanation && isForPage()) {
                drag.leaveToPage() // A game may use two fingers.
            } else {
                if (drag.kind == ItemDrag.Kind.TURN) slideTo(0f)
                drag.ignore()
                listener?.onPull(0f)
            }
            MotionEvent.ACTION_MOVE -> {
                trackVelocity(event)
                drag.move(event.rawX, event.rawY)
                when (drag.kind) {
                    ItemDrag.Kind.TURN -> translationX = PageTurn.offset(drag.dx, canTurn(directionOf(drag.dx)))
                    ItemDrag.Kind.PULL_UP, ItemDrag.Kind.PULL_DOWN -> listener?.onPull(drag.pull)
                    else -> Unit
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.computeCurrentVelocity(1000)
                val velocity = velocityTracker?.xVelocity ?: 0f
                endTouch()
                when (drag.kind) {
                    ItemDrag.Kind.TURN -> {
                        val direction = directionOf(drag.dx)
                        if (width > 0 && PageTurn.turns(drag.dx, velocity, width, density) && canTurn(direction)) turn(direction) else slideTo(0f)
                    }
                    ItemDrag.Kind.PULL_UP, ItemDrag.Kind.PULL_DOWN -> listener?.onPullReleased(drag.pull)
                    else -> Unit
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                endTouch()
                if (drag.kind == ItemDrag.Kind.TURN) slideTo(0f)
            }
        }
        // The web page gets taps and scrolling only.
        if (isForPage()) return super.onTouchEvent(event)
        if (before != drag.kind && event.actionMasked != MotionEvent.ACTION_DOWN) cancelWebGesture(event)
        return true
    }

    private fun isForPage() = drag.kind == ItemDrag.Kind.UNDECIDED || drag.kind == ItemDrag.Kind.SCROLL

    private var touch = 0

    /** Asks an explanation what is at [x], [y], in CSS pixels, until it knows or the finger is up. */
    private fun findTouched(number: Int, x: Float, y: Float) {
        evaluateJavascript("touched($number, $x, $y)") { answer ->
            if (number != touch || velocityTracker == null || drag.kind != ItemDrag.Kind.UNDECIDED) return@evaluateJavascript
            val place = touchedPlace(answer)
            if (place != null) drag.found(place.free, place.atTop, place.atEnd) else post { findTouched(number, x, y) }
        }
    }

    private fun canTurn(direction: Int) = listener?.canTurn(direction) == true

    /** A finger that moves left goes on to the next item. */
    private fun directionOf(dx: Float) = if (dx < 0) 1 else -1

    private fun trackVelocity(event: MotionEvent) {
        val onScreen = MotionEvent.obtain(event).apply { offsetLocation(event.rawX - event.x, event.rawY - event.y) }
        velocityTracker?.addMovement(onScreen)
        onScreen.recycle()
    }

    private fun cancelWebGesture(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        super.onTouchEvent(cancel)
        cancel.recycle()
    }

    private fun endTouch() {
        velocityTracker?.recycle()
        velocityTracker = null
        listener?.onPull(0f)
    }

    private fun turn(direction: Int) {
        slidingOut = true
        turningFromId = shown?.items?.firstOrNull()?.id
        slideTo((-width * direction).toFloat()) {
            slidingOut = false
            turning = direction
            postDelayed(slideInAnyway, LONGEST_WAIT_MS)
            listener?.onTurn(direction)
        }
    }

    /** An item must never stay out of view, even if the page doesn't say that it is drawn. */
    private val slideInAnyway = Runnable { slideIn() }

    private fun slideIn() {
        removeCallbacks(slideInAnyway)
        removeCallbacks(checkDrawn)
        val direction = turning
        if (direction == 0) return
        turning = 0
        turningFromId = null
        translationX = (width * direction).toFloat()
        slideTo(0f)
    }

    private fun slideTo(x: Float, onEnd: () -> Unit = {}) {
        slide?.cancel()
        slide = animate().translationX(x).setDuration(PageTurn.SLIDE_MS).setInterpolator(DecelerateInterpolator())
            .withEndAction(onEnd) // Not run when cancelled.
            .also { it.start() }
    }

    private fun finishSlide() {
        slide?.cancel()
        slide = null
        translationX = 0f
    }

    /** A turn that was cut short because the reader closed must not leave the item out of view. */
    override fun onDetachedFromWindow() {
        removeCallbacks(slideInAnyway)
        removeCallbacks(checkDrawn)
        turning = 0
        turningFromId = null
        slidingOut = false
        finishSlide()
        endTouch()
        super.onDetachedFromWindow()
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.isForMainFrame && request.hasGesture() && !slidingOut && turning == 0 && isOpenLink(request.url)) {
                listener?.onStatementTapped()
            }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
            (if (request.method == "GET") asset(request.url) else null) ?: blockedResponse()

        override fun onPageFinished(view: WebView, url: String) {
            ready = true
            runPending()
        }

        /** Without this, Android closes the whole app when the web process runs out of memory. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onGone(this@ItemsWebView, stuckBody)
            return true
        }
    }

    private fun isOpenLink(uri: Uri) = isOpenLink(uri.scheme, uri.host, uri.path, uri.port, render)

    private fun asset(uri: Uri): WebResourceResponse? {
        val (file, type) = assetFor(uri.scheme, uri.host, uri.path, uri.port) ?: return null
        val content = try {
            context.assets.open(file)
        } catch (_: IOException) {
            return null
        }
        val headers = buildMap {
            put("Content-Security-Policy", CONTENT_POLICY)
            put("X-Content-Type-Options", "nosniff")
            // The frame of an explanation has no origin, and a font needs permission for another one.
            if (type.startsWith("font/")) put("Access-Control-Allow-Origin", "*")
        }
        // An encoding would end up in the type, and WebAssembly only accepts the bare one.
        return WebResourceResponse(type, if (type.startsWith("text/")) "utf-8" else null, 200, "OK", headers, content)
    }
}
