package com.metrowin.launcher.kdeconnect

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import com.metrowin.launcher.data.ShizukuShell
import com.metrowin.launcher.gestures.LockAccessibilityService
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Executes incoming `kdeconnect.mousepad.request` packets on Android via [LockAccessibilityService]:
 * draws a sharp Windows Metro cursor overlay (`TYPE_ACCESSIBILITY_OVERLAY`) and injects taps,
 * double-taps, long-press right-clicks, continuous drag-and-drop (`singlehold`/`singlerelease`),
 * scroll swipes, and navigation keys via `dispatchGesture`.
 */
object KdeRemoteCursor {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var serviceRef: AccessibilityService? = null
    private var wm: WindowManager? = null
    private var cursorView: PointerView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var cursorX = -1f
    private var cursorY = -1f

    // Active continuous touch state for Drag & Drop (singlehold -> move -> singlerelease)
    private var isHolding = false
    private var pendingRelease = false
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var heldX = 0f
    private var heldY = 0f
    private var holdStartedAt = 0L

    // Queued scroll accumulator so continuous touchpad swipes never cancel in-flight Android gestures
    private var scrollBusy = false
    private var pendingScrollDy = 0f

    private val hideRunnable = Runnable { setCursorVisible(false) }

    fun attach(service: AccessibilityService) {
        mainHandler.post {
            serviceRef = service
            wm = service.getSystemService(WindowManager::class.java)
            cursorX = -1f
            cursorY = -1f
            resetHoldState()
        }
    }

    fun detach() {
        mainHandler.post {
            mainHandler.removeCallbacks(hideRunnable)
            resetHoldState()
            cursorView?.let { v -> runCatching { wm?.removeView(v) } }
            cursorView = null
            layoutParams = null
            wm = null
            serviceRef = null
        }
    }

    fun isReady(): Boolean = serviceRef != null || LockAccessibilityService.isRunning()

    /**
     * Handles an incoming `kdeconnect.mousepad.request` packet.
     * Returns false if Accessibility Service is not active on this Android device.
     */
    fun handlePacket(context: Context, body: JSONObject): Boolean {
        val svc = serviceRef ?: (LockAccessibilityService.host() as? AccessibilityService)?.also {
            serviceRef = it
            wm = it.getSystemService(WindowManager::class.java)
        }
        if (svc == null) return false

        mainHandler.post {
            val (w, h) = screenBounds(svc)
            if (cursorX < 0f || cursorY < 0f) {
                cursorX = w / 2f
                cursorY = h / 2f
            }

            if (body.optBoolean("scroll", false)) {
                val dy = body.optDouble("dy", 0.0).toFloat()
                if (dy != 0f && !isHolding) {
                    pendingScrollDy += dy
                    drainScroll(svc, w, h)
                }
                bumpCursor(svc, w, h)
                return@post
            }

            if (body.has("dx") || body.has("dy")) {
                val dx = body.optDouble("dx", 0.0).toFloat()
                val dy = body.optDouble("dy", 0.0).toFloat()
                cursorX = (cursorX + dx).coerceIn(4f, w - 4f)
                cursorY = (cursorY + dy).coerceIn(4f, h - 4f)
                bumpCursor(svc, w, h)
            }

            when {
                body.optBoolean("singlehold", false) -> {
                    bumpCursor(svc, w, h)
                    startHold(svc, cursorX, cursorY)
                }
                body.optBoolean("singlerelease", false) -> {
                    bumpCursor(svc, w, h)
                    releaseHold()
                }
                body.optBoolean("singleclick", false) -> {
                    bumpCursor(svc, w, h)
                    if (isHolding) releaseHold() else dispatchTap(svc, cursorX, cursorY, 45L)
                }
                body.optBoolean("doubleclick", false) -> {
                    bumpCursor(svc, w, h)
                    if (isHolding) releaseHold()
                    dispatchDoubleTap(svc, cursorX, cursorY)
                }
                body.optBoolean("rightclick", false) -> {
                    bumpCursor(svc, w, h)
                    if (isHolding) releaseHold()
                    val longMs = maxOf(800L, ViewConfiguration.getLongPressTimeout().toLong() + 300L)
                    dispatchTap(svc, cursorX, cursorY, longMs)
                }
                body.optBoolean("middleclick", false) -> {
                    if (isHolding) releaseHold()
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }
            }

            if (body.has("specialKey")) {
                handleSpecialKey(svc, body.optInt("specialKey", -1), w, h)
            } else if (body.has("key") && !body.optBoolean("ctrl", false) && !body.optBoolean("alt", false)) {
                val txt = body.optString("key")
                if (txt.isNotEmpty() && ShizukuShell.ready()) {
                    val escaped = txt.replace("\\", "\\\\").replace("\"", "\\\"").replace(" ", "%s")
                    thread(name = "kde-key") { ShizukuShell.run(arrayOf("input", "text", escaped)) }
                }
            }
        }
        return true
    }

