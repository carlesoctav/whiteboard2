package com.whiteboard2.app.ui.items

import android.annotation.SuppressLint
import android.content.Context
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
import com.whiteboard2.ui.items.ITEMS_HOST
import com.whiteboard2.ui.items.ItemPage
import com.whiteboard2.ui.items.OPEN_QUERY
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt

private const val PAGE_PATH = "/item/"

/** Everything that a page may load is in assets/items. The address is written out, since a sandboxed page has none of its own. */
private const val SOURCES = "default-src 'none'; style-src 'unsafe-inline' https://$ITEMS_HOST; font-src https://$ITEMS_HOST; " +
    "base-uri 'none'; form-action 'none'"

/** No scripts at all. */
internal const val PROBLEM_POLICY = "$SOURCES; img-src data:"
internal const val EXPLANATION_POLICY = "$SOURCES; img-src data: blob:; " +
    "script-src 'unsafe-inline' 'wasm-unsafe-eval' https://$ITEMS_HOST; sandbox allow-scripts"

/** How long a turned page may take to be drawn before it slides in anyway. */
private const val LONGEST_WAIT_MS = 400L
private const val FRAME_MS = 16L

/** A script that keeps the page busy this long never ends, or might as well not. */
private const val LONGEST_SILENCE_S = 5
private const val SECOND_MS = 1000L

/** The answer of touched() in explanation.js. */
@Serializable
internal class TouchedPlace(val free: Boolean, val atTop: Boolean, val atEnd: Boolean)

internal fun touchedPlace(answer: String?): TouchedPlace? =
    if (answer == null || answer == "null") null else Json.decodeFromString(TouchedPlace.serializer(), answer)

/** The files in assets/items that a page may load, with their types. */
internal val ITEM_FILES = mapOf(
    "/page.css" to "text/css",
    "/explanation.css" to "text/css",
    "/explanation.js" to "text/javascript",
    "/fonts/NewCMMath-Regular.otf" to "font/otf",
    "/fonts/NewCMMath-Bold.otf" to "font/otf",
)

internal fun blockedResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    403,
    "Blocked",
    mapOf("Content-Security-Policy" to PROBLEM_POLICY, "X-Content-Type-Options" to "nosniff"),
    ByteArrayInputStream(ByteArray(0)),
)

