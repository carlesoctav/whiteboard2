package com.whiteboard2.app.ui.course

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Message
import android.os.SystemClock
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
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import com.whiteboard2.app.course.CourseAction
import com.whiteboard2.app.course.CourseBlock
import com.whiteboard2.app.course.CoursePage
import com.whiteboard2.app.course.FigureServer
import com.whiteboard2.app.course.figuresToStop
import com.whiteboard2.app.course.isLive
import com.whiteboard2.app.ui.PageTurn
import com.whiteboard2.course.CourseFigure
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Never on the network: every request to it is answered from assets/course. */
private const val HOST = "appassets.androidplatform.net"

/** How long a turned page may take to be drawn before it slides in anyway. */
private const val LONGEST_WAIT_MS = 500L
private const val FRAME_MS = 16L

/**
 * A policy can't forbid peer connections, which send packets to any address. This runs first in every
 * frame, also in one that a figure makes itself.
 */
private const val NO_PEER_CONNECTIONS =
    "for (const name of ['RTCPeerConnection', 'webkitRTCPeerConnection', 'WebTransport']) delete self[name];"

private const val BASE_PATH = "/course/"
private const val ACTION_PATH = "${BASE_PATH}action/"

private val PageJson = Json { encodeDefaults = true }

/** Colors from the theme, by CSS variable name without the dashes. */
data class CourseLook(val page: Map<String, String>, val figures: Map<String, String>)

@Serializable
private data class WebPage(
    val key: String,
    /** Goes into the links, so a tap on an outdated page is ignored. */
    val render: Int,
    val colors: Map<String, String>,
    val blocks: List<CourseBlock>,
    /** The pages before and after this one, to draw ahead of time. */
    val neighbours: List<WebNeighbour>,
    /** The address of each figure that may load now, by id. */
    val frames: Map<String, String>,
    /** Where a page that wasn't shown before starts, in CSS pixels. */
    val scroll: Int,
)

@Serializable
private data class WebNeighbour(val key: String, val blocks: List<CourseBlock>)

