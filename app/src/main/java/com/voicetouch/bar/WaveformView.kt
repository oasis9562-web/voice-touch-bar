package com.voicetouch.bar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Real-time animated vertical bar waveform driven by SpeechRecognizer RMS dB levels.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 16
    private val currentHeights = FloatArray(barCount) { 0.14f }
    private val targetHeights = FloatArray(barCount) { 0.14f }
    private val envelopes = FloatArray(barCount) { i ->
        val center = (barCount - 1) / 2f
        val distFromCenter = kotlin.math.abs(i - center) / center
        1.0f - (distFromCenter * 0.62f)
    }
    private var phase = 0f
    private var currentAmplitude = 0.18f
    private var isActive = false
    private var isCancelMode = false

    private val barRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!isActive) return
            phase += 0.36f
            updateBarTargets()
            for (i in 0 until barCount) {
                currentHeights[i] += (targetHeights[i] - currentHeights[i]) * 0.42f
            }
            // Gently decay amplitude toward breathing baseline
            currentAmplitude = max(0.16f, currentAmplitude * 0.86f)
            invalidate()
            postDelayed(this, 40L)
        }
    }

    fun startAnimation() {
        if (isActive) return
        isActive = true
        isCancelMode = false
        currentAmplitude = 0.22f
        removeCallbacks(frameRunnable)
        post(frameRunnable)
    }

    fun stopAnimation() {
        isActive = false
        removeCallbacks(frameRunnable)
        for (i in 0 until barCount) {
            currentHeights[i] = 0.14f
            targetHeights[i] = 0.14f
        }
        invalidate()
    }

    fun setCancelMode(cancel: Boolean) {
        if (isCancelMode != cancel) {
            isCancelMode = cancel
            updateShader(width, height)
            invalidate()
        }
    }

    fun pushRmsDb(rmsdB: Float) {
        // Android SpeechRecognizer typically reports RMS in roughly [-2, 12] dB
        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.14f, 1.0f)
        currentAmplitude = max(currentAmplitude * 0.5f, normalized)
    }

    private fun updateBarTargets() {
        for (i in 0 until barCount) {
            val wave1 = sin(phase + i * 0.65f).toFloat()
            val wave2 = sin(phase * 1.45f - i * 0.42f + PI.toFloat() / 3f).toFloat()
            val combinedWave = ((wave1 + wave2) * 0.25f + 0.5f).coerceIn(0.15f, 1.0f)
            targetHeights[i] = (0.12f + currentAmplitude * envelopes[i] * combinedWave * 0.88f)
                .coerceIn(0.10f, 1.0f)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateShader(w, h)
    }

    private fun updateShader(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val topColor = if (isCancelMode) Color.parseColor("#FCA5A5") else Color.parseColor("#38BDF8")
        val bottomColor = if (isCancelMode) Color.parseColor("#EF4444") else Color.parseColor("#2563EB")
        paint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            topColor, bottomColor,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slotWidth = w / barCount
        val barWidth = (slotWidth * 0.52f).coerceAtLeast(4f)
        val radius = barWidth / 2f
        val centerY = h / 2f

        for (i in 0 until barCount) {
            val barH = (currentHeights[i] * h * 0.90f).coerceAtLeast(barWidth)
            val left = i * slotWidth + (slotWidth - barWidth) / 2f
            val top = centerY - barH / 2f
            val bottom = centerY + barH / 2f
            barRect.set(left, top, left + barWidth, bottom)
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }
    }
}
