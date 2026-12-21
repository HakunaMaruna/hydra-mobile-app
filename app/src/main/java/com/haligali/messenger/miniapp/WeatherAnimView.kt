package com.haligali.messenger.miniapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.provider.Settings
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/**
 * Живая анимация погоды для мини-виджета (Open-Meteo weathercode).
 *
 * Дизайн-цели:
 * - 2-3 слоя глубины (дальний/средний/передний) с разной скоростью.
 * - Мягкие петли (фаза 0..1, движение через sin/cos) без скачков.
 * - Плавная смена состояния (crossfade), чтобы погода "перетекала".
 * - Reduced motion: если анимации отключены системой — рисуем статичный кадр.
 *
 * Важно для производительности: без аллокаций в onDraw, фиксированные частицы.
 */
class WeatherAnimView(context: Context) : View(context) {

    // Текущее и предыдущее состояние (для мягкого перехода).
    private var code: Int = -1
    private var prevCode: Int = -1
    private var transition: Float = 1f // 1 = только текущее, 0 = только предыдущее

    // Фазы анимации (0..1). Разные длительности дают "не синхронную" жизнь слоёв.
    private var phaseSlow: Float = 0f
    private var phaseMid: Float = 0f
    private var phaseFast: Float = 0f
    private var slowAnim: ValueAnimator? = null
    private var midAnim: ValueAnimator? = null
    private var fastAnim: ValueAnimator? = null
    private var transitionAnim: ValueAnimator? = null

