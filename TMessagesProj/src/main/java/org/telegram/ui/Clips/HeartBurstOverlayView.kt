package org.telegram.ui.Clips

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

class HeartBurstOverlayView(context: Context) : View(context) {

    private class Particle(
        var x: Float,
        var y: Float,
        var vx: Float = 0f,
        var vy: Float = 0f,
        var size: Float = 0f,
        var rotation: Float = 0f,
        var vRot: Float = 0f,
        var color: Int = Color.WHITE,
        var type: Int = TYPE_HEART,
        var emoji: String? = null,
        var startTime: Long = 0L,
        var duration: Long = 0L,
    )

    private val particles = ArrayList<Particle>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val heartPath = Path()
    private val starPath = Path()
    private val random = Random()

    init {
        isClickable = false
        isFocusable = false
        buildPaths()
    }

    private fun buildPaths() {
        heartPath.apply {
            reset()
            moveTo(0f, 0.35f)
            cubicTo(-0.55f, -0.05f, -1.0f, -0.45f, -0.5f, -0.82f)
            cubicTo(-0.22f, -1.02f, -0.03f, -0.78f, 0f, -0.6f)
            cubicTo(0.03f, -0.78f, 0.22f, -1.02f, 0.5f, -0.82f)
            cubicTo(1.0f, -0.45f, 0.55f, -0.05f, 0f, 0.35f)
            close()
        }
        starPath.apply {
            reset()
            moveTo(0f, -1f)
            quadTo(0.18f, -0.18f, 1f, 0f)
            quadTo(0.18f, 0.18f, 0f, 1f)
            quadTo(-0.18f, 0.18f, -1f, 0f)
            quadTo(-0.18f, -0.18f, 0f, -1f)
            close()
        }
    }

    fun burstEmojiAt(x: Float, y: Float, emoji: String, big: Boolean) {
        val now = SystemClock.uptimeMillis()
        val isHeart = ClipItem.isHeartEmoji(emoji)

        particles.add(
            Particle(
                x = x,
                y = y,
                size = dp(if (big) 44f else 28f).toFloat(),
                color = if (isHeart) 0xFFFF375F.toInt() else Color.WHITE,
                type = TYPE_RING,
                startTime = now,
                duration = 280L,
            )
        )

        if (big || !isHeart) {
            particles.add(
                Particle(
                    x = x,
                    y = y,
                    vy = -dp(if (big) 28f else 22f).toFloat(),
                    size = dp(if (big) 42f else 24f).toFloat(),
                    rotation = (random.nextFloat() - 0.5f) * 16f,
                    color = 0xFFFF2D55.toInt(),
                    type = if (isHeart) TYPE_HEART else TYPE_EMOJI,
                    emoji = emoji,
                    startTime = now,
                    duration = if (big) 640L else 520L,
                )
            )
        }

        val count = if (big) 14 else 10
        for (i in 0 until count) {
            val angle = -Math.PI / 2.0 + (random.nextFloat() - 0.5f) * (if (big) 2.4 else 1.9)
            val speed = dp(if (big) 120f else 88f) + random.nextFloat() * dp(if (big) 125f else 85f)
            val p = Particle(
                x = x + (random.nextFloat() - 0.5f) * dp(if (big) 18f else 10f),
                y = y + (random.nextFloat() - 0.5f) * dp(if (big) 18f else 10f),
                vx = cos(angle).toFloat() * speed,
                vy = sin(angle).toFloat() * speed,
                rotation = (random.nextFloat() - 0.5f) * 38f,
                vRot = (random.nextFloat() - 0.5f) * 95f,
                startTime = now + random.nextInt(55),
                duration = 520L + random.nextInt(190),
            )
            when {
                i % 3 == 2 -> {
                    p.type = TYPE_STAR
                    p.size = dp(6f) + random.nextFloat() * dp(5f)
                    p.color = if (i % 2 == 0) 0xFFFFD166.toInt() else Color.WHITE
                }
                !isHeart -> {
                    p.type = TYPE_EMOJI
                    p.emoji = emoji
                    p.size = dp(14f) + random.nextFloat() * dp(if (big) 10f else 7f)
                    p.color = Color.WHITE
                }
                else -> {
                    p.type = TYPE_HEART
                    p.size = dp(9f) + random.nextFloat() * dp(if (big) 12f else 8f)
                    p.color = HEART_COLORS[random.nextInt(HEART_COLORS.size)]
                }
            }
            particles.add(p)
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        if (particles.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        for (i in particles.size - 1 downTo 0) {
            val p = particles[i]
            val elapsed = (now - p.startTime).toFloat()
            if (elapsed < 0f) continue
            val t = elapsed / p.duration.toFloat()
            if (t >= 1f) {
                particles.removeAt(i)
                continue
            }

            if (p.type == TYPE_RING) {
                val eased = 1f - (1f - t) * (1f - t)
                val radius = p.size * (0.28f + 0.92f * eased)
                val alpha = (1f - t) * 0.72f
                ringPaint.color = Color.argb((255 * alpha).toInt(), Color.red(p.color), Color.green(p.color), Color.blue(p.color))
                ringPaint.strokeWidth = maxOf(1f, dp(3f * (1f - t) + 0.6f).toFloat())
                canvas.drawCircle(p.x, p.y, radius, ringPaint)
                continue
            }

            val dt = elapsed / 1000f
            val drag = 1f - 0.35f * t
            val px = p.x + p.vx * dt * drag
            val py = p.y + p.vy * dt * drag + dp(90) * dt * dt
            val scalePop = if (t < 0.22f) (0.35f + (t / 0.22f) * 0.88f) else (1.23f - (t - 0.22f) * 0.56f)
            val alpha = if (t < 0.55f) 1f else maxOf(0f, 1f - (t - 0.55f) / 0.45f)
            val rot = p.rotation + p.vRot * dt

            canvas.save()
            canvas.translate(px, py)
            canvas.rotate(rot)
            val s = p.size * scalePop
            when {
                p.type == TYPE_EMOJI && p.emoji != null -> {
                    textPaint.textSize = s
                    textPaint.alpha = (255 * alpha).toInt()
                    val fm = textPaint.fontMetrics
                    canvas.drawText(p.emoji!!, 0f, -(fm.ascent + fm.descent) / 2f, textPaint)
                }
                p.type == TYPE_STAR -> {
                    paint.color = Color.argb((255 * alpha).toInt(), Color.red(p.color), Color.green(p.color), Color.blue(p.color))
                    canvas.scale(s, s)
                    canvas.drawPath(starPath, paint)
                }
                else -> {
                    paint.color = Color.argb((255 * alpha).toInt(), Color.red(p.color), Color.green(p.color), Color.blue(p.color))
                    canvas.scale(s, s)
                    canvas.translate(0f, 0.28f)
                    canvas.drawPath(heartPath, paint)
                }
            }
            canvas.restore()
        }
        if (particles.isNotEmpty()) postInvalidateOnAnimation()
    }

    companion object {
        private val HEART_COLORS = intArrayOf(
            0xFFFF2D55.toInt(),
            0xFFFF375F.toInt(),
            0xFFFF5E7E.toInt(),
            0xFFFF85A1.toInt(),
            0xFFFFD166.toInt(),
        )
        private const val TYPE_HEART = 0
        private const val TYPE_STAR = 1
        private const val TYPE_EMOJI = 2
        private const val TYPE_RING = 3
    }
}
