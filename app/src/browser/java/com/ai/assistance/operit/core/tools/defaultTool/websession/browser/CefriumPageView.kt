package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.cefrium.CefriumBrowser
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch

/**
 * Shows an off-screen Cefrium tab: draws its latest frame, and hands touches, keys and the
 * keyboard's text to the engine. The browser window places and scales it like a WebView, and
 * the tab follows its size. Main thread.
 */
internal class CefriumPageView(context: Context, private val page: CefriumBrowserPage) : View(context) {
    private var frame: Bitmap? = null
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val frameBounds = Rect()

    /** The engine's own popup (a select's list) drawn over the page. */
    private var popupFrame: Bitmap? = null
    private val popupBounds = Rect()
    private var popupShown = false
    val hasPopupOverlay: Boolean get() = popupShown
    private var wasSeen = false
    private var frameWasVisible = false
    private var captures = 0
    private val capturing: Boolean get() = captures > 0
    private var captureReady: CountDownLatch? = null
    private val hasDrawableFrame get() = frame != null && (!popupShown || popupFrame != null)
    /** A tiny copy of this tab's own last picture bridges the asynchronous repaint after resume. */
    private class Preview(val width: Int, val height: Int, val pixels: IntArray)
    private var preview: Preview? = null
    /** Asks again for a real frame while the page is on screen but only its tiny copy is drawn. */
    private var frameRetries = 0
    private var frameRetryPending = false
    private val frameRetry = Runnable { retryFrame() }

    private var editable = false
    private var fieldType = ""
    private var inputModeName = "DEFAULT"
    /** The field type the keyboard was last set up for; another type sets it up again. */
    private var connectedFieldType: String? = null
    /** When a finger last touched the page, so the keyboard opens for the user and not for the AI. */
    private var lastRealTouchAt = 0L
    /** The same moment on [System.nanoTime], to compare with when the AI last acted. */
    private var lastRealTouchNanos = Long.MIN_VALUE
    /** The same for the last Enter, Space or select key from a real keyboard or remote. */
    private var lastRealKeyAt = 0L
    private var lastRealKeyNanos = Long.MIN_VALUE
    private var quickMenu: PopupWindow? = null