    // Палитра/кисти (переиспользуются, чтобы не мусорить в кадре).
    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFC86A") }
    private val sunCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFE6A8") }
    private val sunGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#55FFC86A") }
    private val sunGlow2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22FFDFA0") }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFD27A")
        strokeWidth = dp(1.4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val cloudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D7DDE8") }
    private val cloudDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#AEB7C7") }
    private val cloudBackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#99C7D2E3") }
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8CC8FF")
        strokeWidth = dp(1.1f)
        strokeCap = Paint.Cap.ROUND
    }
    private val rainSoftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#669BC7F5")
        strokeWidth = dp(1f)
        strokeCap = Paint.Cap.ROUND
    }
    private val snowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F2F7FF") }
    private val fogPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88C9D3DD")
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFF2A8") }
    private val flashGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#33FFF2A8") }

    // Переиспользуемые объекты геометрии.
    private val rect = RectF()
    private val boltPath = Path()

    // Фиксированные частицы: x/y — позиция в сетке, s — скорость/масштаб, a — амплитуда покачивания.
    private data class Drop(val x: Float, val y: Float, val s: Float, val a: Float)
    private val dropsFar = List(8) { Drop(Random.nextFloat(), Random.nextFloat(), 0.45f + Random.nextFloat() * 0.25f, 0.2f + Random.nextFloat() * 0.4f) }
    private val dropsNear = List(12) { Drop(Random.nextFloat(), Random.nextFloat(), 0.85f + Random.nextFloat() * 0.45f, 0.4f + Random.nextFloat() * 0.6f) }
    private val flakesFar = List(7) { Drop(Random.nextFloat(), Random.nextFloat(), 0.25f + Random.nextFloat() * 0.2f, 0.4f + Random.nextFloat() * 0.5f) }
    private val flakesNear = List(9) { Drop(Random.nextFloat(), Random.nextFloat(), 0.45f + Random.nextFloat() * 0.35f, 0.7f + Random.nextFloat() * 0.8f) }

    fun setWeather(newCode: Int) {
        if (this.code == newCode && (slowAnim != null || !animationsEnabled())) return
        val old = this.code
        this.code = newCode
        // Плавный переход: показываем предыдущее состояние и "проявляем" новое.
        if (old >= 0 && old != newCode && animationsEnabled()) {
            prevCode = old
            transition = 0f
            transitionAnim?.cancel()
            transitionAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 420L
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                addUpdateListener { transition = it.animatedValue as Float; invalidate() }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) { prevCode = -1; transition = 1f }
                })
                start()
            }
        } else {
            prevCode = -1
            transition = 1f
        }
        startIfNeeded()
        invalidate()
    }

    private fun animationsEnabled(): Boolean {
        // Уважаем системное "Отключение анимации" / reduced motion.
        return try {
            val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            scale > 0f && ValueAnimator.areAnimatorsEnabled()
        } catch (_: Throwable) {
            ValueAnimator.areAnimatorsEnabled()
        }
    }

    private fun startIfNeeded() {
        if (!animationsEnabled()) {
            stopAnimators()
            // Статичный "красивый" кадр (середина цикла), без движения.
            phaseSlow = 0.22f; phaseMid = 0.35f; phaseFast = 0.15f
            return
        }
        if (slowAnim != null) return
        // Несинхронные циклы: задний план медленнее, передний живее.
        slowAnim = loop(7200L) { phaseSlow = it }
        midAnim = loop(4200L) { phaseMid = it }
        fastAnim = loop(2400L) { phaseFast = it }
    }

    private fun loop(durationMs: Long, onTick: (Float) -> Unit): ValueAnimator {
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { onTick(it.animatedValue as Float); invalidate() }
            start()
        }
    }

    private fun stopAnimators() {
        slowAnim?.cancel(); slowAnim = null
        midAnim?.cancel(); midAnim = null
        fastAnim?.cancel(); fastAnim = null
        // transitionAnim не трогаем резко здесь; он сам закончится/не нужен в static режиме.
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startIfNeeded()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // Экономим батарею: вне экрана анимацию останавливаем.
        if (visibility == VISIBLE) startIfNeeded() else stopAnimators()
    }

    override fun onDetachedFromWindow() {
        stopAnimators()
        transitionAnim?.cancel(); transitionAnim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Рисуем предыдущее состояние (затухает) и текущее (проявляется).
        if (prevCode >= 0 && transition < 1f) {
            val a = ((1f - transition) * 255f).toInt().coerceIn(0, 255)
            drawState(canvas, w, h, prevCode, a)
        }
        val aNow = (transition * 255f).toInt().coerceIn(0, 255)
        drawState(canvas, w, h, code, aNow)
    }

    private fun drawState(canvas: Canvas, w: Float, h: Float, weatherCode: Int, alpha: Int) {
        if (weatherCode < 0 || alpha <= 0) return
        when {
            weatherCode == 0 -> drawClear(canvas, w, h, alpha, fewClouds = false)
            weatherCode == 1 -> drawClear(canvas, w, h, alpha, fewClouds = true)
            weatherCode == 2 -> drawPartlyCloudy(canvas, w, h, alpha)
            weatherCode == 3 -> drawOvercast(canvas, w, h, alpha)
            weatherCode == 45 || weatherCode == 48 -> drawFog(canvas, w, h, alpha)
            weatherCode in 51..57 -> { drawOvercast(canvas, w, h, alpha); drawRain(canvas, w, h, alpha, intensity = 0) }
            weatherCode in 61..67 || weatherCode in 80..82 -> { drawOvercast(canvas, w, h, alpha); drawRain(canvas, w, h, alpha, intensity = if (weatherCode == 61 || weatherCode == 80) 1 else 2) }
            weatherCode in 71..77 || weatherCode in 85..86 -> { drawOvercast(canvas, w, h, alpha); drawSnow(canvas, w, h, alpha, heavy = weatherCode == 75 || weatherCode == 86) }
            weatherCode in 95..99 -> { drawOvercast(canvas, w, h, alpha); drawRain(canvas, w, h, alpha, intensity = 2); drawFlash(canvas, w, h, alpha) }
            else -> drawOvercast(canvas, w, h, alpha)
        }
    }

    // ---------- СОЛНЦЕ / ЯСНО ----------

    private fun drawClear(canvas: Canvas, w: Float, h: Float, alpha: Int, fewClouds: Boolean) {
        val cx = w * 0.72f
        val cy = h * 0.40f
        val r = h * 0.17f
        // "Дыхание" свечения: две синусоиды с разной скоростью = живее, но спокойно.
        val breathe = 1f + 0.05f * sin(phaseMid * Math.PI.toFloat() * 2f) + 0.02f * sin(phaseSlow * Math.PI.toFloat() * 2f)
        val glowA = (alpha * (0.28f + 0.06f * sin(phaseSlow * Math.PI.toFloat() * 2f))).toInt().coerceIn(0, 255)

        sunGlow2Paint.alpha = (glowA * 0.6f).toInt()
        canvas.drawCircle(cx, cy, r * 2.6f * breathe, sunGlow2Paint)
        sunGlowPaint.alpha = glowA
        canvas.drawCircle(cx, cy, r * 1.9f * breathe, sunGlowPaint)

        sunPaint.alpha = alpha
        canvas.drawCircle(cx, cy, r * breathe, sunPaint)
        sunCorePaint.alpha = (alpha * 0.75f).toInt()
        canvas.drawCircle(cx - r * 0.15f, cy - r * 0.15f, r * 0.55f * breathe, sunCorePaint)

        // Лучи: медленное вращение + лёгкая пульсация длины.
        val rot = phaseSlow * 360f
        for (i in 0 until 8) {
            val a = Math.toRadians((rot + i * 45f).toDouble())
            val pulse = 0.92f + 0.08f * sin(phaseMid * Math.PI.toFloat() * 2f + i * 0.7f)
            val inner = r * 1.35f
            val outer = r * (2.05f * pulse)
            rayPaint.alpha = (alpha * (0.45f + 0.20f * ((sin(phaseMid * Math.PI.toFloat() * 2f + i) + 1f) / 2f))).toInt().coerceIn(0, 255)
            canvas.drawLine(
                cx + cos(a).toFloat() * inner, cy + sin(a).toFloat() * inner,
                cx + cos(a).toFloat() * outer, cy + sin(a).toFloat() * outer,
                rayPaint
            )
        }

        if (fewClouds) {
            // Маленькое облако на переднем плане — намёк на "переменную".
            drawCloud(canvas, w * 0.56f + drift(w, 0.018f, phaseSlow), h * 0.66f, w * 0.30f, h * 0.16f, alpha, dark = false, layer = 1)
        }
    }

    private fun drawPartlyCloudy(canvas: Canvas, w: Float, h: Float, alpha: Int) {
        // Солнце чуть дальше/выше + облака поверх (глубина).
        drawClear(canvas, w, h, alpha, fewClouds = false)
        drawCloud(canvas, w * 0.62f + drift(w, 0.012f, phaseSlow), h * 0.46f, w * 0.34f, h * 0.18f, (alpha * 0.75f).toInt(), dark = false, layer = 0)
        drawCloud(canvas, w * 0.44f + drift(w, 0.028f, phaseMid), h * 0.66f, w * 0.36f, h * 0.19f, alpha, dark = false, layer = 1)
    }

    private fun drawOvercast(canvas: Canvas, w: Float, h: Float, alpha: Int) {
        // Три слоя облаков: дальний (медленный, бледный) -> передний (контрастнее).
        drawCloud(canvas, w * 0.62f + drift(w, 0.010f, phaseSlow), h * 0.38f, w * 0.42f, h * 0.20f, (alpha * 0.45f).toInt(), dark = false, layer = 0)
        drawCloud(canvas, w * 0.36f + drift(w, 0.020f, phaseMid), h * 0.54f, w * 0.40f, h * 0.20f, (alpha * 0.75f).toInt(), dark = false, layer = 1)
        drawCloud(canvas, w * 0.56f + drift(w, 0.030f, phaseMid), h * 0.68f, w * 0.38f, h * 0.20f, alpha, dark = true, layer = 2)
    }

    // ---------- ОБЛАКА / ТУМАН / ОСАДКИ ----------

    private fun drawCloud(canvas: Canvas, cx: Float, cy: Float, rw: Float, rh: Float, alpha: Int, dark: Boolean, layer: Int) {
        val p = when {
            layer == 0 -> cloudBackPaint
            dark -> cloudDarkPaint
            else -> cloudPaint
        }
        p.alpha = alpha
        rect.set(cx - rw / 2, cy - rh / 2, cx + rw / 2, cy + rh / 2)
        canvas.drawRoundRect(rect, rh, rh, p)
        canvas.drawCircle(cx - rw * 0.22f, cy - rh * 0.25f, rh * 0.75f, p)
        canvas.drawCircle(cx + rw * 0.05f, cy - rh * 0.35f, rh * 0.90f, p)
        canvas.drawCircle(cx + rw * 0.28f, cy - rh * 0.15f, rh * 0.65f, p)
    }

    private fun drawFog(canvas: Canvas, w: Float, h: Float, alpha: Int) {
        // Слои тумана плывут в разных направлениях/скоростях.
        for (i in 0..3) {
            val y = h * (0.42f + i * 0.12f)
            val dir = if (i % 2 == 0) 1f else -1f
            val phase = if (i % 2 == 0) phaseSlow else phaseMid
            val dx = drift(w, 0.05f - i * 0.006f, phase) * dir
            fogPaint.alpha = ((alpha * (0.42f - i * 0.06f)).toInt()).coerceIn(0, 255)
            fogPaint.strokeWidth = dp(1.8f - i * 0.15f)
            canvas.drawLine(w * 0.16f + dx, y, w * 0.84f + dx, y, fogPaint)
        }
        // Лёгкая "дымка" сверху для глубины.
        fogPaint.alpha = (alpha * 0.10f).toInt()
        rect.set(w * 0.12f, h * 0.28f, w * 0.88f, h * 0.78f)
        canvas.drawRoundRect(rect, dp(10f), dp(10f), fogPaint)
    }

    private fun drawRain(canvas: Canvas, w: Float, h: Float, alpha: Int, intensity: Int) {
        // intensity: 0 морось, 1 дождь, 2 сильный/ливень
        val wind = w * if (intensity >= 2) 0.035f else 0.018f
        val baseY = h * 0.56f
        val span = h * 0.44f

        // Дальний слой: короче, прозрачнее, медленнее.
        val farCount = when (intensity) { 0 -> 5; 1 -> 7; else -> dropsFar.size }
        for (i in 0 until farCount) {
            val d = dropsFar[i]
            val x = w * (0.18f + d.x * 0.64f) + wind * 0.4f
            val y = baseY + ((d.y + phaseMid * d.s) % 1f) * span
            val len = dp(3.5f) * d.s
            rainSoftPaint.alpha = (alpha * if (intensity == 0) 0.22f else 0.32f).toInt()
            canvas.drawLine(x, y, x - wind * 0.15f, y + len, rainSoftPaint)
        }

        // Передний слой: быстрее и ярче.
        val nearCount = when (intensity) { 0 -> 6; 1 -> 9; else -> dropsNear.size }
        for (i in 0 until nearCount) {
            val d = dropsNear[i]
            val x = w * (0.14f + d.x * 0.72f) + wind
            val y = baseY + ((d.y + phaseFast * d.s) % 1f) * span
            val len = dp(5.5f) * d.s
            rainPaint.alpha = (alpha * when (intensity) { 0 -> 0.35f; 1 -> 0.55f; else -> 0.72f }).toInt()
            rainPaint.strokeWidth = dp(if (intensity >= 2) 1.2f else 1.0f)
            canvas.drawLine(x, y, x - wind * 0.25f, y + len, rainPaint)
        }
    }

    private fun drawSnow(canvas: Canvas, w: Float, h: Float, alpha: Int, heavy: Boolean) {
        val baseY = h * 0.52f
        val span = h * 0.48f
        val wind = w * 0.02f

        // Дальний снег — мелкий и медленный.
        val farCount = if (heavy) flakesFar.size else max(4, flakesFar.size - 2)
        for (i in 0 until farCount) {
            val f = flakesFar[i]
            val sway = sin((phaseSlow + f.x) * Math.PI.toFloat() * 2f) * dp(1.5f) * f.a
            val x = w * (0.18f + f.x * 0.64f) + sway + wind * 0.3f
            val y = baseY + ((f.y + phaseMid * f.s * 0.55f) % 1f) * span
            snowPaint.alpha = (alpha * 0.35f).toInt()
            canvas.drawCircle(x, y, dp(1.2f) * f.s + dp(0.4f), snowPaint)
        }

        // Ближний снег — крупнее, с покачиванием.
        val nearCount = if (heavy) flakesNear.size else max(5, flakesNear.size - 2)
        for (i in 0 until nearCount) {
            val f = flakesNear[i]
            val sway = sin((phaseMid + f.y) * Math.PI.toFloat() * 2f) * dp(3.0f) * f.a
            val x = w * (0.14f + f.x * 0.72f) + sway + wind
            val y = baseY + ((f.y + phaseFast * f.s * 0.35f) % 1f) * span
            snowPaint.alpha = (alpha * 0.78f).toInt()
            canvas.drawCircle(x, y, dp(2.0f) * f.s + dp(0.7f), snowPaint)
        }
    }

    private fun drawFlash(canvas: Canvas, w: Float, h: Float, alpha: Int) {
        // Редкая молния: два коротких импульса в "окне", потом долго тихо.
        val t = (phaseSlow * 3f) % 1f
        val pulse = when {
            t < 0.05f -> 1f - (t / 0.05f) * 0.3f
            t in 0.10f..0.14f -> 0.8f
            else -> 0f
        }
        if (pulse <= 0f) return

        // Мягкая подсветка облака.
        flashGlowPaint.alpha = (alpha * 0.18f * pulse).toInt()
        rect.set(w * 0.28f, h * 0.34f, w * 0.84f, h * 0.72f)
        canvas.drawRoundRect(rect, dp(12f), dp(12f), flashGlowPaint)

        // Зигзаг молнии.
        val x = w * 0.60f
        val y = h * 0.56f
        boltPath.reset()
        boltPath.moveTo(x, y)
        boltPath.lineTo(x - dp(3.5f), y + dp(7f))
        boltPath.lineTo(x + dp(1.5f), y + dp(7.5f))
        boltPath.lineTo(x - dp(2f), y + dp(15f))
        boltPath.lineTo(x + dp(6f), y + dp(6f))
        boltPath.lineTo(x + dp(1.5f), y + dp(5.5f))
        boltPath.close()
        flashPaint.alpha = (alpha * 0.95f * pulse).toInt()
        canvas.drawPath(boltPath, flashPaint)
    }

    // ---------- УТИЛИТЫ ----------

    /** Мягкий горизонтальный дрейф слоя (-amp..+amp) без рывков по петле. */
    private fun drift(w: Float, ampFraction: Float, phase: Float): Float {
        return sin(phase * Math.PI.toFloat() * 2f) * w * ampFraction
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
