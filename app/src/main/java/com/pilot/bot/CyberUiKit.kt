package com.pilot.bot

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.sin

/**
 * Ultra-lightweight shared animation clock (20 FPS) for flowing neon colors.
 * Uses a deterministic Main-Looper Handler instead of ValueAnimator so it is
 * immune to animator_duration_scale=0 bugs on cloud phones and never tight-loops.
 */
class NeonFlowClock {
    private val tickCallbacks = ArrayList<() -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var startUptimeMs = 0L

    @Volatile
    var safeRenderMode: Boolean = false

    @Volatile
    var phase: Float = 0f
        private set

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!running || safeRenderMode) return
            val elapsed = (SystemClock.uptimeMillis() - startUptimeMs) % 7000L
            phase = elapsed.toFloat() / 7000f
            val count = tickCallbacks.size
            for (i in 0 until count) {
                if (i < tickCallbacks.size) {
                    runCatching { tickCallbacks[i]() }
                }
            }
            if (running && !safeRenderMode) {
                // While Auto-Rejoiner is running Roblox clones on top, drop UI glow redraws to 1 FPS
                // so SurfaceFlinger & GPU give 100% bandwidth to the Roblox games!
                val delayMs = if (Rejoiner.isRunning()) 1000L else 66L
                handler.postDelayed(this, delayMs)
            }
        }
    }

    fun register(onTick: () -> Unit) {
        if (!safeRenderMode) tickCallbacks.add(onTick)
    }

    fun clear() {
        stop()
        tickCallbacks.clear()
    }

    fun start() {
        if (running || safeRenderMode) return
        running = true
        if (startUptimeMs == 0L) {
            startUptimeMs = SystemClock.uptimeMillis()
        }
        handler.removeCallbacks(frameRunnable)
        handler.post(frameRunnable)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(frameRunnable)
    }
}

/**
 * Deep obsidian background with gently drifting cached aurora orbs.
 * Zero shader allocations inside onDraw (uses setLocalMatrix).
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
    private val orbMatrix = Matrix()
    private val bgColor = Color.parseColor("#070B16")
    private val blackoutColor = Color.parseColor("#020408")

    private var orb1Shader: RadialGradient? = null
    private var orb2Shader: RadialGradient? = null
    private var orb3Shader: RadialGradient? = null
    private var orbR1 = 100f
    private var orbR2 = 100f
    private var orbR3 = 100f
    private var lastW = 0
    private var lastH = 0

    init {
        setWillNotDraw(false)
        // Drawn on demand only (never invalidates the full-screen FrameLayout every 66ms)
    }

    private fun ensureShaders(w: Float) {
        orbR1 = (w * 0.60f).coerceAtLeast(120f)
        orbR2 = (w * 0.54f).coerceAtLeast(120f)
        orbR3 = (w * 0.58f).coerceAtLeast(120f)
        orb1Shader = RadialGradient(0f, 0f, orbR1, intArrayOf(Color.argb(60, 0, 229, 255), Color.TRANSPARENT), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        orb2Shader = RadialGradient(0f, 0f, orbR2, intArrayOf(Color.argb(56, 139, 92, 246), Color.TRANSPARENT), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        orb3Shader = RadialGradient(0f, 0f, orbR3, intArrayOf(Color.argb(42, 236, 72, 153), Color.TRANSPARENT), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        runCatching {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 12f || h <= 12f) return

            canvas.drawColor(if (blackoutMode) blackoutColor else bgColor)
            if (blackoutMode || clock.safeRenderMode) return

            if (orb1Shader == null || lastW != width || lastH != height) {
                lastW = width
                lastH = height
                ensureShaders(w)
            }

            drawCachedOrb(canvas, orb1Shader, orbR1, w * 0.22f, h * 0.14f)
            drawCachedOrb(canvas, orb2Shader, orbR2, w * 0.84f, h * 0.36f)
            drawCachedOrb(canvas, orb3Shader, orbR3, w * 0.48f, h * 0.86f)
        }
    }

    private fun drawCachedOrb(canvas: Canvas, shader: RadialGradient?, r: Float, cx: Float, cy: Float) {
        if (shader == null) return
        orbMatrix.reset()
        orbMatrix.setTranslate(cx, cy)
        shader.setLocalMatrix(orbMatrix)
        orbPaint.shader = shader
        canvas.drawCircle(cx, cy, r, orbPaint)
    }
}

/**
 * Glassmorphic dark card with smooth rotating sweep-gradient neon border.
 * Zero allocations inside draw().
 */
