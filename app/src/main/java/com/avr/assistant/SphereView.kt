package com.avr.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class SphereView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class State { IDLE, LISTENING, SPEAKING }

    var state = State.IDLE
        set(value) {
            field = value
            invalidate()
        }

    private class Point3(val x: Float, val y: Float, val z: Float)

    private class Ring(
        val radius: Float,
        val tiltX: Float,
        val tiltZ: Float,
        val speed: Float,
        val color: Int,
        val width: Float,
        val gap: Int
    )

    private val gold = Color.parseColor("#D4AF37")
    private val goldLight = Color.parseColor("#F3D98B")
    private val silver = Color.parseColor("#E2E4E9")
    private val titanium = Color.parseColor("#9BB0C1")

    private val rings = listOf(
        Ring(0.82f, 1.7f, -1.0f, -1.3f, goldLight, 1.2f, 4),
        Ring(1.00f, 1.2f, 0.3f, 0.9f, gold, 2.4f, 0),
        Ring(1.17f, -0.9f, -0.5f, -0.6f, silver, 1.4f, 9),
        Ring(1.33f, 0.5f, 1.1f, 0.4f, titanium, 1.0f, 3)
    )

    // Fibonacci dağılımıyla parçacık küresi
    private val particles = Array(240) { i ->
        val y = 1f - 2f * (i + 0.5f) / 240f
        val r = sqrt(1f - y * y)
        val a = i * 2.39996f
        Point3(cos(a) * r, y, sin(a) * r)
    }

    // Merkezdeki geometrik çekirdek (ikosahedron)
    private val core: Array<Point3>
    private val edges = ArrayList<Pair<Int, Int>>()

    init {
        val t = 1.618034f
        val n = sqrt(1f + t * t)
        val a = 1f / n
        val b = t / n
        core = arrayOf(
            Point3(-a, b, 0f), Point3(a, b, 0f), Point3(-a, -b, 0f), Point3(a, -b, 0f),
            Point3(0f, -a, b), Point3(0f, a, b), Point3(0f, -a, -b), Point3(0f, a, -b),
            Point3(b, 0f, -a), Point3(b, 0f, a), Point3(-b, 0f, -a), Point3(-b, 0f, a)
        )
        for (i in core.indices) {
            for (j in i + 1 until core.size) {
                val dx = core[i].x - core[j].x
                val dy = core[i].y - core[j].y
                val dz = core[i].z - core[j].z
                if (sqrt(dx * dx + dy * dy + dz * dz) < 1.1f) edges.add(i to j)
            }
        }
    }

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

    private val out = FloatArray(4)
    private val density = resources.displayMetrics.density

    private var cx = 0f
    private var cy = 0f
    private var baseRadius = 0f

    private var time = 0f
    private var phase = 0f
    private var level = 0f
    private var smooth = 0f
    private var lastFrame = 0L

    private var cosYaw = 1f
    private var sinYaw = 0f
    private val cosPitch = cos(-0.35f)
    private val sinPitch = sin(-0.35f)

    /** Mikrofon ses seviyesi (SpeechRecognizer rmsdB) */
    fun setVoiceLevel(rmsdB: Float) {
        level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
    }

    /** Konuşurken her kelimede bir vuruş */
    fun pulse() {
        level = 1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        baseRadius = min(w, h) * 0.28f
        glow.shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(
                Color.argb(210, 243, 217, 139),
                Color.argb(70, 212, 175, 55),
                Color.argb(0, 212, 175, 55)
            ),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun project(x: Float, y: Float, z: Float, radius: Float) {
        val x1 = x * cosYaw + z * sinYaw
        val z1 = -x * sinYaw + z * cosYaw
        val y2 = y * cosPitch - z1 * sinPitch
        val z2 = y * sinPitch + z1 * cosPitch
        val f = 3f / (3f - z2)
        out[0] = cx + x1 * f * radius
        out[1] = cy + y2 * f * radius
        out[2] = z2
        out[3] = f
    }

    private fun setYaw(angle: Float) {
        cosYaw = cos(angle)
        sinYaw = sin(angle)
    }

    private fun depthAlpha(z: Float): Int =
        (60f + (z + 1.4f) / 2.8f * 195f).toInt().coerceIn(30, 255)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceAtMost(0.05f)
        lastFrame = now

        val speed = when (state) {
            State.IDLE -> 0.35f
            State.LISTENING -> 1.6f
            State.SPEAKING -> 1.0f
        }
        time += dt
        phase += dt * speed

        level *= exp(-dt * 4f)
        var target = level
        if (state == State.SPEAKING) {
            target += 0.3f + 0.25f * sin(time * 13f) * sin(time * 7.3f)
        }
        smooth += (target.coerceIn(0f, 1f) - smooth) * min(1f, dt * 14f)

        val scale = when (state) {
            State.IDLE -> 1f + 0.03f * sin(time * 1.5f)
            State.LISTENING -> 1f + 0.06f * sin(time * 9f) + 0.1f * smooth
            State.SPEAKING -> 1f + 0.08f * smooth
        }
        val wave = if (state == State.SPEAKING) 0.02f + 0.09f * smooth else 0f
        val radius = baseRadius * scale

        cx = width / 2f
        cy = height / 2f + sin(time * 0.9f) * baseRadius * 0.05f

        // Işık halesi
        glow.alpha = when (state) {
            State.IDLE -> 130
            State.LISTENING -> 255
            State.SPEAKING -> (170 + 85 * smooth).toInt()
        }
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(radius * 1.3f, radius * 1.3f)
        canvas.drawCircle(0f, 0f, 1f, glow)
        canvas.restore()

        // Parçacıklar
        setYaw(phase * 0.6f)
        dot.color = if (state == State.LISTENING) goldLight else titanium
        for ((i, p) in particles.withIndex()) {
            val k = 0.62f * (1f + wave * 1.5f * sin(p.y * 9f + time * 10f))
            project(p.x * k, p.y * k, p.z * k, radius)
            dot.alpha = depthAlpha(out[2]) * (if (i % 3 == 0) 100 else 65) / 100
            canvas.drawCircle(out[0], out[1], 1.3f * density * out[3], dot)
        }

        // Geometrik çekirdek
        setYaw(-phase * 1.4f)
        line.color = gold
        line.strokeWidth = 1.2f * density
        for ((a, b) in edges) {
            val p = core[a]
            val q = core[b]
            project(p.x * 0.38f, p.y * 0.38f, p.z * 0.38f, radius)
            val x1 = out[0]
            val y1 = out[1]
            val z1 = out[2]
            project(q.x * 0.38f, q.y * 0.38f, q.z * 0.38f, radius)
            line.alpha = depthAlpha((z1 + out[2]) * 1.5f)
            canvas.drawLine(x1, y1, out[0], out[1], line)
        }

        // Enerji halkaları
        for (ring in rings) drawRing(canvas, ring, radius, wave)

        postInvalidateOnAnimation()
    }

    private fun drawRing(canvas: Canvas, ring: Ring, radius: Float, wave: Float) {
        val segments = 90
        val cosX = cos(ring.tiltX)
        val sinX = sin(ring.tiltX)
        val cosZ = cos(ring.tiltZ)
        val sinZ = sin(ring.tiltZ)
        setYaw(phase * ring.speed)

        line.color = ring.color
        dot.color = ring.color
        var lastX = 0f
        var lastY = 0f

        for (i in 0..segments) {
            val a = (i.toFloat() / segments) * 2f * PI.toFloat()
            val r = ring.radius * (1f + wave * sin(a * 6f + time * 10f))
            val x = cos(a) * r
            val z = sin(a) * r
            // X ve Z eksenlerinde eğim
            val y1 = -z * sinX
            val z1 = z * cosX
            val x2 = x * cosZ - y1 * sinZ
            val y2 = x * sinZ + y1 * cosZ
            project(x2, y2, z1, radius)

            val visible = ring.gap == 0 || i % (ring.gap * 2) >= ring.gap / 2 + 1
            if (i > 0 && visible) {
                line.alpha = depthAlpha(out[2])
                line.strokeWidth = ring.width * density * out[3]
                canvas.drawLine(lastX, lastY, out[0], out[1], line)
            }
            if (i % 30 == 0) {
                dot.alpha = depthAlpha(out[2])
                canvas.drawCircle(out[0], out[1], 2.8f * density * out[3], dot)
            }
            lastX = out[0]
            lastY = out[1]
        }
    }
}