/**
 * Draws course pages. One web view is enough: it keeps the pages before and after the shown one ready
 * as finished DOM nodes, so a turn only swaps nodes. The page slides out, swaps and slides in like the
 * PDF reader, with the background of the theme behind it, so nothing flashes. Buttons are part of the
 * web page too, so nothing has to be measured or kept in step with native views.
 *
 * The course text is untrusted. The page has a strict CSP and no bridge object, requests get packaged
 * assets or nothing, and it can't navigate. A button is a link that is stopped here and looked up in
 * the page's own list of actions. Figures run code of their own, each in a sandboxed frame, see
 * [FigureServer].
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class CourseWebView(
    context: Context,
    /** The web process has ended, so this view is dead. The figures probably caused it. */
    private val onGone: (Set<CourseFigure>) -> Unit,
) : WebView(context) {
    var onAction: (CourseAction) -> Unit = {}

    /** Whether there is a page one step on (1) or back (-1). */
    var canTurn: (direction: Int) -> Boolean = { false }

    /** The page has slid out, and the next [show] slides in. False when there is nothing to turn to after all. */
    var onTurn: (direction: Int) -> Boolean = { false }

    /** How far a finger has pulled up past the end of the page, in pixels. */
    var onPullPastEnd: (px: Float) -> Unit = {}

    /** The finger was lifted after pulling this far. */
    var onPullReleased: (px: Float) -> Unit = {}

    /** The shown page was scrolled to this many CSS pixels. */
    var onScrolled: (pageKey: String, y: Int) -> Unit = { _, _ -> }

    private var ready = false
    private var pending: String? = null
    private var onDrawn: () -> Unit = {}
    private var render = 0
    private var actions: List<CourseAction> = emptyList()
    private val figures = FigureServer()

    /** Without it, the code of an interactive figure could reach the network, so none runs. */
    private val canIsolate = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    private data class Shown(val page: CoursePage, val neighbours: List<CoursePage>, val look: CourseLook)

    /** What was sent to the web page last. Null once its figures were stopped. */
    private var shown: Shown? = null
    private var shownSince = 0L

    /**
     * Interactive figures that may be running: those of the shown page, and those of the page before it
     * until the web page has answered. While a figure hangs, the page bar can still leave its page.
     */
    private var running: Set<CourseFigure> = emptySet()

    /** The web process was ended here because it didn't respond. */
    private var hung = false

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        with(settings) {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            setSupportZoom(false)
            setGeolocationEnabled(false)
            textZoom = (100 * resources.configuration.fontScale).toInt()
        }
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER // Pulling past the end moves the whole page instead.
        webViewClient = Client()
        if (
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)
        ) {
            WebViewCompat.setWebViewRenderProcessClient(this, HangClient())
        }
        if (canIsolate) WebViewCompat.addDocumentStartJavaScript(this, NO_PEER_CONNECTIONS, setOf("*"))
        loadUrl("https://$HOST${BASE_PATH}page.html")
    }

    /** [scroll] says where a page that wasn't shown before starts, in CSS pixels. */
    fun show(page: CoursePage, neighbours: List<CoursePage>, look: CourseLook, scroll: () -> Int) {
        val next = Shown(page, neighbours, look)
        if (shown == next) return
        if (shown?.page?.key != page.key) shownSince = SystemClock.elapsedRealtime()
        shown = next
        render += 1
        actions = page.actions
        val live = page.figures.filter { it.isLive }.toSet()
        running += live
        val webPage = WebPage(
            key = page.key,
            render = render,
            colors = look.page,
            blocks = page.blocks,
            neighbours = neighbours.map { WebNeighbour(it.key, it.blocks) },
            frames = figures.show(page.figures.filter { canIsolate || !it.isLive }, neighbours.flatMap { it.figures }, look.figures),
            scroll = scroll(),
        )
        onDrawn = { if (shown === next) running = live }
        pending = "showPage(${PageJson.encodeToString(WebPage.serializer(), webPage)})"
        runPending()
    }

    private fun runPending() {
        val script = pending ?: return
        if (!ready || width == 0) return // Without a width, the page can't be scrolled to its place.
        pending = null
        val drawn = onDrawn
        evaluateJavascript(script) {
            drawn()
            if (turning != 0) slideInWhenReady()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        runPending()
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        shown?.let { onScrolled(it.page.key, (t / density).roundToInt()) }
    }

    /** Waits for the figures of the new page, and then until all of it can be drawn. */
    private fun slideInWhenReady() {
        evaluateJavascript("framesReady()") { answer ->
            when {
                turning == 0 -> Unit // It took too long.
                answer != "true" -> postDelayed(::slideInWhenReady, FRAME_MS)
                else -> postVisualStateCallback(
                    render.toLong(),
                    object : VisualStateCallback() {
                        override fun onComplete(requestId: Long) = slideIn()
                    },
                )
            }
        }
    }

    private enum class Drag { UNDECIDED, SCROLL, TURN_PAGE, PULL, IGNORE }

    private var drag = Drag.UNDECIDED

    // The page moves under the finger, so every distance is measured on the screen.
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private var velocityTracker: VelocityTracker? = null
    private var slide: ViewPropertyAnimator? = null

    private var slidingOut = false

    /** The direction of a turn that has slid out and whose new page isn't drawn yet, else 0. */
    private var turning = 0

    /**
     * The directions in which something under the finger can scroll sideways itself, such as a wide
     * formula. Null until the page has answered.
     */
    private var innerScroll: Set<Int>? = null

    /** The touch started on an interactive figure, which must not be pulled away under the finger. */
    private var onLiveFigure = false
    private var touchCount = 0

    /** Where the finger was when the end of the page was reached. */
    private var pullStartY = 0f
    private var pull = 0f

    @SuppressLint("ClickableViewAccessibility") // Taps are handled by the web page.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val turns = slidingOut || turning != 0
                drag = if (turns) Drag.IGNORE else Drag.UNDECIDED
                if (!turns) finishSlide()
                downX = event.rawX
                downY = event.rawY
                pullStartY = event.rawY
                velocityTracker = VelocityTracker.obtain()
                trackVelocity(event)
                askInnerScroll(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (drag == Drag.TURN_PAGE) slideTo(0f)
                drag = if (drag == Drag.UNDECIDED || drag == Drag.SCROLL) Drag.SCROLL else Drag.IGNORE
                setPull(0f)
            }
            MotionEvent.ACTION_MOVE -> {
                trackVelocity(event)
                onMove(event)
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.rawX - downX
                velocityTracker?.computeCurrentVelocity(1000)
                val velocity = velocityTracker?.xVelocity ?: 0f
                val released = pull
                endTouch()
                if (drag == Drag.TURN_PAGE) {
                    val direction = directionOf(dx)
                    if (PageTurn.turns(dx, velocity, width, density) && canTurn(direction)) turn(direction) else slideTo(0f)
                }
                if (drag == Drag.PULL) onPullReleased(released)
            }
            MotionEvent.ACTION_CANCEL -> {
                endTouch()
                if (drag == Drag.TURN_PAGE) slideTo(0f)
            }
        }
        if (drag == Drag.TURN_PAGE || drag == Drag.PULL || drag == Drag.IGNORE) return true
        return super.onTouchEvent(event)
    }

    private fun onMove(event: MotionEvent) {
        val dx = event.rawX - downX
        val dy = event.rawY - downY
        val inner = innerScroll
        if (drag == Drag.UNDECIDED && hypot(dx, dy) > touchSlop) {
            when {
                abs(dx) <= abs(dy) -> drag = Drag.SCROLL
                inner == null -> Unit // The answer takes a few milliseconds.
                directionOf(dx) in inner -> drag = Drag.SCROLL
                else -> {
                    cancelWebGesture(event)
                    drag = Drag.TURN_PAGE
                }
            }
        }
        if (drag == Drag.TURN_PAGE) translationX = PageTurn.offset(dx, canTurn(directionOf(dx)))
        if (drag == Drag.SCROLL && event.pointerCount == 1 && abs(dy) > abs(dx)) {
            if (canScrollVertically(1) || event.rawY > pullStartY) pullStartY = event.rawY
            if (inner != null && !onLiveFigure && pullStartY - event.rawY > touchSlop) {
                cancelWebGesture(event)
                drag = Drag.PULL
            }
        }
        if (drag == Drag.PULL) setPull((pullStartY - event.rawY).coerceAtLeast(0f))
    }

    /** A finger that moves left goes on to the next page. */
    private fun directionOf(dx: Float) = if (dx < 0) 1 else -1

    private fun askInnerScroll(event: MotionEvent) {
        innerScroll = null
        onLiveFigure = false
        val touch = ++touchCount
        evaluateJavascript("innerScroll(${event.x / width}, ${event.y / height})") { answer ->
            if (touch != touchCount) return@evaluateJavascript
            val room = answer.toIntOrNull() ?: 0
            onLiveFigure = room and 4 != 0
            innerScroll = setOfNotNull(1.takeIf { room and 1 != 0 }, (-1).takeIf { room and 2 != 0 })
        }
    }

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
        setPull(0f)
    }

    private fun setPull(px: Float) {
        if (px == pull) return
        pull = px
        onPullPastEnd(px)
    }

    private fun turn(direction: Int) {
        slidingOut = true
        slideTo((-width * direction).toFloat()) {
            slidingOut = false
            turning = direction
            if (onTurn(direction)) {
                postDelayed(slideInAnyway, LONGEST_WAIT_MS)
            } else {
                turning = 0
                slideTo(0f)
            }
        }
    }

    /** A page must never stay out of view, even if the web view doesn't say that it is ready. */
    private val slideInAnyway = Runnable { slideIn() }

    private fun slideIn() {
        removeCallbacks(slideInAnyway)
        val direction = turning
        if (direction == 0) return
        turning = 0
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

    /** A turn that was cut short because the course closed must not leave the page out of view. */
    override fun onDetachedFromWindow() {
        removeCallbacks(slideInAnyway)
        turning = 0
        slidingOut = false
        finishSlide()
        endTouch()
        // Nobody sees the interactive figures now. They start again with the next [show].
        if (shown?.page?.figures.orEmpty().any { it.isLive }) {
            figures.stopLive()
            shown = null
            evaluateJavascript("stopFigures()") { if (shown == null) running = emptySet() }
        }
        super.onDetachedFromWindow()
    }

    private fun actionFor(uri: Uri): CourseAction? {
        if (uri.host != HOST || uri.path?.startsWith(ACTION_PATH) != true) return null
        val (tappedRender, index) = uri.path!!.removePrefix(ACTION_PATH).split('/').map { it.toIntOrNull() ?: -1 }
            .takeIf { it.size == 2 } ?: return null
        return if (tappedRender == render) actions.getOrNull(index) else null
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // A figure may only load its own document, and never asks for an action.
            if (!request.isForMainFrame) return !(isOwnHost(request.url) && figures.isServed(request.url.path.orEmpty()))
            if (request.hasGesture()) actionFor(request.url)?.let { onAction(it) }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
            figure(request) ?: asset(request) ?: WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))

        override fun onPageFinished(view: WebView, url: String) {
            ready = true
            runPending()
        }

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) = dontResend.sendToTarget()

        /** Without this, Android closes the whole app when the web process runs out of memory. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val now = shown
            val shownFor = SystemClock.elapsedRealtime() - shownSince
            onGone(if (hung) running else figuresToStop(shownFor, now?.page, now?.neighbours.orEmpty()))
            return true
        }
    }

    /**
     * An endless loop in a figure stops the course page too, because they share a process. Only ending
     * the process helps. Without an interactive figure, the tablet is just slow.
     */
    private inner class HangClient : WebViewRenderProcessClient() {
        override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
            if (running.isEmpty()) return
            hung = true
            renderer?.terminate()
        }

        override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) = Unit
    }

    private fun isOwnHost(uri: Uri) = uri.scheme == "https" && uri.host == HOST

    private fun figure(request: WebResourceRequest): WebResourceResponse? {
        if (request.isForMainFrame || !isOwnHost(request.url)) return null
        val response = figures.response(request.url.path.orEmpty()) ?: return null
        return WebResourceResponse("text/html", "utf-8", 200, "OK", response.headers, response.html.byteInputStream())
    }

    private fun asset(request: WebResourceRequest): WebResourceResponse? {
        val path = request.url.path ?: return null
        if (!isOwnHost(request.url) || !path.startsWith(BASE_PATH) || ".." in path) return null
        // Frames are for figures only.
        if (path.endsWith(".html") && !request.isForMainFrame) return null
        val type = when (path.substringAfterLast('.')) {
            "html" -> "text/html"
            "js" -> "text/javascript"
            "css" -> "text/css"
            "woff2" -> "font/woff2"
            else -> return null
        }
        return try {
            WebResourceResponse(type, "utf-8", context.assets.open(path.removePrefix("/")))
        } catch (_: IOException) {
            null
        }
    }
}
