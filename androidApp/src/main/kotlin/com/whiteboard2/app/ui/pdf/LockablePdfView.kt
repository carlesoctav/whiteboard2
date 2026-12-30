package com.whiteboard2.app.ui.pdf

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.RectF
import android.util.SparseArray
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import androidx.core.graphics.withSave
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPoint
import androidx.pdf.view.PdfView
import com.whiteboard2.app.ui.PageTurn
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** How the page is shown. [zoom] is relative to the page filling the screen width. */
data class PdfViewPosition(val zoom: Float = 1f, val xFraction: Float = 0f, val locked: Boolean = false)

/**
 * Google's [PdfView] plus the two things it lacks: showing one page at a time, turned with a sideways
 * swipe, and a lock that holds the zoom and sideways position so a swipe can't move the page around.
 *
 * PdfView always lays its pages out in one tall column. This keeps the scroll position within
 * [shownPage] and draws only that page.
 */
@SuppressLint("ViewConstructor")
internal class LockablePdfView(
    context: Context,
    private val onTap: () -> Unit,
    private val onMoved: (page: Int, zoom: Float) -> Unit,
    /** The finger pulls the page past its top (positive) or its end (negative). 0 when it lets go. */
    private val onPull: (px: Float) -> Unit,
    /** The finger was lifted after pulling this far. */
    private val onPullReleased: (px: Float) -> Unit,
) : PdfView(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop

    /** Width of the document in PDF points; 0 until the first page has loaded. */
    private var contentWidthPt = 0f
    private var lockedXFraction = 0f

    var shownPage = 0
        private set

    /** Heights in PDF points of the pages seen so far. */
    private val pageHeights = SparseArray<Float>()

    private var touching = false
    private var resizing = false

    /** From [measureFacingPageShift]. Lets the lock follow text that moves on every second page. */
    var facingPageShift = 0f

    var locked = false
        set(value) {
            if (value) lockedXFraction = xFraction
            field = value
        }

    private val fitZoom get() = if (contentWidthPt > 0f) width / contentWidthPt else 1f
    val relativeZoom get() = zoom / fitZoom
    private val xFraction get() = if (contentWidthPt > 0f) scrollX / (contentWidthPt * zoom) else 0f
    val position get() = PdfViewPosition(relativeZoom, xFraction, locked)

    private val tapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap()
                return true
            }
        },
    )

    init {
        addOnViewportChangedListener(
            object : OnViewportChangedListener {
                override fun onViewportChanged(
                    firstVisiblePage: Int,
                    visiblePagesCount: Int,
                    pageLocations: SparseArray<RectF>,
                    zoomLevel: Float,
                ) {
                    val isNew = pageHeights[shownPage] == null
                    for (i in 0 until pageLocations.size()) {
                        pageHeights.put(pageLocations.keyAt(i), pageLocations.valueAt(i).height() / zoomLevel)
                    }
                    if (contentWidthPt <= 0f) return
                    // Its edges are known only now, so it may still be out of place.
                    if (isNew && pageHeights[shownPage] != null) post { scrollTo(scrollX, scrollY) }
                    onMoved(shownPage, relativeZoom)
                }
            },
        )
    }

    fun show(document: PdfDocument) {
        if (pdfDocument === document) return
        pageHeights.clear()
        pdfDocument = document
        hideFastScroller()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        hideFastScroller()
    }

    /** The reader has its own page bar. PdfView makes a new, visible scroller for each document. */
    private fun hideFastScroller() {
        fastScrollVisibility = FastScrollVisibility.ALWAYS_HIDE
    }

    /** Call once the document has loaded; until then the view doesn't know how wide a page is. */
    fun restore(page: Int, saved: PdfViewPosition) {
        contentWidthPt = width / zoom
        applyZoomLimits(width)
        zoom = (fitZoom * saved.zoom).coerceIn(minZoom, maxZoom)
        locked = saved.locked
        lockedXFraction = saved.xFraction
        shownPage = page
        goToPage(page)
        scrollTo((saved.xFraction * contentWidthPt * zoom).roundToInt(), scrollY)
    }

    /** Shows the top of [page]. PdfView.scrollToPage isn't used because it also resets the zoom. */
    fun goToPage(page: Int) {
        val target = page.coerceIn(0, (pdfDocument ?: return).pageCount - 1)
        showPage(target)
        // scrollToPosition centers this point, and scrollTo then moves the page into place.
        scrollToPosition(PdfPoint(target, (scrollX + width / 2f) / zoom, 1f))
        scrollTo(scrollX, scrollY)
        onMoved(shownPage, relativeZoom)
    }

    private fun showPage(page: Int) {
        if (locked) lockedXFraction += (page % 2 - shownPage % 2) * facingPageShift
        shownPage = page
        invalidate()
    }

    /** Where [shownPage] starts and ends in scroll coordinates, or null if it isn't laid out yet. */
    private fun shownPageSpan(): ClosedFloatingPointRange<Float>? {
        val height = pageHeights[shownPage] ?: return null
        val top = (pdfToViewPoint(PdfPoint(shownPage, 0f, 0f)) ?: return null).y + scrollY
        return top..top + height * zoom
    }

    private fun applyZoomLimits(viewWidth: Int) {
        minZoom = viewWidth / contentWidthPt
        maxZoom = minZoom * MAX_RELATIVE_ZOOM
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (contentWidthPt > 0f && w > 0) {
            applyZoomLimits(w)
            resizing = true
            post {
                resizing = false
                scrollTo(scrollX, scrollY)
            }
        }
        super.onSizeChanged(w, h, oldw, oldh)
    }

    override fun scrollTo(x: Int, y: Int) {
        if (contentWidthPt <= 0f) return super.scrollTo(x, y)
        // A move that no gesture or resize explains is a jump, such as a tapped link to another page.
        if (!touching && !resizing && gestureState == GESTURE_STATE_IDLE) {
            val target = viewToPdfPoint(x - scrollX + width / 2f, y - scrollY + height / 2f)?.pageNum
            if (target != null && target != shownPage) showPage(target)
        }
        val span = shownPageSpan()
        val pageY = when {
            span == null -> y
            span.endInclusive - span.start <= height ->
                ((span.start + span.endInclusive - height) / 2f).roundToInt()
            else -> y.coerceIn(span.start.roundToInt(), (span.endInclusive - height).roundToInt())
        }
        super.scrollTo(if (locked) (lockedXFraction * contentWidthPt * zoom).roundToInt() else x, pageY)
    }

    override fun onDraw(canvas: Canvas) {
        val span = if (contentWidthPt > 0f) shownPageSpan() else null
        canvas.withSave {
            translate(slideX, 0f)
            if (span != null) {
                clipRect(scrollX.toFloat(), span.start, (scrollX + width).toFloat(), span.endInclusive)
            }
            super.onDraw(this)
        }
    }

    /** At the side edge of the page there is nothing left to pan to, so a swipe turns the page. */
    private fun sidewaysTurnsPage(dx: Float) = locked ||
        if (dx > 0) scrollX <= 0 else scrollX >= computeHorizontalScrollRange() - 1

    /** How far the page is drawn from its resting place, while a finger or [slideAnimator] moves it. */
    private var slideX = 0f
        set(value) {
            field = value
            invalidate()
        }
    private var slideAnimator: ValueAnimator? = null

    /** The page to show once the current one has slid out. */
    private var pendingPage: Int? = null
    private var velocityTracker: VelocityTracker? = null

    private enum class Drag { UNDECIDED, SCROLL, TURN_PAGE, PULL_DOWN, PULL_UP, IGNORE }

    private var drag = Drag.UNDECIDED
    private var downX = 0f
    private var downY = 0f
    private var downAtTop = false
    private var downAtEnd = false
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    @SuppressLint("ClickableViewAccessibility") // Taps only show or hide the bars.
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        val handled = event?.let(::handleTouch) ?: super.onTouchEvent(event)
        // At a side edge PdfView hands the touch back to its parent, and Compose then cancels it
        // halfway through the swipe.
        if (handled) parent?.requestDisallowInterceptTouchEvent(true)
        return handled
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        tapDetector.onTouchEvent(event)
        velocityTracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                finishSlide()
                touching = true
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                downX = event.x
                downY = event.y
                val span = shownPageSpan()
                downAtTop = span != null && (fitsOnScreen() || scrollY <= span.start + 1f)
                downAtEnd = span != null && (fitsOnScreen() || scrollY + height >= span.endInclusive - 1f)
                val isDoubleTap = event.eventTime - lastTapTime < ViewConfiguration.getDoubleTapTimeout() &&
                    hypot(downX - lastTapX, downY - lastTapY) < doubleTapSlop
                drag = if (locked && isDoubleTap) Drag.IGNORE else Drag.UNDECIDED
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (drag == Drag.TURN_PAGE) slideTo(0f)
                if (isPulling) {
                    onPull(0f)
                    drag = Drag.IGNORE
                }
                if (locked && drag != Drag.IGNORE) {
                    cancelViewerGesture(event)
                    drag = Drag.IGNORE
                } else if (drag != Drag.IGNORE) {
                    drag = Drag.SCROLL
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                // PdfView reports no gesture while it moves a text selection handle.
                val movingHandle = currentSelection != null && gestureState != GESTURE_STATE_INTERACTING
                if (drag == Drag.UNDECIDED && !movingHandle && hypot(dx, dy) > touchSlop) {
                    if (abs(dx) > abs(dy) && sidewaysTurnsPage(dx)) {
                        cancelViewerGesture(event)
                        drag = Drag.TURN_PAGE
                    } else if (downAtTop && dy > 2 * abs(dx)) {
                        cancelViewerGesture(event)
                        drag = Drag.PULL_DOWN
                    } else if (downAtEnd && -dy > 2 * abs(dx)) {
                        cancelViewerGesture(event)
                        drag = Drag.PULL_UP
                    } else if (!fitsOnScreen()) {
                        drag = Drag.SCROLL
                    }
                }
                if (drag == Drag.TURN_PAGE) slideX = PageTurn.offset(dx, hasPage(pageAfterSwipe(dx)))
                if (isPulling) onPull(pull(dy))
            }
            MotionEvent.ACTION_UP -> {
                touching = false
                if (drag == Drag.TURN_PAGE) {
                    val dx = event.x - downX
                    velocityTracker?.computeCurrentVelocity(1000)
                    val velocity = velocityTracker?.xVelocity ?: 0f
                    stopTrackingVelocity()
                    val turns = PageTurn.turns(dx, velocity, width, density)
                    if (turns && hasPage(pageAfterSwipe(dx))) turnPage(pageAfterSwipe(dx)) else slideTo(0f)
                    return true
                }
                stopTrackingVelocity()
                if (isPulling) {
                    onPull(0f)
                    onPullReleased(pull(event.y - downY))
                    return true
                }
                if (drag == Drag.UNDECIDED) {
                    lastTapTime = event.eventTime
                    lastTapX = event.x
                    lastTapY = event.y
                    val span = shownPageSpan()
                    if (span != null && event.y + scrollY !in span) {
                        // PdfView would open links on the hidden page that lies here.
                        cancelViewerGesture(event)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                stopTrackingVelocity()
                if (drag == Drag.TURN_PAGE) slideTo(0f)
                if (isPulling) onPull(0f)
            }
        }

        if (drag == Drag.TURN_PAGE || isPulling || drag == Drag.IGNORE) return true
        return super.onTouchEvent(event)
    }

    private val isPulling get() = drag == Drag.PULL_DOWN || drag == Drag.PULL_UP

    /** A finger that goes back past where it began pulls nothing. */
    private fun pull(dy: Float) = if (drag == Drag.PULL_DOWN) dy.coerceAtLeast(0f) else dy.coerceAtMost(0f)

    private fun cancelViewerGesture(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        super.onTouchEvent(cancel)
        cancel.recycle()
    }

    private fun stopTrackingVelocity() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun fitsOnScreen() = shownPageSpan()?.let { it.endInclusive - it.start <= height } ?: false

    private fun pageAfterSwipe(dx: Float) = if (dx < 0) shownPage + 1 else shownPage - 1

    private fun hasPage(page: Int) = page in 0 until (pdfDocument?.pageCount ?: 0)

    /** Slides the shown page out and [page] in from the other side. */
    private fun turnPage(page: Int) {
        val out = if (page > shownPage) -width.toFloat() else width.toFloat()
        pendingPage = page
        slideTo(out) {
            showPendingPage()
            slideX = -out
            slideTo(0f)
        }
    }

    private fun showPendingPage() {
        val page = pendingPage ?: return
        pendingPage = null
        clearCurrentSelection()
        goToPage(page)
    }

    private fun slideTo(target: Float, onEnd: () -> Unit = {}) {
        slideAnimator?.cancel()
        slideAnimator = ValueAnimator.ofFloat(slideX, target).apply {
            duration = PageTurn.SLIDE_MS
            interpolator = DecelerateInterpolator()
            var cancelled = false
            addUpdateListener { slideX = it.animatedValue as Float }
            doOnCancel { cancelled = true }
            doOnEnd { if (!cancelled) onEnd() }
            start()
        }
    }

    /** Completes a page turn at once, so that a new swipe can follow quickly. */
    private fun finishSlide() {
        slideAnimator?.cancel()
        slideAnimator = null
        showPendingPage()
        slideX = 0f
    }

    override fun onDetachedFromWindow() {
        slideAnimator?.cancel()
        stopTrackingVelocity()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val MAX_RELATIVE_ZOOM = 6f
    }
}