class AnimatedNeonCardDrawable(
    private val clock: NeonFlowClock,
    private val fillColor: Int,
    private val sweepColors: IntArray,
    private val cornerRadiusPx: Float,
    private val strokeWidthPx: Float,
    private val withGlow: Boolean = true,
    private val animateFlow: Boolean = true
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
        strokeWidth = strokeWidthPx * 2.4f
        alpha = 52
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (strokeWidthPx * 0.7f).coerceAtLeast(1f)
        color = Color.argb(36, 255, 255, 255)
    }
    private val rect = RectF()
    private val shaderMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var lastW = -1
    private var lastH = -1

    init {
        if (animateFlow && !clock.safeRenderMode) {
            clock.register { invalidateSelf() }
        }
    }

    override fun draw(canvas: Canvas) {
        runCatching {
            val b = bounds
            if (b.width() <= 12 || b.height() <= 12) return

            val inset = if (withGlow && !clock.safeRenderMode) strokeWidthPx * 1.4f else strokeWidthPx
            rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
            if (rect.width() <= 4f || rect.height() <= 4f) return

            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)

            if (clock.safeRenderMode) {
                borderPaint.shader = null
                borderPaint.color = sweepColors.firstOrNull() ?: Color.CYAN
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, borderPaint)
                return
            }

            if (sweepShader == null || lastW != b.width() || lastH != b.height()) {
                lastW = b.width()
                lastH = b.height()
                sweepShader = SweepGradient(rect.centerX(), rect.centerY(), sweepColors, null)
            }

            if (animateFlow) {
                shaderMatrix.reset()
                shaderMatrix.setRotate(clock.phase * 360f, rect.centerX(), rect.centerY())
                sweepShader?.setLocalMatrix(shaderMatrix)
            }

            if (withGlow) {
                glowPaint.shader = sweepShader
                glowPaint.alpha = 52
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, glowPaint)
            }

            borderPaint.shader = sweepShader
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, borderPaint)

            if (rect.width() > cornerRadiusPx * 2.4f) {
                val yTop = rect.top + strokeWidthPx
                canvas.drawLine(rect.left + cornerRadiusPx, yTop, rect.right - cornerRadiusPx, yTop, highlightPaint)
            }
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
 * Thin horizontal flowing RGB/aurora energy bar. Zero allocations in onDraw().
 */
