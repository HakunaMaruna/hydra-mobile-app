package com.haligali.messenger.miniapp

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Маленькая анимация погоды для виджета.
 * Рисует состояние по коду Open-Meteo: солнце/облака/дождь/снег/гроза/туман.
 */
class WeatherAnimView(context: Context) : View(context) {

    private var code: Int = -1
    private var phase: Float = 0f
    private var animator: ValueAnimator? = null

    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFC86A") }
    private val sunGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#55FFC86A") }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFD27A")
        strokeWidth = dp(1.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val cloudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D7DDE8") }
    private val cloudDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#AEB7C7") }
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8CC8FF")
        strokeWidth = dp(1.2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val snowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F2F7FF") }
    private val fogPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88C9D3DD")
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFEFA0") }

    // Фиксированные "частицы" (дождь/снег) — чтобы не аллоцировать на каждом кадре.
    private val drops = List(10) { Drop(Random.nextFloat(), Random.nextFloat(), 0.7f + Random.nextFloat() * 0.6f) }
    private val flakes = List(8) { Drop(Random.nextFloat(), Random.nextFloat(), 0.4f + Random.nextFloat() * 0.5f) }

    private data class Drop(val x: Float, val y: Float, val s: Float)

    fun setWeather(code: Int) {
        if (this.code == code && animator != null) return
        this.code = code
        start()
        invalidate()
    }

    private fun start() {
        animator?.cancel()
        // Длинный цикл: двигаем фазу 0..1 и считаем смещения в onDraw.
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animator == null) start()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        when {
            code == 0 || code == 1 -> drawSun(canvas, w, h, clouds = code == 1)
            code == 2 -> drawSun(canvas, w, h, clouds = true)
            code == 3 -> drawClouds(canvas, w, h, dark = false)
            code == 45 || code == 48 -> drawFog(canvas, w, h)
            code in 51..57 -> { drawClouds(canvas, w, h, dark = false); drawRain(canvas, w, h, light = true) }
            code in 61..67 || code in 80..82 -> { drawClouds(canvas, w, h, dark = true); drawRain(canvas, w, h, light = code == 61 || code == 80) }
            code in 71..77 || code in 85..86 -> { drawClouds(canvas, w, h, dark = true); drawSnow(canvas, w, h) }
            code in 95..99 -> { drawClouds(canvas, w, h, dark = true); drawRain(canvas, w, h, light = false); drawFlash(canvas, w, h) }
            code < 0 -> { /* нет данных — ничего */ }
            else -> drawClouds(canvas, w, h, dark = false)
        }
    }

    private fun drawSun(canvas: Canvas, w: Float, h: Float, clouds: Boolean) {
        val cx = w * 0.72f
        val cy = h * 0.42f
        val r = h * 0.18f
        val pulse = 1f + 0.06f * sin(phase * Math.PI.toFloat() * 2f)

        // Мягкое свечение
        canvas.drawCircle(cx, cy, r * 2.1f * pulse, sunGlowPaint)
        canvas.drawCircle(cx, cy, r * pulse, sunPaint)

        // Лучи (медленное вращение)
        val rot = phase * 360f
        for (i in 0 until 8) {
            val a = Math.toRadians((rot + i * 45f).toDouble())
            val inner = r * 1.4f
            val outer = r * 2.0f
            val x1 = cx + cos(a).toFloat() * inner
            val y1 = cy + sin(a).toFloat() * inner
            val x2 = cx + cos(a).toFloat() * outer
            val y2 = cy + sin(a).toFloat() * outer
            rayPaint.alpha = (160 + 60 * sin(phase * Math.PI.toFloat() * 2f + i)).toInt().coerceIn(90, 220)
            canvas.drawLine(x1, y1, x2, y2, rayPaint)
        }

        if (clouds) drawCloud(canvas, w * 0.55f, h * 0.62f, w * 0.34f, h * 0.18f, front = true)
    }

    private fun drawClouds(canvas: Canvas, w: Float, h: Float, dark: Boolean) {
        val drift = (phase - 0.5f) * w * 0.06f
        drawCloud(canvas, w * 0.58f + drift, h * 0.46f, w * 0.38f, h * 0.20f, front = false, dark = dark)
        drawCloud(canvas, w * 0.42f - drift * 0.6f, h * 0.62f, w * 0.34f, h * 0.18f, front = true, dark = dark)
    }

    private fun drawCloud(canvas: Canvas, cx: Float, cy: Float, rw: Float, rh: Float, front: Boolean, dark: Boolean = false) {
        val p = if (dark) cloudDarkPaint else cloudPaint
        val base = if (front) p else Paint(p).apply { alpha = 170 }
        val rect = RectF(cx - rw / 2, cy - rh / 2, cx + rw / 2, cy + rh / 2)
        canvas.drawRoundRect(rect, rh, rh, base)
        canvas.drawCircle(cx - rw * 0.22f, cy - rh * 0.25f, rh * 0.75f, base)
        canvas.drawCircle(cx + rw * 0.05f, cy - rh * 0.35f, rh * 0.9f, base)
        canvas.drawCircle(cx + rw * 0.28f, cy - rh * 0.15f, rh * 0.65f, base)
    }

    private fun drawRain(canvas: Canvas, w: Float, h: Float, light: Boolean) {
        val count = if (light) 6 else drops.size
        val baseY = h * 0.55f
        val span = h * 0.45f
        for (i in 0 until count) {
            val d = drops[i]
            val x = w * (0.18f + d.x * 0.64f)
            val y = baseY + ((d.y + phase * d.s) % 1f) * span
            val len = dp(5f) * d.s
            rainPaint.alpha = if (light) 140 else 190
            canvas.drawLine(x, y, x - dp(1.5f), y + len, rainPaint)
        }
    }

    private fun drawSnow(canvas: Canvas, w: Float, h: Float) {
        val baseY = h * 0.52f
        val span = h * 0.46f
        for (i in flakes.indices) {
            val f = flakes[i]
            val sway = sin((phase + f.x) * Math.PI.toFloat() * 2f) * dp(2f)
            val x = w * (0.18f + f.x * 0.64f) + sway
            val y = baseY + ((f.y + phase * f.s * 0.55f) % 1f) * span
            snowPaint.alpha = 180
            canvas.drawCircle(x, y, dp(1.8f) * f.s + dp(0.6f), snowPaint)
        }
    }

    private fun drawFog(canvas: Canvas, w: Float, h: Float) {
        val drift = (phase - 0.5f) * w * 0.10f
        for (i in 0..2) {
            val y = h * (0.52f + i * 0.14f)
            val x1 = w * 0.18f + drift * (if (i % 2 == 0) 1f else -1f)
            val x2 = w * 0.82f + drift * (if (i % 2 == 0) 1f else -1f)
            fogPaint.alpha = 120 - i * 20
            canvas.drawLine(x1, y, x2, y, fogPaint)
        }
    }

    private fun drawFlash(canvas: Canvas, w: Float, h: Float) {
        // Редкая вспышка молнии (маленькая, аккуратная).
        val t = (phase * 4f) % 1f
        if (t < 0.08f || (t > 0.18f && t < 0.24f)) {
            val x = w * 0.58f
            val y = h * 0.58f
            val path = Path()
            path.moveTo(x, y)
            path.lineTo(x - dp(4f), y + dp(8f))
            path.lineTo(x + dp(1f), y + dp(8f))
            path.lineTo(x - dp(2f), y + dp(16f))
            path.lineTo(x + dp(6f), y + dp(6f))
            path.lineTo(x + dp(1f), y + dp(6f))
            path.close()
            canvas.drawPath(path, flashPaint)
            // лёгкая подсветка облака
            flashPaint.alpha = 50
            canvas.drawRoundRect(RectF(w * 0.25f, h * 0.35f, w * 0.85f, h * 0.72f), dp(10f), dp(10f), flashPaint)
            flashPaint.alpha = 255
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
