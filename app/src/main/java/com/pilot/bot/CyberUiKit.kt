package com.pilot.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight shared animation clock (~30 FPS) for flowing neon gradients & aurora effects.
 * Automatically pauses when the Activity is backgrounded so cloud phones stay lag-free.
 */
class NeonFlowClock {
    private val listeners = mutableListOf<WeakReference<() -> Unit>>()
    private var animator: ValueAnimator? = null
    private var lastFrameMs = 0L

    @Volatile
    var phase: Float = 0f
        private set

    fun register(onTick: () -> Unit) {
        listeners.removeAll { it.get() == null }
        listeners.add(WeakReference(onTick))
    }

    fun clear() {
        stop()
        listeners.clear()
    }

    fun start() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 6000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val now = System.currentTimeMillis()
                if (now - lastFrameMs < 33L) return@addUpdateListener // ~30 FPS cap
                lastFrameMs = now
                phase = anim.animatedValue as Float
                val it = listeners.iterator()
                while (it.hasNext()) {
                    val cb = it.next().get()
                    if (cb == null) {
                        it.remove()
                    } else {
                        cb.invoke()
                    }
                }
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
    }
}

/**
 * Deep obsidian background with gently drifting translucent neon aurora orbs.
 */
class AuroraRootLayout(context: Context, private val clock: NeonFlowClock) : FrameLayout(context) {
    var blackoutMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bgColor = Color.parseColor("#050814")
    private val blackoutColor = Color.parseColor("#020409")

    init {
        setWillNotDraw(false)
        clock.register { if (isAttachedToWindow) invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawColor(if (blackoutMode) blackoutColor else bgColor)
        if (blackoutMode) {
            // Ultra-subtle ambient top glow in OLED blackout mode
            val t = clock.phase * 2f * PI.toFloat()
            val cx = w * (0.5f + 0.25f * cos(t))
            val r = w * 0.55f
            orbPaint.shader = RadialGradient(
                cx, 0f, r.coerceAtLeast(10f),
                intArrayOf(Color.argb(38, 0, 240, 255), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, 0f, r, orbPaint)
            return
        }

        val angle = clock.phase * 2f * PI.toFloat()
        val r1 = (w * 0.62f).coerceAtLeast(120f)
        val cx1 = w * (0.22f + 0.18f * cos(angle))
        val cy1 = h * (0.14f + 0.08f * sin(angle))
        drawOrb(canvas, cx1, cy1, r1, Color.argb(66, 0, 229, 255))

        val r2 = (w * 0.58f).coerceAtLeast(120f)
        val cx2 = w * (0.82f + 0.14f * sin(angle * 0.9f))
        val cy2 = h * (0.36f + 0.10f * cos(angle * 0.9f))
        drawOrb(canvas, cx2, cy2, r2, Color.argb(62, 168, 85, 247))

        val r3 = (w * 0.65f).coerceAtLeast(120f)
        val cx3 = w * (0.45f + 0.22f * cos(angle + 2.1f))
        val cy3 = h * (0.84f + 0.08f * sin(angle + 2.1f))
        drawOrb(canvas, cx3, cy3, r3, Color.argb(50, 236, 72, 153))
    }

    private fun drawOrb(canvas: Canvas, cx: Float, cy: Float, radius: Float, centerColor: Int) {
        orbPaint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(centerColor, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, orbPaint)
    }
}

/**
 * Flowing animated neon sweep-gradient border with glassmorphic dark card fill
 * and subtle top inner highlight.
 */
class AnimatedNeonCardDrawable(
    private val clock: NeonFlowClock,
    private val fillColor: Int,
    private val sweepColors: IntArray,
    private val cornerRadiusPx: Float,
    private val strokeWidthPx: Float,
    private val withGlow: Boolean = true,
    private val withTopHighlight: Boolean = true
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx * 2.8f
        alpha = 65
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (strokeWidthPx * 0.7f).coerceAtLeast(1f)
        color = Color.argb(38, 255, 255, 255)
    }
    private val rect = RectF()
    private val shaderMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var lastW = -1
    private var lastH = -1

    init {
        clock.register { invalidateSelf() }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return

        val inset = if (withGlow) strokeWidthPx * 1.6f else strokeWidthPx
        rect.set(
            b.left + inset,
            b.top + inset,
            b.right - inset,
            b.bottom - inset
        )

        if (sweepShader == null || lastW != b.width() || lastH != b.height()) {
            lastW = b.width()
            lastH = b.height()
            sweepShader = SweepGradient(rect.centerX(), rect.centerY(), sweepColors, null)
        }

        shaderMatrix.reset()
        shaderMatrix.setRotate(clock.phase * 360f, rect.centerX(), rect.centerY())
        sweepShader?.setLocalMatrix(shaderMatrix)

        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)

        if (withGlow) {
            glowPaint.shader = sweepShader
            glowPaint.alpha = 58
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, glowPaint)
        }

