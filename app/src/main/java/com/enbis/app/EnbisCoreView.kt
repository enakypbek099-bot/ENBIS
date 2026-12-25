package com.enbis.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** 3D наклонное HUD-ядро: перенос drawCore() из enbis.html. */
class EnbisCoreView(context: Context) : View(context) {

    enum class Mode { IDLE, LISTENING, TRIGGERED, ERROR }

    var mode = Mode.IDLE
        set(value) {
            field = value
            if (value == Mode.TRIGGERED) corePulse = 1f
        }

    private var corePulse = 0f
    private var tiltPointerX = 0f
    private var tiltPointerY = 0f
    private var targetX = 0f
    private var targetY = 0f
    private val start = SystemClock.uptimeMillis()
    private var last = start

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    // Параметры и результат проекции
    private var cx = 0f
    private var cy = 0f
    private var k = 0f
    private var cosTilt = 1f
    private var sinTilt = 0f
    private var cosRoll = 1f
    private var sinRoll = 0f
    private var px = 0f
    private var py = 0f
    private var pz = 0f
    private var pp = 1f

    private fun project(x: Float, y: Float, z: Float) {
        val y1 = y * cosTilt - z * sinTilt
        val z1 = y * sinTilt + z * cosTilt
        val rx = x * cosRoll - y1 * sinRoll
        val ry = x * sinRoll + y1 * cosRoll
        val p = 4.6f / (4.6f + z1)
        px = cx + rx * k * p
        py = cy + ry * k * p
        pz = z1
        pp = p
    }

    private fun rgba(r: Int, g: Int, b: Int, a: Float): Int =
        ((a * 255).toInt() shl 24) or (r shl 16) or (g shl 8) or b

    private fun setupStroke(color: Int, width: Float, glow: Int?, blur: Float) {
        stroke.color = color
        stroke.strokeWidth = width
        if (glow != null) stroke.setShadowLayer(blur * 0.45f, 0f, 0f, glow)
        else stroke.clearShadowLayer()
    }

