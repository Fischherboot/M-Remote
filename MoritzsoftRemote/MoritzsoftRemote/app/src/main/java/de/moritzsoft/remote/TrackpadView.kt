package de.moritzsoft.remote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Multitouch-Trackpad. Bildet die Gesten-Logik aus trackpad.html 1:1 nach:
 *   1 Finger ziehen      -> move (Delta/Frame, akkumuliert)
 *   1 Finger tippen      -> Linksklick
 *   2 Finger tippen      -> Rechtsklick
 *   3 Finger tippen      -> Mittelklick
 *   2 Finger ziehen      -> Scroll
 *   Doppeltipp + halten + ziehen -> Drag (left down ... move ... left up)
 *
 * Visualisierung: pro Finger eine mitwandernde Glühscheibe + fortlaufend
 * rausfadende Ripple-Ringe (Positionsanzeige), voll multitouch.
 */
class TrackpadView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // ---- Callbacks ans Backend ----
    var onMove: (Float, Float) -> Unit = { _, _ -> }
    var onScroll: (Int, Int) -> Unit = { _, _ -> }
    var onClick: (String, String) -> Unit = { _, _ -> }
    var onFirstTouch: () -> Unit = {}

    var sensitivity: Float = 1.3f

    // ---- Tuning (wie FRONTEND_SPEC) ----
    private val tapMs = 220L
    private val doubleMs = 300L
    private val scrollFactor = 0.25f

    private val dens = resources.displayMetrics.density
    private fun dp(v: Float) = v * dens

    // ---- Gesten-State ----
    private var downTime = 0L
    private var maxFingers = 0
    private var moved = false
    private var twoFinger = false
    private var dragging = false
    private var pendingDrag = false
    private var lastTapTime = 0L

    private var accDx = 0f
    private var accDy = 0f
    private var scrollAccX = 0f
    private var scrollAccY = 0f

    private var lastX = 0f
    private var lastY = 0f
    private var lastCx = 0f
    private var lastCy = 0f
    private var hadFirstTouch = false

    // ---- Visualisierung ----
    private class Pointer(var x: Float, var y: Float, var lastSpawn: Long)
    private class Ripple(val x: Float, val y: Float, val start: Long)

    private val pointers = HashMap<Int, Pointer>()
    private val ripples = ArrayList<Ripple>()
    private val spawnInterval = 65L
    private val rippleLife = 470L

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val purple = Color.parseColor("#8C52FF")
    private val purpleLight = Color.parseColor("#A87BFF")

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            flush()
            spawnTrails()
            val busy = pointers.isNotEmpty() || ripples.isNotEmpty()
            if (busy) invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    // ---- 60fps Flush der akkumulierten Deltas ----
    private fun flush() {
        if (accDx != 0f || accDy != 0f) {
            onMove(accDx, accDy)
            accDx = 0f; accDy = 0f
        }
        if (abs(scrollAccY) >= 1f || abs(scrollAccX) >= 1f) {
            onScroll(scrollAccX.roundToInt(), scrollAccY.roundToInt())
            scrollAccX = 0f; scrollAccY = 0f
        }
    }

    private fun spawnTrails() {
        if (pointers.isEmpty()) return
        val now = System.currentTimeMillis()
        for (p in pointers.values) {
            if (now - p.lastSpawn >= spawnInterval) {
                ripples.add(Ripple(p.x, p.y, now))
                p.lastSpawn = now
            }
        }
        // alte Ripples entfernen
        val it = ripples.iterator()
        while (it.hasNext()) if (now - it.next().start > rippleLife) it.remove()
    }

    // ---- Touch-Verarbeitung ----
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = System.currentTimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!hadFirstTouch) { hadFirstTouch = true; onFirstTouch() }
                downTime = now
                moved = false
                maxFingers = 1
                twoFinger = false
                dragging = false
                lastX = event.getX(0); lastY = event.getY(0)
                lastCx = lastX; lastCy = lastY
                pendingDrag = (now - lastTapTime) < doubleMs
                addPointer(event, 0, now, burst = true)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val pc = event.pointerCount
                maxFingers = max(maxFingers, pc)
                if (pc >= 2) twoFinger = true
                val idx = event.actionIndex
                addPointer(event, idx, now, burst = true)
                rebaseline(event, -1)   // Centroid/Primär neu setzen (kein Sprung)
            }

            MotionEvent.ACTION_MOVE -> {
                val pc = event.pointerCount
                if (pc >= 2) {
                    twoFinger = true
                    val cx = (event.getX(0) + event.getX(1)) / 2f
                    val cy = (event.getY(0) + event.getY(1)) / 2f
                    val dx = cx - lastCx
                    val dy = cy - lastCy
                    if (abs(dx) > 1f || abs(dy) > 1f) moved = true
                    scrollAccY += -dy * scrollFactor
                    scrollAccX += dx * scrollFactor
                    lastCx = cx; lastCy = cy
                } else {
                    val x = event.getX(0); val y = event.getY(0)
                    val dx = x - lastX; val dy = y - lastY
                    if (abs(dx) > 2f || abs(dy) > 2f) moved = true
                    if (pendingDrag && !dragging && moved) {
                        dragging = true
                        onClick("left", "down")
                    }
                    accDx += dx * sensitivity
                    accDy += dy * sensitivity
                    lastX = x; lastY = y
                }
                // alle aktiven Finger-Positionen aktualisieren
                for (i in 0 until event.pointerCount) {
                    pointers[event.getPointerId(i)]?.let { it.x = event.getX(i); it.y = event.getY(i) }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = event.actionIndex
                pointers.remove(event.getPointerId(upIdx))
                rebaseline(event, upIdx)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dt = now - downTime
                if (dragging) {
                    onClick("left", "up")
                } else if (!moved && dt < tapMs && event.actionMasked == MotionEvent.ACTION_UP) {
                    when {
                        maxFingers >= 3 -> onClick("middle", "click")
                        maxFingers == 2 -> onClick("right", "click")
                        else -> { onClick("left", "click"); lastTapTime = now }
                    }
                }
                dragging = false
                pendingDrag = false
                twoFinger = false
                pointers.clear()
            }
        }
        invalidate()
        return true
    }

    /** Primär-Pointer + Centroid aus verbleibenden Fingern neu bestimmen (excludeIdx ausgenommen). */
    private fun rebaseline(event: MotionEvent, excludeIdx: Int) {
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>()
        for (i in 0 until event.pointerCount) {
            if (i == excludeIdx) continue
            xs.add(event.getX(i)); ys.add(event.getY(i))
        }
        if (xs.isEmpty()) return
        lastX = xs[0]; lastY = ys[0]
        if (xs.size >= 2) {
            lastCx = (xs[0] + xs[1]) / 2f
            lastCy = (ys[0] + ys[1]) / 2f
        } else {
            lastCx = xs[0]; lastCy = ys[0]
        }
    }

    private fun addPointer(event: MotionEvent, index: Int, now: Long, burst: Boolean) {
        val id = event.getPointerId(index)
        val x = event.getX(index); val y = event.getY(index)
        pointers[id] = Pointer(x, y, now)
        if (burst) ripples.add(Ripple(x, y, now))
    }

    // ---- Zeichnen ----
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()

        // 1) rausfadende Ripple-Ringe
        val rStart = dp(16f)
        val rEnd = dp(46f)
        ringPaint.strokeWidth = dp(2f)
        for (r in ripples) {
            val t = ((now - r.start).toFloat() / rippleLife).coerceIn(0f, 1f)
            val radius = rStart + (rEnd - rStart) * t
            val alpha = ((1f - t) * 150).toInt().coerceIn(0, 255)
            ringPaint.color = purpleLight
            ringPaint.alpha = alpha
            canvas.drawCircle(r.x, r.y, radius, ringPaint)
        }

        // 2) mitwandernde Glühscheibe + Kern pro aktivem Finger
        val glowR = dp(34f)
        val coreR = dp(9f)
        val ringR = dp(26f)
        for (p in pointers.values) {
            glowPaint.shader = RadialGradient(
                p.x, p.y, glowR,
                intArrayOf(withAlpha(purple, 110), withAlpha(purple, 40), withAlpha(purple, 0)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(p.x, p.y, glowR, glowPaint)

            ringPaint.shader = null
            ringPaint.color = purpleLight
            ringPaint.alpha = 200
            ringPaint.strokeWidth = dp(2f)
            canvas.drawCircle(p.x, p.y, ringR, ringPaint)

            corePaint.color = withAlpha(purpleLight, 220)
            canvas.drawCircle(p.x, p.y, coreR, corePaint)
        }
        glowPaint.shader = null
    }

    private fun withAlpha(color: Int, a: Int): Int =
        (color and 0x00FFFFFF) or (a shl 24)
}