/**
 * Shows one item at a time, see [ItemPage]. The texts are untrusted: a page has a strict policy and no bridge
 * object, a request gets a packaged file or nothing, and the page can't navigate. A tap on a statement is a link
 * that is stopped here.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
internal class ItemsWebView(
    context: Context,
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

    private data class Shown(val page: ItemPage, val textZoom: Int)

    private var shown: Shown? = null

    /** [shown] isn't loaded yet. */
    private var isWaiting = false

    /** What a request for the page gets, which comes on another thread. */
    private class Served(val number: Int, val page: ItemPage)

    @Volatile
    private var served: Served? = null

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        with(settings) {
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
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
    }

    fun show(page: ItemPage, fontScale: Float) {
        val next = Shown(page, textZoom = (100 * fontScale.coerceAtLeast(0.1f)).roundToInt())
        if (shown == next) return
        shown = next
        isWaiting = true
        load()
    }

    /** A canvas measures its place when it starts, so nothing is loaded before the view has a size. */
    private fun load() {
        val (page, textZoom) = shown ?: return
        if (!isWaiting || width == 0) return
        // The explanation that is still there keeps the web process busy, so nothing else would be shown.
        if (running != null && silentSeconds >= 2) return stop()
        isWaiting = false
        val before = served
        scrollBackTo = if (before?.page?.itemId == page.itemId) scrollY else 0
        val number = (before?.number ?: 0) + 1
        served = Served(number, page)
        running = page.takeIf { it.runsScripts }
        isLoading = true
        silentSeconds = 0
        settings.textZoom = textZoom
        settings.javaScriptEnabled = page.runsScripts
        loadUrl("https://$ITEMS_HOST$PAGE_PATH$number")
        watch()
    }

    /** Where the text was before a new version of the same item. */
    private var scrollBackTo = 0
    private var isLoading = false

    private fun onLoaded(number: Int) {
        if (served?.number != number || isWaiting) return
        isLoading = false
        clearHistory()
        postVisualStateCallback(
            number.toLong(),
            object : VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (requestId != served?.number?.toLong()) return
                    if (scrollBackTo > 0) scrollTo(0, scrollBackTo)
                    scrollBackTo = 0
                    if (served?.page?.itemId != turningFromId) slideIn()
                }
            },
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        load()
        watch()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        load()
    }

    /** The explanation whose scripts the page runs now. */
    private var running: ItemPage? = null
    private val seconds = Handler(Looper.getMainLooper())
    private var isWatching = false

    /** How many seconds the page hasn't answered, or hasn't finished loading. */
    private var silentSeconds = 0

    /**
     * Asks an explanation every second whether it is still there. Counted in ticks and not by the clock, since
     * Android can freeze the whole app in the background.
     */
    private fun watch() {
        if (isWatching) return
        isWatching = true
        seconds.postDelayed(::watchTick, SECOND_MS)
    }

    private fun watchTick() {
        isWatching = false
        if (!isAttachedToWindow || (running == null && !isLoading)) {
            silentSeconds = 0
            return
        }
        if (silentSeconds >= LONGEST_SILENCE_S) return stop()
        silentSeconds += 1
        if (running != null) evaluateJavascript("0") { silentSeconds = 0 }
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
        val isExplanation = served?.page?.runsScripts == true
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
        evaluateJavascript("window.touched && touched($x, $y)") { answer ->
            if (number != touch || velocityTracker == null || drag.kind != ItemDrag.Kind.UNDECIDED) return@evaluateJavascript
            val place = touchedPlace(answer)
            if (place != null) drag.found(place.free, place.atTop, place.atEnd) else postDelayed({ findTouched(number, x, y) }, FRAME_MS)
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
        turningFromId = shown?.page?.itemId
        slideTo((-width * direction).toFloat()) {
            slidingOut = false
            turning = direction
            postDelayed(slideInAnyway, LONGEST_WAIT_MS)
            listener?.onTurn(direction)
        }
    }

    /** An item must never stay out of view, even if its page takes long. */
    private val slideInAnyway = Runnable { slideIn() }

    private fun slideIn() {
        removeCallbacks(slideInAnyway)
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
        turning = 0
        turningFromId = null
        slidingOut = false
        finishSlide()
        endTouch()
        super.onDetachedFromWindow()
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.isForMainFrame && request.hasGesture() && !slidingOut && turning == 0 && isOpenLink(request.url.toString(), served?.number)) {
                listener?.onStatementTapped()
            }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
            (if (request.method == "GET") answer(request) else null) ?: blockedResponse()

        override fun onPageFinished(view: WebView, url: String) {
            url.removePrefix("https://$ITEMS_HOST$PAGE_PATH").toIntOrNull()?.let(::onLoaded)
        }

        /** Without this, Android closes the whole app when the web process runs out of memory. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onGone(this@ItemsWebView, stuckBody)
            return true
        }
    }

    /** Runs on a thread of the web view. */
    private fun answer(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url
        if (uri.scheme != "https" || uri.host != ITEMS_HOST || uri.port != -1) return null
        val path = uri.path.orEmpty()
        if (request.isForMainFrame) {
            val now = served?.takeIf { path == "$PAGE_PATH${it.number}" } ?: return null
            val policy = if (now.page.runsScripts) EXPLANATION_POLICY else PROBLEM_POLICY
            return response("text/html", policy, ByteArrayInputStream(now.page.html.toByteArray()))
        }
        val type = ITEM_FILES[path] ?: return null
        val content = try {
            context.assets.open("items$path")
        } catch (_: IOException) {
            return null
        }
        return response(type, PROBLEM_POLICY, content)
    }

    private fun response(type: String, policy: String, content: InputStream) = WebResourceResponse(
        type, if (type.startsWith("text/")) "utf-8" else null, 200, "OK",
        // A sandboxed page has no address of its own, and a font needs permission for another one.
        mapOf("Content-Security-Policy" to policy, "X-Content-Type-Options" to "nosniff", "Access-Control-Allow-Origin" to "*"),
        content,
    )
}

/** Whether [url] is the link around the statement of the page with this [number]. */
internal fun isOpenLink(url: String, number: Int?): Boolean =
    number != null && url == "https://$ITEMS_HOST$PAGE_PATH$number?$OPEN_QUERY"