    private fun arc(
        c: Canvas, r: Float, z: Float, a0: Float, a1: Float, steps: Int,
        color: Int, width: Float, glow: Int, blur: Float
    ) {
        setupStroke(color, width, glow, blur)
        path.rewind()
        for (i in 0..steps) {
            val a = a0 + (a1 - a0) * (i.toFloat() / steps)
            project(cos(a) * r, sin(a) * r, z)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        c.drawPath(path, stroke)
    }

    private fun ticks(
        c: Canvas, rIn: Float, rOut: Float, z: Float, count: Int, rot: Float,
        color: Int, width: Float, glow: Int?
    ) {
        setupStroke(color, width, glow, 8f)
        path.rewind()
        for (i in 0 until count) {
            val a = rot + (i.toFloat() / count) * TAU
            project(cos(a) * rIn, sin(a) * rIn, z)
            path.moveTo(px, py)
            project(cos(a) * rOut, sin(a) * rOut, z)
            path.lineTo(px, py)
        }
        c.drawPath(path, stroke)
    }

    private fun dots(
        c: Canvas, r: Float, z: Float, count: Int, rot: Float, color: Int, radius: Float
    ) {
        fill.shader = null
        fill.color = color
        val baseAlpha = color ushr 24
        for (i in 0 until count) {
            val a = rot + (i.toFloat() / count) * TAU
            project(cos(a) * r, sin(a) * r, z)
            val depth = 0.25f + (1f - (pz + 1f) * 0.5f) * 0.65f
            fill.alpha = (baseAlpha * depth.coerceIn(0.18f, 0.95f)).toInt()
            c.drawCircle(px, py, max(0.8f, radius * pp), fill)
        }
    }

    private fun axis(c: Canvas, zStart: Float, zEnd: Float, segments: Int, phase: Float) {
        setupStroke(rgba(0, 229, 255, 0.88f), 2.1f, CYAN, 10f)
        for (i in 0 until segments) {
            val t0 = i.toFloat() / segments + (phase % (1f / segments)) * 0.15f
            val t1 = t0 + 0.56f / segments
            if (t1 > 1.02f) continue
            val fade = 1f - abs((t0 + t1) * 0.5f - 0.5f) * 0.6f
            stroke.alpha = (255 * 0.88f * max(0.25f, fade)).toInt()
            project(0f, 0f, zStart + (zEnd - zStart) * t0)
            val x0 = px
            val y0 = py
            project(0f, 0f, zStart + (zEnd - zStart) * t1)
            c.drawLine(x0, y0, px, py, stroke)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        // Нормировка на 60 кадров/с, чтобы на 120 Гц скорость совпадала с оригиналом
        val frames = min(4f, (now - last) / 16.667f)
        last = now
        val t = (now - start) * 0.001f
        val speed = when (mode) {
            Mode.LISTENING -> 2.1f
            Mode.TRIGGERED -> 3.0f
            else -> 1.0f
        }
        corePulse *= 0.94f.pow(frames)
        val ease = 1f - 0.92f.pow(frames)
        tiltPointerX += (targetX - tiltPointerX) * ease
        tiltPointerY += (targetY - tiltPointerY) * ease

        val density = resources.displayMetrics.density
        val size = width / density
        canvas.save()
        canvas.scale(density, density)

        cx = size / 2
        cy = size / 2
        k = size * 0.34f * (1f + sin(t * 2.2f * speed) * 0.025f + corePulse * 0.08f)
        val tiltX = 1.02f + sin(t * 0.65f) * 0.12f + tiltPointerX
        val rollZ = -0.34f + cos(t * 0.48f) * 0.08f + tiltPointerY
        cosTilt = cos(tiltX)
        sinTilt = sin(tiltX)
        cosRoll = cos(rollZ)
        sinRoll = sin(rollZ)

        // Тёплая аура
        val inner = 0.05f / 1.15f
        val warm = if (mode == Mode.LISTENING) rgba(255, 210, 76, 0.22f)
        else rgba(255, 92, 30, 0.20f)
        fill.color = -1
        fill.shader = RadialGradient(
            cx, cy, k * 1.15f,
            intArrayOf(warm, rgba(0, 229, 255, 0.06f), 0),
            floatArrayOf(inner, inner + 0.45f * (1f - inner), 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, k * 1.15f, fill)

        axis(canvas, -1.65f, -0.02f, 11, t * 0.25f)

        // Нижнее голубое кольцо
        val zBot = -0.56f + sin(t * 1.3f) * 0.04f
        arc(canvas, 0.32f, zBot, 0f, TAU, 48, rgba(0, 229, 255, 0.85f), 2.2f, CYAN, 12f)
        ticks(canvas, 0.27f, 0.32f, zBot, 6, -t * 0.7f * speed,
            rgba(0, 229, 255, 0.75f), 1.5f, null)

        // Нижнее тонкое оранжевое кольцо и орбита
        val zLow = -0.26f
        arc(canvas, 0.76f, zLow, 0f, TAU, 64, rgba(255, 92, 30, 0.62f), 1.5f, ORANGE_HOT, 8f)
        dots(canvas, 0.86f, zLow - 0.08f, 64, t * 0.32f * speed,
            rgba(255, 118, 52, 0.78f), 1.35f)

        // Главное сегментированное кольцо
        val rotMain = t * 0.48f * speed
        val quarter = TAU / 4
        for (i in 0 until 4) {
            val a0 = rotMain + i * quarter + 0.08f
            val a1 = a0 + quarter - 0.16f
            arc(canvas, 1.0f, 0f, a0, a1, 20, rgba(255, 96, 30, 0.96f), 3.8f, ORANGE_HOT, 14f)
            arc(canvas, 1.045f, 0f, a0 + 0.22f, a1 - 0.22f, 12,
                rgba(255, 130, 48, 0.85f), 2.0f, ORANGE, 8f)
        }

        // Внешние радиальные риски
        ticks(canvas, 1.13f, 1.27f, 0f, 12, -t * 0.18f * speed,
            rgba(255, 108, 38, 0.88f), 2.0f, ORANGE)

        // Верхнее среднее кольцо
        val zMid = 0.24f + cos(t * 1.1f) * 0.025f
        dots(canvas, 0.82f, zMid - 0.08f, 56, -t * 0.28f * speed,
            rgba(255, 140, 62, 0.65f), 1.2f)
        arc(canvas, 0.74f, zMid, 0f, TAU, 60, rgba(255, 104, 34, 0.86f), 2.2f, ORANGE, 10f)
        ticks(canvas, 0.56f, 0.66f, zMid + 0.04f, 24, -t * 0.65f * speed,
            rgba(255, 100, 32, 0.92f), 2.4f, ORANGE_HOT)

        // Тёплое ядро
        project(0f, 0f, 0.04f)
        val coreR = k * (0.14f + sin(t * 3.8f * speed) * 0.018f + corePulse * 0.05f)
        val heart = if (mode == Mode.TRIGGERED) rgba(255, 250, 210, 0.95f)
        else rgba(255, 224, 130, 0.75f)
        val start0 = 1f / (coreR * 2.1f)
        fill.color = -1
        fill.shader = RadialGradient(
            px, py, coreR * 2.1f,
            intArrayOf(heart, rgba(255, 110, 32, 0.35f), 0),
            floatArrayOf(start0, start0 + 0.45f * (1f - start0), 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(px, py, coreR * 2.1f, fill)

        // Верхнее голубое кольцо
        val zTop = 0.58f + cos(t * 1.3f) * 0.04f
        arc(canvas, 0.42f, zTop, 0f, TAU, 54, rgba(0, 229, 255, 0.96f), 3.2f, CYAN, 14f)
        ticks(canvas, 0.35f, 0.42f, zTop, 8, t * 0.85f * speed,
            rgba(140, 245, 255, 0.85f), 1.6f, CYAN)

        axis(canvas, -0.02f, 1.62f, 11, t * 0.25f)

        canvas.restore()
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val inside = event.x in 0f..width.toFloat() && event.y in 0f..height.toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (inside) {
                    targetY = (event.x / width - 0.5f) * 0.35f
                    targetX = (event.y / height - 0.5f) * 0.28f
                } else {
                    resetTilt()
                }
            }
            MotionEvent.ACTION_UP -> {
                resetTilt()
                if (inside) performClick()
            }
            MotionEvent.ACTION_CANCEL -> resetTilt()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun resetTilt() {
        targetX = 0f
        targetY = 0f
    }

    private companion object {
        const val TAU = 6.2831855f
        const val CYAN = 0xFF00E5FF.toInt()
        const val ORANGE = 0xFFFF5B1F.toInt()
        const val ORANGE_HOT = 0xFFFF4D1A.toInt()
    }
}
