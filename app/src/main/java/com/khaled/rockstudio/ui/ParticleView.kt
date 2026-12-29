package com.khaled.rockstudio.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight festive New Year 2027 golden/cyan floating sparkles.
 * Automatically pauses when the Activity goes into the background so zero CPU/battery is used during PUBG.
 */
class ParticleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Particle(
        var x: Float,
        var y: Float,
        val radius: Float,
        val speedY: Float,
        val speedX: Float,
        val colorRgb: Int,
        val phase: Float
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particles = ArrayList<Particle>(26)
    private var running = true
    private var tick = 0f

    private val colors = intArrayOf(
        0xF5C65B, // Gold
        0xFFE298, // Bright Gold
        0x38BDF8, // HDR Cyan
        0xFFFFFF  // Diamond Sparkle
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        particles.clear()
        if (w <= 0 || h <= 0) return
        val rng = Random(2027)
        repeat(26) { idx ->
            particles.add(
                Particle(
                    x = rng.nextFloat() * w,
                    y = rng.nextFloat() * h,
                    radius = rng.nextFloat() * 3.5f + 1.5f,
                    speedY = rng.nextFloat() * 0.9f + 0.35f,
                    speedX = (rng.nextFloat() - 0.5f) * 0.45f,
                    colorRgb = colors[idx % colors.size],
                    phase = rng.nextFloat() * 6.28f
                )
            )
        }
    }

    fun setActive(active: Boolean) {
        running = active
        if (active) postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (particles.isEmpty()) return
        tick += 0.045f
        val w = width.toFloat()
        val h = height.toFloat()

        for (p in particles) {
            if (running) {
                p.y -= p.speedY
                p.x += p.speedX
                if (p.y < -12f) {
                    p.y = h + 12f
                    p.x = (p.x + w * 0.37f) % w
                }
                if (p.x < -12f) p.x = w + 12f
                if (p.x > w + 12f) p.x = -12f
            }
            val pulse = 0.55f + 0.45f * sin(tick + p.phase)
            val alpha = (pulse * 145).toInt().coerceIn(20, 210)
            paint.color = (alpha shl 24) or p.colorRgb
            canvas.drawCircle(p.x, p.y, p.radius, paint)
        }

        if (running) {
            postInvalidateDelayed(33L) // ~30fps ultra-light rendering
        }
    }
}
