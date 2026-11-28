package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.min
import kotlin.math.roundToInt

/** How far the user can zoom the whole page picture, beyond fitting it on screen. */
private const val MAX_USER_ZOOM = 4f

internal class WebSessionWebViewHost {
    private var container: FrameLayout? = null
    private var activePage: BrowserPage? = null
    private var viewportWidthCssPx: Int? = null
    private var viewportHeightCssPx: Int? = null
    /**
     * The user's own zoom and position of the page picture. Only the view transform changes, never
     * the page's size, so the site sees the same viewport and the AI's screenshots and taps (made in
     * the WebView's own coordinates) stay the same.
     */
    private var userZoom = 1f
    private var userOffsetX = 0f
    private var userOffsetY = 0f
    /**
     * Where the page fits in [fitTarget] when not zoomed (the strip between a screen's bars); a
     * zoomed picture may then spread over the whole container, under those bars. Null: the whole
     * container. Only a view transform: the page's own size never changes with it.
     */
    private var fitArea: android.graphics.Rect? = null
    private var fitTarget: FrameLayout? = null
    private val containerLayoutChangeListener =
        View.OnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (
                right - left != oldRight - oldLeft ||
                    bottom - top != oldBottom - oldTop
            ) {
                // The user's zoom survives the keyboard opening or a turn; only its position is re-fitted.
                applyWebViewLayout(view as FrameLayout)
            }
        }

    fun attachContainer(target: FrameLayout) {
        if (container !== target) {
            container?.removeOnLayoutChangeListener(containerLayoutChangeListener)
            target.addOnLayoutChangeListener(containerLayoutChangeListener)
        }
        container = target
        reattach()
    }

    /** Fits the unzoomed page into [area] of [target] (its own pixels); null for the whole of it. */
    fun setFitArea(target: FrameLayout, area: android.graphics.Rect?) {
        if (fitTarget === target && fitArea == area) return
        fitTarget = target
        fitArea = area
        if (container === target) applyWebViewLayout(target)
    }

    /**
     * The strip the unzoomed page fits in, in [target]'s pixels. Cut to the container first: right
     * after a turn or resize the container has its new size before the strip is measured again.
     */
    private fun fitBounds(target: FrameLayout): android.graphics.Rect {
        val whole = android.graphics.Rect(0, 0, target.width, target.height)
        return strip(target) ?: whole
    }

    /** The strip set for [target], cut to its current size, or null without a usable one. */
    private fun strip(target: FrameLayout): android.graphics.Rect? {
        val area = fitArea?.takeIf { fitTarget === target }?.let { android.graphics.Rect(it) } ?: return null
        // Not laid out yet (just attached): the strip as measured, so the page never starts out full size.
        if (target.width <= 0 || target.height <= 0) return area.takeIf { it.width() > 0 && it.height() > 0 }
        return area.takeIf {
            it.intersect(0, 0, target.width, target.height) && it.width() > 0 && it.height() > 0
        }
    }

    fun detachContainer(target: FrameLayout) {
        if (container === target) {
            target.removeOnLayoutChangeListener(containerLayoutChangeListener)
            container = null
        }
    }

    fun setActivePage(page: BrowserPage?, viewportWidth: Int?, viewportHeight: Int?) {
        if (
            page !== activePage ||
                viewportWidth != viewportWidthCssPx ||
                viewportHeight != viewportHeightCssPx
        ) {
            resetUserZoom()
        }
        activePage = page
        viewportWidthCssPx = viewportWidth
        viewportHeightCssPx = viewportHeight
        reattach()
    }

    fun setViewportSize(width: Int?, height: Int?) {
        if (width != viewportWidthCssPx || height != viewportHeightCssPx) {
            resetUserZoom()
        }
        viewportWidthCssPx = width
        viewportHeightCssPx = height
        reattach()
    }

    fun currentPage(): BrowserPage? = activePage

    /** Whether the user zoomed the page picture in past fitting the screen. */
    val isUserZoomed: Boolean get() = userZoom > 1f

    /**
     * Whether the page has a size of its own (a desktop tab), so it is shown as a picture fitted into
     * the screen that two fingers zoom as a whole; a page that takes the view's size zooms itself.
     */
    val zoomsAsPicture: Boolean
        get() = viewportWidthCssPx != null && viewportHeightCssPx != null &&
            container?.let { target -> activePage?.view?.parent === target } == true

    /**
     * Whether a zoomed picture can still move by ([dx], [dy]) along the larger of the two, so a drag
     * moves the picture first and reaches the page only once the picture is at its edge.
     */
    fun canMoveUserView(dx: Float, dy: Float): Boolean {
        if (!isUserZoomed) return false
        val target = container ?: return false
        val webView = activePage?.view ?: return false
        if (webView.parent !== target || target.width <= 0 || target.height <= 0) return false
        val fit = fitBounds(target)
        val horizontal = kotlin.math.abs(dx) >= kotlin.math.abs(dy)
        val shown = (if (horizontal) webView.width else webView.height) * webView.scaleX
        val range = if (horizontal) range(shown, fit.left, fit.right, target.width)
            else range(shown, fit.top, fit.bottom, target.height)
        val at = if (horizontal) webView.translationX else webView.translationY
        val delta = if (horizontal) dx else dy
        return if (delta > 0f) at < range.endInclusive - 0.5f else delta < 0f && at > range.start + 0.5f
    }

    /**
     * Gives the page one touch of a drag the picture was moving until it reached its edge: the page
     * was told the touch was cancelled when the picture took it, so the rest of the drag reaches it
     * as a touch of its own, starting where the finger is. ([x], [y]) are container pixels; the
     * container maps them onto the zoomed page.
     */
    fun touchPage(action: Int, downTime: Long, x: Float, y: Float): Boolean {
        val target = container ?: return false
        if (activePage?.view?.parent !== target) return false
        val event = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
        return try {
            target.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    /** How far ([dx], [dy]) container pixels go on the page itself, in its CSS pixels (0 without a page). */
    fun pageDistance(dx: Float, dy: Float): Float {
        val target = container ?: return 0f
        val webView = activePage?.view?.takeIf { it.parent === target } ?: return 0f
        val screen = webView.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val perCss = webView.scaleX * layoutScaleOf(activePage, screen)
        if (!perCss.isFinite() || perCss <= 0f) return 0f
        return kotlin.math.hypot(dx, dy) / perCss
    }

    /**
     * Zooms the page picture by [zoomChange] around ([centroidX], [centroidY]) and moves it by
     * ([panX], [panY]), all in container pixels. It never shrinks below fitting the screen.
     */
    fun transformUserView(centroidX: Float, centroidY: Float, zoomChange: Float, panX: Float, panY: Float) {
        val target = container ?: return
        val webView = activePage?.view ?: return
        if (webView.parent !== target || viewportWidthCssPx == null || viewportHeightCssPx == null) return
        if (!zoomChange.isFinite() || zoomChange <= 0f || !panX.isFinite() || !panY.isFinite()) return
        val fitScale = fitScale(target) ?: return
        val oldScale = fitScale * userZoom
        val newZoom = (userZoom * zoomChange).coerceIn(1f, MAX_USER_ZOOM)
        val ratio = fitScale * newZoom / oldScale
        userOffsetX = centroidX - (centroidX - webView.translationX) * ratio + panX
        userOffsetY = centroidY - (centroidY - webView.translationY) * ratio + panY
        userZoom = newZoom
        applyWebViewLayout(target)
    }

    private fun resetUserZoom() {
        userZoom = 1f
        userOffsetX = 0f
        userOffsetY = 0f
    }

    fun clear() {
        container?.removeAllViews()
        container?.removeOnLayoutChangeListener(containerLayoutChangeListener)
        container = null
        activePage = null
        viewportWidthCssPx = null
        viewportHeightCssPx = null
        fitTarget = null
        fitArea = null
        resetUserZoom()
    }

    private fun reattach() {
        val target = container ?: return
        val webView = activePage?.view

        if (webView == null) {
            target.removeAllViews()
            return
        }

        val parent = webView.parent
        if (parent is ViewGroup && parent !== target) {
            parent.removeView(webView)
        }

        if (target.childCount != 1 || target.getChildAt(0) !== webView) {
            target.removeAllViews()
            target.addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        applyWebViewLayout(target)
    }

    private fun applyWebViewLayout(target: FrameLayout) {
        val webView = activePage?.view ?: return
        if (webView.parent !== target) {
            return
        }
        // The page draws through its own renderer; clip it at the container, or a zoomed picture
        // spills over the title and address bars around it.
        if (target.width > 0 && target.height > 0) {
            val clip = target.clipBounds
            if (clip == null || clip.left != 0 || clip.top != 0 || clip.right != target.width || clip.bottom != target.height) {
                target.clipBounds = android.graphics.Rect(0, 0, target.width, target.height)
            }
        }

        val requestedWidth = viewportWidthCssPx
        val requestedHeight = viewportHeightCssPx
        if (requestedWidth == null || requestedHeight == null) {
            // A page that takes its size from the view: given the strip itself, so the size the
            // site sees stays the strip's however large the container is.
            val strip = strip(target)
            webView.pivotX = 0f
            webView.pivotY = 0f
            webView.scaleX = 1f
            webView.scaleY = 1f
            webView.translationX = strip?.left?.toFloat() ?: 0f
            webView.translationY = strip?.top?.toFloat() ?: 0f
            updateLayoutParams(
                webView,
                strip?.width() ?: FrameLayout.LayoutParams.MATCH_PARENT,
                strip?.height() ?: FrameLayout.LayoutParams.MATCH_PARENT
            )
            return
        }

        val (layoutWidth, layoutHeight) = layoutSize(webView, requestedWidth, requestedHeight)
        updateLayoutParams(webView, layoutWidth, layoutHeight)

        val availableWidth = target.width
        val availableHeight = target.height
        if (availableWidth <= 0 || availableHeight <= 0) {
            return
        }

        val fit = fitBounds(target)
        val previewScale =
            min(
                fit.width().toFloat() / layoutWidth.toFloat(),
                fit.height().toFloat() / layoutHeight.toFloat()
            ) * userZoom
        val shownWidth = layoutWidth * previewScale
        val shownHeight = layoutHeight * previewScale
        userOffsetX = place(userOffsetX, shownWidth, fit.left, fit.right, availableWidth)
        userOffsetY = place(userOffsetY, shownHeight, fit.top, fit.bottom, availableHeight)
        webView.pivotX = 0f
        webView.pivotY = 0f
        webView.scaleX = previewScale
        webView.scaleY = previewScale
        webView.translationX = userOffsetX
        webView.translationY = userOffsetY
    }

    /**
     * Where a picture [shown] long starts along one side. Smaller than the strip it stays centered
     * there; larger, it always covers the strip and may spread past it up to the container's edges
     * (no margin left inside the strip), and once larger than the container it moves but never
     * leaves a gap.
     */
    private fun place(offset: Float, shown: Float, start: Int, end: Int, length: Int): Float = when {
        shown <= end - start -> start + (end - start - shown) / 2f
        else -> offset.coerceIn(range(shown, start, end, length))
    }

    /** Where a picture [shown] long may start along one side; see [place]. */
    private fun range(shown: Float, start: Int, end: Int, length: Int): ClosedFloatingPointRange<Float> = when {
        shown <= end - start -> (start + (end - start - shown) / 2f).let { it..it }
        shown <= length -> maxOf(0f, end - shown)..minOf(start.toFloat(), length - shown)
        else -> (length - shown)..0f
    }

    /**
     * WebView lays out CSS pixels as density-independent pixels. Giving it the requested CSS
     * viewport in physical pixels makes window.innerWidth/innerHeight match the tool arguments;
     * the view transform only fits that logical viewport on the phone.
     */
    private fun layoutSize(webView: View, cssWidth: Int, cssHeight: Int): Pair<Int, Int> {
        // An engine tab has its own scale (a desktop one is drawn at 1080p); a WebView the screen's.
        val screen = webView.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val density = layoutScaleOf(activePage?.takeIf { it.view === webView }, screen)
        return (cssWidth * density).roundToInt().coerceAtLeast(1) to
            (cssHeight * density).roundToInt().coerceAtLeast(1)
    }

    /** The scale that fits the whole page picture in [target], or null before it has a size. */
    private fun fitScale(target: FrameLayout): Float? {
        val webView = activePage?.view ?: return null
        val cssWidth = viewportWidthCssPx ?: return null
        val cssHeight = viewportHeightCssPx ?: return null
        if (target.width <= 0 || target.height <= 0) return null
        val (layoutWidth, layoutHeight) = layoutSize(webView, cssWidth, cssHeight)
        val fit = fitBounds(target)
        return min(
            fit.width().toFloat() / layoutWidth.toFloat(),
            fit.height().toFloat() / layoutHeight.toFloat()
        )
    }

    private fun updateLayoutParams(webView: View, width: Int, height: Int) {
        val current = webView.layoutParams as? FrameLayout.LayoutParams
        if (current?.width == width && current.height == height && current.gravity == Gravity.TOP) {
            return
        }
        webView.layoutParams =
            FrameLayout.LayoutParams(width, height).apply {
                gravity = Gravity.TOP
            }
    }
}