        borderPaint.shader = sweepShader
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, borderPaint)

        if (withTopHighlight && rect.width() > cornerRadiusPx * 2.4f) {
            val yTop = rect.top + strokeWidthPx
            canvas.drawLine(
                rect.left + cornerRadiusPx,
                yTop,
                rect.right - cornerRadiusPx,
                yTop,
                highlightPaint
            )
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Thin horizontal flowing RGB/aurora energy bar.
 */
class NeonRibbonView(context: Context, private val clock: NeonFlowClock) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val colors = intArrayOf(
        Color.parseColor("#00F0FF"),
        Color.parseColor("#6366F1"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#10B981"),
        Color.parseColor("#00F0FF")
    )
    private var shader: LinearGradient? = null
    private var lastW = 0

    init {
        clock.register { if (isAttachedToWindow) invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (shader == null || lastW != width) {
            lastW = width
            shader = LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.REPEAT)
        }
        matrix.reset()
        matrix.setTranslate(clock.phase * w, 0f)
        shader?.setLocalMatrix(matrix)
        paint.shader = shader
        canvas.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, paint)
    }
}

/**
 * Hero title TextView whose letters continuously shimmer with flowing cyber-aurora colors.
 */
class GradientShimmerTextView(context: Context, private val clock: NeonFlowClock) : TextView(context) {
    private val colors = intArrayOf(
        Color.parseColor("#22D3EE"),
        Color.parseColor("#818CF8"),
        Color.parseColor("#F472B6"),
        Color.parseColor("#34D399"),
        Color.parseColor("#22D3EE")
    )
    private val shaderMatrix = Matrix()
    private var gradient: LinearGradient? = null
    private var lastW = 0

    init {
        setTextColor(Color.WHITE)
        clock.register { if (isAttachedToWindow) invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat().coerceAtLeast(240f)
        if (gradient == null || lastW != width) {
            lastW = width
            gradient = LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.REPEAT)
        }
        shaderMatrix.reset()
        shaderMatrix.setTranslate(clock.phase * w, 0f)
        gradient?.setLocalMatrix(shaderMatrix)
        paint.shader = gradient
        super.onDraw(canvas)
    }
}

/**
 * Tactile neon CTA button with flowing gradient sweep, subtle sheen, and press scale animation.
 */
class NeonActionButton(
    context: Context,
    private val clock: NeonFlowClock,
    private var gradientColors: IntArray,
    private var borderColors: IntArray,
    private val cornerRadiusPx: Float,
    private val animateFlow: Boolean = true
) : Button(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val rect = RectF()
    private val m = Matrix()
    private var bgShader: LinearGradient? = null
    private var shineShader: LinearGradient? = null
    private var borderShader: SweepGradient? = null
    private var lastW = 0
    private var lastH = 0

    init {
        isAllCaps = false
        background = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            stateListAnimator = null
        }
        if (animateFlow) {
            clock.register { if (isAttachedToWindow) invalidate() }
        }
    }

    fun setPalette(fillColors: IntArray, strokeColors: IntArray) {
        gradientColors = fillColors
        borderColors = strokeColors
        bgShader = null
        borderShader = null
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        when (event?.action) {
            MotionEvent.ACTION_DOWN -> {
                animate().scaleX(0.965f).scaleY(0.965f).setDuration(85L).start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w > 4f && h > 4f) {
            val inset = 2.5f
            rect.set(inset, inset, w - inset, h - inset)
            if (bgShader == null || shineShader == null || lastW != width || lastH != height) {
                lastW = width
                lastH = height
                bgShader = LinearGradient(0f, 0f, w * 1.4f, h, gradientColors, null, Shader.TileMode.MIRROR)
                shineShader = LinearGradient(
                    0f, rect.top, 0f, rect.top + rect.height() * 0.45f,
                    Color.argb(46, 255, 255, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
                borderShader = SweepGradient(rect.centerX(), rect.centerY(), borderColors, null)
            }

            if (animateFlow) {
                m.reset()
                m.setTranslate(clock.phase * w * 1.4f, 0f)
                bgShader?.setLocalMatrix(m)
            }
            bgPaint.shader = bgShader
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)

            // Subtle white top inner glass sheen
            shinePaint.shader = shineShader
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, shinePaint)

            if (animateFlow) {
                m.reset()
                m.setRotate(clock.phase * 360f, rect.centerX(), rect.centerY())
                borderShader?.setLocalMatrix(m)
            }
            borderPaint.shader = borderShader
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, borderPaint)
        }
        super.onDraw(canvas)
    }
}

/**
 * Upgraded Animated Cyber Telemetry Arc Gauge (RAM % + Active Slots)
 * with flowing sweep gradients, layered neon bloom, and glowing tip orbs.
 */
class TelemetryArcView(context: Context, private val clock: NeonFlowClock? = null) : View(context) {
    var ramPct: Float = 0f
    var activeSlots: Int = 0
    var totalSlots: Int = 4

    private var smoothRam: Float = 0f
    private var smoothSlots: Float = 0f