    /**
     * A finger touched this page (or a real key activated something on it), seen on screen, within
     * [ms] and after the last AI browser call reached it ([aiReachedNanos]): what the page does
     * next is the user's doing.
     */
    fun touchedByUserWithin(ms: Long, aiReachedNanos: Long): Boolean =
        isSeen() &&
            ((SystemClock.uptimeMillis() - lastRealTouchAt <= ms && lastRealTouchNanos > aiReachedNanos) ||
                (SystemClock.uptimeMillis() - lastRealKeyAt <= ms && lastRealKeyNanos > aiReachedNanos))

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isHapticFeedbackEnabled = false
        setBackgroundColor(Color.WHITE)
    }

    /* Frames. */

    fun refreshFrameVisibility() {
        val seen = isSeen()
        if (seen == wasSeen) return
        wasSeen = seen
        stopFrameRetry()
        if (seen) {
            // Back on screen: a page told it was in the background wakes.
            if (page.backgroundRest) page.setBackgroundRest(false)
            page.devTools.requestFrame()
            // Shown again by a parent's alpha, the view may not redraw: the retry starts here too.
            if (frame == null) scheduleFrameRetry()
        } else if (!capturing) parkFrames()
    }

    fun requestVisibleFrame() {
        if (isSeen()) page.devTools.requestFrame()
    }

    fun beginFrameCapture(): CountDownLatch {
        captures++
        if (hasDrawableFrame) return FRAME_AVAILABLE
        val ready = captureReady?.takeIf { it.count != 0L }
            ?: CountDownLatch(1).also { captureReady = it }
        try {
            page.devTools.requestFrame()
        } catch (failure: Throwable) {
            endFrameCapture()
            throw failure
        }
        return ready
    }

    fun endFrameCapture() {
        if (--captures == 0) {
            captureReady = null
            if (!isSeen()) parkFrames()
        }
    }

    private fun signalFrameReady() {
        if (hasDrawableFrame) captureReady?.countDown()
    }

    fun onFrame(width: Int, height: Int, pixels: ByteBuffer) {
        if (page.isClosed || width <= 0 || height <= 0) return
        val seen = isSeen()
        wasSeen = seen
        if (!seen && !capturing) {
            parkFrames()
            return
        }
        if (!seen && hasDrawableFrame) return
        val target =
            frame?.takeIf { it.width == width && it.height == height }
                ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    frame?.recycle()
                    frame = it
                }
        pixels.rewind()
        target.copyPixelsFromBuffer(pixels)
        if (seen) {
            frameWasVisible = true
            preview = null
            if (frameRetryPending || frameRetries != 0) stopFrameRetry()
        }
        signalFrameReady()
        invalidate()
    }

    fun onPopupShow(show: Boolean) {
        popupShown = show
        if (!show) {
            popupFrame?.recycle()
            popupFrame = null
            signalFrameReady()
        }
        invalidate()
    }

    fun onPopupBounds(x: Int, y: Int, width: Int, height: Int) {
        // All four are CSS pixels; the frame is drawn in the tab's own pixels.
        val s = page.deviceScale
        val left = (x * s).toInt()
        val top = (y * s).toInt()
        popupBounds.set(left, top, left + (width * s).toInt(), top + (height * s).toInt())
    }

    fun onPopupFrame(x: Int, y: Int, width: Int, height: Int, pixels: ByteBuffer) {
        if (page.isClosed || width <= 0 || height <= 0) return
        if (!isSeen() && (!capturing || hasDrawableFrame)) return
        val target =
            popupFrame?.takeIf { it.width == width && it.height == height }
                ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    popupFrame?.recycle()
                    popupFrame = it
                }
        pixels.rewind()
        target.copyPixelsFromBuffer(pixels)
        // The engine gives the corner in CSS pixels but the picture in the tab's own pixels.
        val left = (x * page.deviceScale).toInt()
        val top = (y * page.deviceScale).toInt()
        popupBounds.set(left, top, left + width, top + height)
        signalFrameReady()
        invalidate()
    }

    /** The page as last drawn, at the view's size; null before the first frame. */
    fun copyFrame(): Bitmap? {
        if (width <= 0 || height <= 0 || frame == null) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap))
        return bitmap
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bitmap = frame
        if (bitmap == null) {
            // On screen with no frame of its own: a frame asked for on the way may never have
            // come (the page was still asleep, or not yet seen), so it is asked for again.
            if (frameRetries == 0 && isSeen()) scheduleFrameRetry()
            val last = preview ?: return
            val save = canvas.save()
            canvas.scale(width.toFloat() / last.width, height.toFloat() / last.height)
            @Suppress("DEPRECATION")
            canvas.drawBitmap(last.pixels, 0, last.width, 0f, 0f, last.width, last.height, true, framePaint)
            canvas.restoreToCount(save)
            return
        }
        drawPage(canvas, bitmap, width, height)
    }

    private fun drawPage(canvas: Canvas, bitmap: Bitmap, width: Int, height: Int) {
        // The engine follows the view's size a frame later; stretch the last frame meanwhile.
        frameBounds.set(0, 0, width, height)
        canvas.drawBitmap(bitmap, null, frameBounds, framePaint)
        val popup = popupFrame
        if (popupShown && popup != null) {
            val sx = width.toFloat() / bitmap.width
            val sy = height.toFloat() / bitmap.height
            val dst = Rect(
                (popupBounds.left * sx).toInt(), (popupBounds.top * sy).toInt(),
                (popupBounds.right * sx).toInt(), (popupBounds.bottom * sy).toInt(),
            )
            canvas.drawBitmap(popup, null, dst, framePaint)
        }
    }

    /** Queues one retry unless one is already waiting; redraws never push it back. */
    private fun scheduleFrameRetry() {
        if (frameRetryPending) return
        frameRetryPending = true
        postDelayed(frameRetry, FRAME_RETRY_MS)
    }

    private fun stopFrameRetry() {
        if (frameRetryPending) removeCallbacks(frameRetry)
        frameRetryPending = false
        frameRetries = 0
    }

    private fun retryFrame() {
        frameRetryPending = false
        if (page.isClosed || frame != null || !isSeen()) {
            frameRetries = 0
            return
        }
        if (++frameRetries > FRAME_RETRY_LIMIT) return
        page.wakeForScreen()
        page.devTools.requestFrame()
        scheduleFrameRetry()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        page.resize(w, h)
    }

    /** Shown to the user: on a visible window and not faded out like the parked background pages. */
    private fun isSeen(): Boolean {
        if (!isAttachedToWindow || windowVisibility != VISIBLE || !isShown) return false
        var alpha = this.alpha
        var parentView = parent as? View
        while (parentView != null && alpha >= 0.5f) {
            alpha *= parentView.alpha
            parentView = parentView.parent as? View
        }
        return alpha >= 0.5f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        page.setDialogActivity(findActivity(rootView.context))
        refreshFrameVisibility()
    }

    override fun onDetachedFromWindow() {
        dismissQuickMenu()
        page.setDialogActivity(null)
        super.onDetachedFromWindow()
        wasSeen = false
        stopFrameRetry()
        if (!capturing) parkFrames()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        refreshFrameVisibility()
    }

    private fun findActivity(start: Context?): Activity? {
        var context = start
        while (context is ContextWrapper) {
            if (context is Activity) return context
            context = context.baseContext
        }
        return null
    }

    fun release() {
        stopFrameRetry()
        dismissQuickMenu()
        hideKeyboard()
        captureReady?.countDown()
        preview = null
        releaseFrames()
    }

    private fun parkFrames() {
        val bitmap = frame
        if (bitmap != null && frameWasVisible) {
            val longest = maxOf(bitmap.width, bitmap.height)
            val limit = minOf(longest, 160)
            val w = (bitmap.width.toLong() * limit / longest).toInt().coerceAtLeast(1)
            val h = (bitmap.height.toLong() * limit / longest).toInt().coerceAtLeast(1)
            val thumb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                drawPage(Canvas(thumb), bitmap, w, h)
                val pixels = IntArray(w * h)
                thumb.getPixels(pixels, 0, w, 0, 0, w, h)
                preview = Preview(w, h, pixels)
            } finally {
                thumb.recycle()
            }
        }
        releaseFrames()
    }

    private fun releaseFrames() {
        frameWasVisible = false
        if (frame == null && popupFrame == null) return
        frame?.recycle()
        frame = null
        popupFrame?.recycle()
        popupFrame = null
        invalidate()
    }

    /* Touches and keys. */

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (page.isClosed) return false
        // Real fingers come from a device; the AI's taps are made up in the app and have none.
        if (event.deviceId != 0) {
            lastRealTouchAt = SystemClock.uptimeMillis()
            lastRealTouchNanos = System.nanoTime()
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (!hasFocus()) requestFocus()
                dismissQuickMenu()
                send(event, TOUCH_DOWN, event.actionIndex)
            }
            MotionEvent.ACTION_POINTER_DOWN -> send(event, TOUCH_DOWN, event.actionIndex)
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) send(event, TOUCH_MOVE, i)
            MotionEvent.ACTION_POINTER_UP -> send(event, TOUCH_UP, event.actionIndex)
            MotionEvent.ACTION_UP -> {
                send(event, TOUCH_UP, event.actionIndex)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until event.pointerCount) send(event, TOUCH_CANCEL, i)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun send(event: MotionEvent, action: Int, index: Int) {
        page.touch(action, event.getX(index), event.getY(index), event.getPointerId(index))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Back closes the long-press menu first, as a WebView's would.
        if (keyCode == KeyEvent.KEYCODE_BACK && quickMenu != null) return true
        if (keyCode == KeyEvent.KEYCODE_BACK || page.isClosed) return super.onKeyDown(keyCode, event)
        // Keys reaching the view come from the user's keyboard; the AI's go to the page directly.
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        ) {
            lastRealKeyAt = SystemClock.uptimeMillis()
            lastRealKeyNanos = System.nanoTime()
        }
        page.key(event)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && quickMenu != null) {
            dismissQuickMenu()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK || page.isClosed) return super.onKeyUp(keyCode, event)
        page.key(event)
        return true
    }

    /* The keyboard. */

    fun onFocusedField(editable: Boolean, type: String) {
        fieldType = type
        if (!editable) {
            onKeyboardRequested(false, "NONE")
            return
        }
        // Another kind of field while the keyboard is up (text, then a password): the keyboard follows.
        if (this.editable && connectedFieldType != null && connectedFieldType != type) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            if (imm.isActive(this)) imm.restartInput(this)
        }
    }

    fun onKeyboardRequested(show: Boolean, modeName: String) {
        val changed = editable != show || inputModeName != modeName || connectedFieldType != fieldType
        editable = show
        inputModeName = modeName
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (!show) {
            hideKeyboard()
            return
        }
        // Only a field the user just tapped on a page they can see opens the keyboard.
        if (!isSeen() || SystemClock.uptimeMillis() - lastRealTouchAt > KEYBOARD_AFTER_TOUCH_MS) return
        if (!hasFocus()) requestFocus()
        if (changed) imm.restartInput(this)
        imm.showSoftInput(this, 0)
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (imm.isActive(this)) imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) {
            hideKeyboard()
            dismissQuickMenu()
        }
    }

    override fun onCheckIsTextEditor(): Boolean = editable

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!editable || page.isClosed) return null
        connectedFieldType = fieldType
        outAttrs.inputType =
            when {
                fieldType == "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                fieldType == "email" || inputModeName == "EMAIL" ->
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                fieldType == "url" || inputModeName == "URL" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                fieldType == "tel" || inputModeName == "TEL" -> InputType.TYPE_CLASS_PHONE
                fieldType == "number" || inputModeName == "NUMERIC" -> InputType.TYPE_CLASS_NUMBER
                inputModeName == "DECIMAL" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                fieldType == "textarea" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT
            }
        outAttrs.imeOptions =
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                if (inputModeName == "SEARCH" || fieldType == "search") EditorInfo.IME_ACTION_SEARCH else EditorInfo.IME_ACTION_GO
        if (fieldType == "textarea") outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        return EngineInputConnection()
    }

    /**
     * The keyboard's text goes straight to the focused field; the page keeps the text itself. The
     * engine does not report the field's text or cursor, so the keyboard sees none around the
     * cursor (as with a plain key-by-key editor) and works without word suggestions from it.
     */
    private inner class EngineInputConnection : BaseInputConnection(this@CefriumPageView, false) {
        private var composing = ""

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composing = text?.toString().orEmpty()
            // As Android counts it: past 0 from the text's end, else from its start.
            val cursor =
                (if (newCursorPosition > 0) composing.length + newCursorPosition - 1 else newCursorPosition)
                    .coerceIn(0, composing.length)
            page.imeComposition(composing, cursor, cursor)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composing = ""
            page.imeCommit(text?.toString().orEmpty(), newCursorPosition)
            return true
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            page.selectInField(start, end)
            return true
        }

        override fun finishComposingText(): Boolean {
            if (composing.isNotEmpty()) {
                composing = ""
                page.imeFinish()
            }
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength.coerceIn(0, 64)) { tapKey(KeyEvent.KEYCODE_DEL) }
            repeat(afterLength.coerceIn(0, 64)) { tapKey(KeyEvent.KEYCODE_FORWARD_DEL) }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            page.key(event)
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            tapKey(KeyEvent.KEYCODE_ENTER)
            return true
        }

        private fun tapKey(code: Int) {
            val now = SystemClock.uptimeMillis()
            page.key(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
            page.key(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        }
    }

    /* Cut, copy and paste after a long press. */

    fun showQuickMenu(x: Int, y: Int, height: Int, menu: CefriumBrowser.QuickMenuCallback) {
        dismissQuickMenu()
        if (!isSeen() || windowToken == null) {
            menu.cancel()
            return
        }
        var answered = false
        val answer: (() -> Unit) -> Unit = { action ->
            if (!answered) {
                answered = true
                action()
            }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(240, 48, 48, 48))
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(pad / 2, 0, pad / 2, 0)
        }
        fun item(label: Int, enabled: Boolean, action: () -> Unit) {
            if (!enabled) return
            row.addView(TextView(context).apply {
                setText(label)
                setTextColor(Color.WHITE)
                textSize = 14f
                gravity = Gravity.CENTER
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad * 2 / 3, pad, pad * 2 / 3)
                setOnClickListener {
                    answer(action)
                    dismissQuickMenu()
                }
            })
        }
        item(android.R.string.cut, menu.canCut()) { menu.cut() }
        item(android.R.string.copy, menu.canCopy()) { menu.copy() }
        item(android.R.string.paste, menu.canPaste()) { menu.paste() }
        if (row.childCount == 0) {
            menu.cancel()
            return
        }
        val popup = PopupWindow(row, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, false)
        popup.isOutsideTouchable = true
        popup.setOnDismissListener {
            answer { menu.cancel() }
            if (quickMenu === popup) quickMenu = null
            if (BrowserPageMenus.open === popup) BrowserPageMenus.open = null
        }
        row.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val location = IntArray(2)
        getLocationOnScreen(location)
        // Native RunQuickMenu gives the selection in CSS pixels (DIP), whatever the Java docs say:
        // times the tab's scale, then the view's.
        val sx = scaleX * page.deviceScale
        val sy = scaleY * page.deviceScale
        val left = location[0] + (x * sx).toInt() - row.measuredWidth / 2
        val above = location[1] + (y * sy).toInt() - row.measuredHeight - (8 * resources.displayMetrics.density).toInt()
        val top = if (above > 0) above else location[1] + ((y + height) * sy).toInt()
        quickMenu = popup
        BrowserPageMenus.open = popup
        runCatching { popup.showAtLocation(this, Gravity.NO_GRAVITY, left.coerceAtLeast(0), top.coerceAtLeast(0)) }
            .onFailure {
                quickMenu = null
                if (BrowserPageMenus.open === popup) BrowserPageMenus.open = null
                answer { menu.cancel() }
            }
    }

    private fun dismissQuickMenu() {
        quickMenu?.let { popup ->
            quickMenu = null
            runCatching { popup.dismiss() }
        }
    }

    private companion object {
        val FRAME_AVAILABLE = CountDownLatch(0)
        const val FRAME_RETRY_MS = 400L
        /** About eight seconds: past that the page is not drawing at all, and a reload is up to the user. */
        const val FRAME_RETRY_LIMIT = 20
        const val TOUCH_DOWN = 0
        const val TOUCH_UP = 1
        const val TOUCH_MOVE = 2
        const val TOUCH_CANCEL = 3
        const val KEYBOARD_AFTER_TOUCH_MS = 2_000L
    }
}