    private fun startHold(svc: AccessibilityService, x: Float, y: Float) {
        if (isHolding) return
        isHolding = true
        pendingRelease = false
        heldX = x
        heldY = y
        holdStartedAt = System.currentTimeMillis()
        // Initial 600ms hold triggers Android / MetroWin long-press grab before dragging begins.
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, HOLD_GRAB_MS, true)
        activeStroke = stroke
        val ok = runCatching {
            svc.dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                holdCallback(svc),
                mainHandler,
            )
        }.getOrDefault(false)
        if (!ok) resetHoldState()
    }

    private fun releaseHold() {
        if (!isHolding) return
        pendingRelease = true
    }

    private fun holdCallback(svc: AccessibilityService): AccessibilityService.GestureResultCallback =
        object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            val prev = activeStroke
            if (!isHolding || prev == null) {
                resetHoldState()
                return
            }
            val timedOut = System.currentTimeMillis() - holdStartedAt > MAX_HOLD_MS
            val shouldEnd = pendingRelease || timedOut
            val nextPath = Path().apply {
                moveTo(heldX, heldY)
                if (cursorX != heldX || cursorY != heldY) {
                    lineTo(cursorX, cursorY)
                }
            }
            heldX = cursorX
            heldY = cursorY
            val nextStroke = prev.continueStroke(nextPath, 0L, HOLD_STEP_MS, !shouldEnd)
            if (shouldEnd) {
                isHolding = false
                pendingRelease = false
                activeStroke = null
                runCatching {
                    svc.dispatchGesture(GestureDescription.Builder().addStroke(nextStroke).build(), null, null)
                }
            } else {
                activeStroke = nextStroke
                val ok = runCatching {
                    svc.dispatchGesture(
                        GestureDescription.Builder().addStroke(nextStroke).build(),
                        holdCallback(svc),
                        mainHandler,
                    )
                }.getOrDefault(false)
                if (!ok) resetHoldState()
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            resetHoldState()
        }
    }

    private fun resetHoldState() {
        isHolding = false
        pendingRelease = false
        activeStroke = null
        scrollBusy = false
        pendingScrollDy = 0f
    }

    private fun drainScroll(svc: AccessibilityService, w: Int, h: Int) {
        if (scrollBusy || pendingScrollDy == 0f) return
        val dy = pendingScrollDy
        pendingScrollDy = 0f
        // Ensure at least ~180px travel so Android treats every scroll pulse as a real swipe (> touch slop).
        val rawDelta = dy * 4.5f
        val minTravel = 180f
        val delta = if (kotlin.math.abs(rawDelta) < minTravel) {
            if (dy > 0f) minTravel else -minTravel
        } else {
            rawDelta.coerceIn(-h * 0.45f, h * 0.45f)
        }
        val startY = if (delta > 0f) {
            cursorY.coerceIn(48f, (h - 240f).coerceAtLeast(48f))
        } else {
            cursorY.coerceIn(240f.coerceAtMost(h - 48f), (h - 48f).coerceAtLeast(48f))
        }
        val endY = (startY + delta).coerceIn(24f, h - 24f)
        if (kotlin.math.abs(endY - startY) < 20f) return
        scrollBusy = true
        val path = Path().apply {
            moveTo(cursorX, startY)
            lineTo(cursorX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 140L)
        val ok = runCatching {
            svc.dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        scrollBusy = false
                        val (bw, bh) = screenBounds(svc)
                        if (pendingScrollDy != 0f) drainScroll(svc, bw, bh)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        scrollBusy = false
                        pendingScrollDy = 0f
                    }
                },
                mainHandler,
            )
        }.getOrDefault(false)
        if (!ok) {
            scrollBusy = false
            pendingScrollDy = 0f
        }
    }

    private fun screenBounds(svc: AccessibilityService): Pair<Int, Int> {
        val manager = wm ?: svc.getSystemService(WindowManager::class.java).also { wm = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && manager != null) {
            val b = manager.maximumWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
        }
        val m = svc.resources.displayMetrics
        return m.widthPixels.coerceAtLeast(100) to m.heightPixels.coerceAtLeast(100)
    }

    private fun handleSpecialKey(svc: AccessibilityService, code: Int, w: Int, h: Int) {
        when (code) {
            KdePacket.KEY_ESCAPE, KdePacket.KEY_BACKSPACE ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            KdePacket.KEY_HOME ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            KdePacket.KEY_TAB ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            KdePacket.KEY_ENTER -> {
                if (ShizukuShell.ready()) {
                    thread(name = "kde-enter") { ShizukuShell.run(arrayOf("input", "keyevent", "66")) }
                } else {
                    dispatchTap(svc, cursorX, cursorY, 45L)
                }
            }
            KdePacket.KEY_LEFT ->
                dispatchSwipe(svc, w * 0.25f, h * 0.5f, w * 0.78f, h * 0.5f, 180L)
            KdePacket.KEY_RIGHT ->
                dispatchSwipe(svc, w * 0.78f, h * 0.5f, w * 0.25f, h * 0.5f, 180L)
            KdePacket.KEY_UP, KdePacket.KEY_PAGE_UP ->
                dispatchSwipe(svc, cursorX, h * 0.35f, cursorX, h * 0.75f, 180L)
            KdePacket.KEY_DOWN, KdePacket.KEY_PAGE_DOWN ->
                dispatchSwipe(svc, cursorX, h * 0.75f, cursorX, h * 0.35f, 180L)
        }
    }

    private fun bumpCursor(svc: AccessibilityService, screenW: Int, screenH: Int) {
        ensureCursorView(svc)
        val lp = layoutParams ?: return
        val v = cursorView ?: return
        lp.x = cursorX.toInt().coerceIn(0, screenW - 1)
        lp.y = cursorY.toInt().coerceIn(0, screenH - 1)
        v.holding = isHolding
        v.visibility = View.VISIBLE
        v.invalidate()
        runCatching { wm?.updateViewLayout(v, lp) }
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.postDelayed(hideRunnable, HIDE_IDLE_MS)
    }

    private fun setCursorVisible(visible: Boolean) {
        cursorView?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun ensureCursorView(svc: AccessibilityService) {
        if (cursorView != null) return
        val manager = wm ?: svc.getSystemService(WindowManager::class.java).also { wm = it } ?: return
        val density = svc.resources.displayMetrics.density
        val sizePx = (24 * density).toInt().coerceAtLeast(24)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cursorX.toInt().coerceAtLeast(0)
            y = cursorY.toInt().coerceAtLeast(0)
        }
        val view = PointerView(svc)
        runCatching {
            manager.addView(view, params)
            cursorView = view
            layoutParams = params
        }
    }

    private fun dispatchTap(svc: AccessibilityService, x: Float, y: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 0.5f, y + 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        runCatching {
            svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    private fun dispatchDoubleTap(svc: AccessibilityService, x: Float, y: Float) {
        val p1 = Path().apply { moveTo(x, y) }
        val p2 = Path().apply { moveTo(x, y) }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, 40L)
        val s2 = GestureDescription.StrokeDescription(p2, 95L, 40L)
        runCatching {
            svc.dispatchGesture(GestureDescription.Builder().addStroke(s1).addStroke(s2).build(), null, null)
        }
    }

    private fun dispatchSwipe(svc: AccessibilityService, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        runCatching {
            svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    private const val HIDE_IDLE_MS = 6_000L
    private const val HOLD_GRAB_MS = 600L
    private const val HOLD_STEP_MS = 45L
    private const val MAX_HOLD_MS = 20_000L

    private class PointerView(context: Context) : View(context) {
        var holding = false
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val holdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.CYAN
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            path.reset()
            path.moveTo(2f, 2f)
            path.lineTo(2f, h * 0.85f)
            path.lineTo(w * 0.34f, h * 0.62f)
            path.lineTo(w * 0.56f, h * 0.94f)
            path.lineTo(w * 0.72f, h * 0.85f)
            path.lineTo(w * 0.50f, h * 0.54f)
            path.lineTo(w * 0.86f, h * 0.52f)
            path.close()
            canvas.drawPath(path, if (holding) holdPaint else fillPaint)
            canvas.drawPath(path, strokePaint)
        }
    }
}