    private val density = resources.displayMetrics.density
    private fun dpf(v: Float) = v * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(8f)
        color = Color.parseColor("#18233A")
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(14f)
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(8f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = dpf(17f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = dpf(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val shaderMatrix = Matrix()

    init {
        clock?.register {
            if (isAttachedToWindow) {
                smoothRam += (ramPct.coerceIn(0f, 100f) - smoothRam) * 0.2f
                val targetRatio = if (totalSlots > 0) (activeSlots.toFloat() / totalSlots.toFloat()).coerceIn(0f, 1f) else 0f
                smoothSlots += (targetRatio - smoothSlots) * 0.2f
                invalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val phaseDeg = (clock?.phase ?: 0f) * 360f
        val r = (h * 0.35f).coerceAtMost(dpf(40f))
        val cy = h * 0.48f

        val ramColors = when {
            smoothRam > 85f -> intArrayOf(Color.parseColor("#F43F5E"), Color.parseColor("#FB7185"), Color.parseColor("#EF4444"), Color.parseColor("#F43F5E"))
            smoothRam > 70f -> intArrayOf(Color.parseColor("#F59E0B"), Color.parseColor("#FB923C"), Color.parseColor("#FBBF24"), Color.parseColor("#F59E0B"))
            else -> intArrayOf(Color.parseColor("#00F0FF"), Color.parseColor("#6366F1"), Color.parseColor("#EC4899"), Color.parseColor("#00F0FF"))
        }
        drawGauge(
            canvas,
            cx = w * 0.26f,
            cy = cy,
            r = r,
            ratio = (smoothRam / 100f).coerceIn(0f, 1f),
            colors = ramColors,
            phaseDeg = phaseDeg,
            valueText = "${ramPct.toInt()}%",
            labelText = "SYSTEM RAM"
        )

        val slotColors = intArrayOf(
            Color.parseColor("#10B981"),
            Color.parseColor("#06B6D4"),
            Color.parseColor("#38BDF8"),
            Color.parseColor("#A855F7"),
            Color.parseColor("#10B981")
        )
        val slotRatio = if (clock != null) smoothSlots else if (totalSlots > 0) (activeSlots.toFloat() / totalSlots.toFloat()).coerceIn(0f, 1f) else 0f
        drawGauge(
            canvas,
            cx = w * 0.74f,
            cy = cy,
            r = r,
            ratio = slotRatio,
            colors = slotColors,
            phaseDeg = -phaseDeg,
            valueText = "$activeSlots/$totalSlots",
            labelText = "ACTIVE SLOTS"
        )
    }

    private fun drawGauge(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        ratio: Float,
        colors: IntArray,
        phaseDeg: Float,
        valueText: String,
        labelText: String
    ) {
        val rect = RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(rect, 135f, 270f, false, trackPaint)

        val sweep = (ratio * 270f).coerceAtLeast(if (ratio > 0f) 4f else 0f)
        if (sweep > 0f) {
            val shader = SweepGradient(cx, cy, colors, null)
            shaderMatrix.reset()
            shaderMatrix.setRotate(phaseDeg, cx, cy)
            shader.setLocalMatrix(shaderMatrix)

            glowPaint.shader = shader
            glowPaint.alpha = 72
            canvas.drawArc(rect, 135f, sweep, false, glowPaint)

            arcPaint.shader = shader
            canvas.drawArc(rect, 135f, sweep, false, arcPaint)

            // Glowing leading tip dot
            val tipRad = Math.toRadians((135f + sweep).toDouble())
            val tx = cx + (r * cos(tipRad)).toFloat()
            val ty = cy + (r * sin(tipRad)).toFloat()
            dotPaint.color = Color.argb(120, 255, 255, 255)
            canvas.drawCircle(tx, ty, dpf(5.2f), dotPaint)
            dotPaint.color = Color.WHITE
            canvas.drawCircle(tx, ty, dpf(2.8f), dotPaint)
        }

        canvas.drawText(valueText, cx, cy + dpf(6f), numPaint)
        canvas.drawText(labelText, cx, cy + r + dpf(13f), subPaint)
    }
}

object CyberPalettes {
    val AURORA = intArrayOf(
        Color.parseColor("#00F0FF"),
        Color.parseColor("#6366F1"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#10B981"),
        Color.parseColor("#00F0FF")
    )
    val CYAN_VIOLET = intArrayOf(
        Color.parseColor("#00F0FF"),
        Color.parseColor("#3B82F6"),
        Color.parseColor("#8B5CF6"),
        Color.parseColor("#00F0FF")
    )
    val EMERALD_CYAN = intArrayOf(
        Color.parseColor("#10B981"),
        Color.parseColor("#06B6D4"),
        Color.parseColor("#34D399"),
        Color.parseColor("#10B981")
    )
    val AMBER_GOLD = intArrayOf(
        Color.parseColor("#F59E0B"),
        Color.parseColor("#F97316"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#F59E0B")
    )
    val CRIMSON_MAGENTA = intArrayOf(
        Color.parseColor("#EF4444"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#F43F5E"),
        Color.parseColor("#EF4444")
    )
    val VIOLET_PINK = intArrayOf(
        Color.parseColor("#8B5CF6"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#8B5CF6")
    )
    val SUBTLE_GLASS = intArrayOf(
        Color.parseColor("#1E293B"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#1E293B"),
        Color.parseColor("#A855F7"),
        Color.parseColor("#1E293B")
    )
}