class NeonRibbonView(context: Context, private val clock: NeonFlowClock) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val colors = intArrayOf(
        Color.parseColor("#00F0FF"),
        Color.parseColor("#6366F1"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#10B981"),
        Color.parseColor("#00F0FF")
    )
    private var shader: LinearGradient? = null
    private var lastW = 0

    init {
        clock.register { if (isAttachedToWindow) invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        runCatching {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 8f || h <= 0f) return
            if (clock.safeRenderMode) {
                paint.shader = null
                paint.color = Color.parseColor("#22D3EE")
                canvas.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, paint)
                return
            }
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
}

/**
 * Hero title TextView whose letters shimmer with flowing cyber-aurora colors.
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
        setTextColor(if (clock.safeRenderMode) Color.parseColor("#38BDF8") else Color.WHITE)
        if (!clock.safeRenderMode) {
            clock.register { if (isAttachedToWindow) invalidate() }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (clock.safeRenderMode) {
            paint.shader = null
            super.onDraw(canvas)
            return
        }
        val shaderApplied = runCatching {
            val w = width.toFloat().coerceAtLeast(220f)
            if (gradient == null || lastW != width) {
                lastW = width
                gradient = LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.REPEAT)
            }
            shaderMatrix.reset()
            shaderMatrix.setTranslate(clock.phase * w, 0f)
            gradient?.setLocalMatrix(shaderMatrix)
            paint.shader = gradient
            true
        }.getOrDefault(false)
        if (!shaderApplied) {
            paint.shader = null
        }
        super.onDraw(canvas)
    }
}

/**
 * Tactile neon CTA button with flowing gradient sweep, cached shaders, and press scale animation.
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
        if (gradientColors.contentEquals(fillColors) && borderColors.contentEquals(strokeColors)) return
        gradientColors = fillColors
        borderColors = strokeColors
        bgShader = null
        borderShader = null
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        runCatching {
            when (event?.action) {
                MotionEvent.ACTION_DOWN -> animate().scaleX(0.97f).scaleY(0.97f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        runCatching {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w > 12f && h > 12f) {
                val inset = 2.5f
                rect.set(inset, inset, w - inset, h - inset)
                if (clock.safeRenderMode) {
                    bgPaint.shader = null
                    bgPaint.color = gradientColors.firstOrNull() ?: Color.parseColor("#0284C7")
                    canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)
                    borderPaint.shader = null
                    borderPaint.color = borderColors.firstOrNull() ?: Color.parseColor("#38BDF8")
                    canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, borderPaint)
                } else {
                    if (bgShader == null || shineShader == null || lastW != width || lastH != height) {
                        lastW = width
                        lastH = height
                        bgShader = LinearGradient(0f, 0f, w * 1.4f, h, gradientColors, null, Shader.TileMode.MIRROR)
                        shineShader = LinearGradient(
                            0f, rect.top, 0f, rect.top + rect.height() * 0.45f,
                            Color.argb(44, 255, 255, 255),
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
            }
        }
        super.onDraw(canvas)
    }
}

/**
 * Animated Dual-Ring Cyber Telemetry Gauge with CACHED SweepGradients (zero per-frame allocations).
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
        strokeWidth = dpf(8.5f)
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
        strokeWidth = dpf(8.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = dpf(19f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = dpf(9.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val rect1 = RectF()
    private val rect2 = RectF()
    private val shaderMatrix = Matrix()
    private var ramShader: SweepGradient? = null
    private var slotShader: SweepGradient? = null
    private var lastW = 0
    private var lastH = 0
    private var lastRamTier = -1

    init {
        if (clock?.safeRenderMode != true) {
            clock?.register {
                if (isAttachedToWindow) {
                    smoothRam += (ramPct.coerceIn(0f, 100f) - smoothRam) * 0.25f
                    val targetRatio = if (totalSlots > 0) (activeSlots.toFloat() / totalSlots.toFloat()).coerceIn(0f, 1f) else 0f
                    smoothSlots += (targetRatio - smoothSlots) * 0.25f
                    invalidate()
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        runCatching {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 40f || h <= 40f) return

            val safe = clock?.safeRenderMode == true
            val phaseDeg = (clock?.phase ?: 0f) * 360f
            val r = (h * 0.36f).coerceAtMost(dpf(42f))
            val cy = h * 0.46f
            val cx1 = w * 0.26f
            val cx2 = w * 0.74f

            val displayRam = if (safe || clock == null) ramPct.coerceIn(0f, 100f) else smoothRam
            val ramTier = when {
                displayRam > 85f -> 2
                displayRam > 70f -> 1
                else -> 0
            }

            if (lastW != width || lastH != height || lastRamTier != ramTier || (!safe && (ramShader == null || slotShader == null))) {
                lastW = width
                lastH = height
                lastRamTier = ramTier
                rect1.set(cx1 - r, cy - r, cx1 + r, cy + r)
                rect2.set(cx2 - r, cy - r, cx2 + r, cy + r)
                if (!safe) {
                    val ramColors = when (ramTier) {
                        2 -> intArrayOf(Color.parseColor("#F43F5E"), Color.parseColor("#FB7185"), Color.parseColor("#EF4444"), Color.parseColor("#F43F5E"))
                        1 -> intArrayOf(Color.parseColor("#F59E0B"), Color.parseColor("#FB923C"), Color.parseColor("#FBBF24"), Color.parseColor("#F59E0B"))
                        else -> intArrayOf(Color.parseColor("#00F0FF"), Color.parseColor("#6366F1"), Color.parseColor("#EC4899"), Color.parseColor("#00F0FF"))
                    }
                    val slotColors = intArrayOf(
                        Color.parseColor("#10B981"),
                        Color.parseColor("#06B6D4"),
                        Color.parseColor("#38BDF8"),
                        Color.parseColor("#A855F7"),
                        Color.parseColor("#10B981")
                    )
                    ramShader = SweepGradient(cx1, cy, ramColors, null)
                    slotShader = SweepGradient(cx2, cy, slotColors, null)
                }
            }

            val ramSolid = when (ramTier) {
                2 -> Color.parseColor("#F43F5E")
                1 -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#22D3EE")
            }
            val slotSolid = Color.parseColor("#10B981")

            drawGauge(canvas, rect1, cx1, cy, r, (displayRam / 100f).coerceIn(0f, 1f), if (safe) null else ramShader, ramSolid, phaseDeg, "${ramPct.toInt()}%", "MEMORY")
            val slotRatio = if (clock != null && !safe) smoothSlots else if (totalSlots > 0) (activeSlots.toFloat() / totalSlots.toFloat()).coerceIn(0f, 1f) else 0f
            drawGauge(canvas, rect2, cx2, cy, r, slotRatio, if (safe) null else slotShader, slotSolid, -phaseDeg, "$activeSlots/$totalSlots", "ONLINE SLOTS")
        }
    }

    private fun drawGauge(
        canvas: Canvas,
        rect: RectF,
        cx: Float,
        cy: Float,
        r: Float,
        ratio: Float,
        shader: SweepGradient?,
        solidColor: Int,
        phaseDeg: Float,
        valueText: String,
        labelText: String
    ) {
        canvas.drawArc(rect, 135f, 270f, false, trackPaint)
        val sweep = (ratio * 270f).coerceAtLeast(if (ratio > 0f) 5f else 0f)
        if (sweep > 0f) {
            if (shader != null) {
                shaderMatrix.reset()
                shaderMatrix.setRotate(phaseDeg, cx, cy)
                shader.setLocalMatrix(shaderMatrix)

                glowPaint.shader = shader
                glowPaint.alpha = 64
                canvas.drawArc(rect, 135f, sweep, false, glowPaint)

                arcPaint.shader = shader
                canvas.drawArc(rect, 135f, sweep, false, arcPaint)
            } else {
                arcPaint.shader = null
                arcPaint.color = solidColor
                canvas.drawArc(rect, 135f, sweep, false, arcPaint)
            }

            val tipRad = Math.toRadians((135f + sweep).toDouble())
            val tx = cx + (r * cos(tipRad)).toFloat()
            val ty = cy + (r * sin(tipRad)).toFloat()
            dotPaint.color = Color.argb(115, 255, 255, 255)
            canvas.drawCircle(tx, ty, dpf(5f), dotPaint)
            dotPaint.color = Color.WHITE
            canvas.drawCircle(tx, ty, dpf(2.6f), dotPaint)
        }
        canvas.drawText(valueText, cx, cy + dpf(6f), numPaint)
        canvas.drawText(labelText, cx, cy + r + dpf(14f), subPaint)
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
    val SUBTLE_GLASS = intArrayOf(
        Color.parseColor("#1E293B"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#1E293B"),
        Color.parseColor("#A855F7"),
        Color.parseColor("#1E293B")
    )
}
