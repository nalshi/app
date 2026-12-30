package com.voxshift.voicechanger.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.voxshift.voicechanger.VoxShiftApp
import com.voxshift.voicechanger.model.VoicePreset
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Ultra-lightweight floating gaming overlay (`SYSTEM_ALERT_WINDOW`).
 * Built with pure native Android Views (no Compose frame loop) to ensure zero GPU/FPS
 * overhead on Adreno 730 while PUBG Mobile runs at 90/120 Hz.
 */
class FloatingOverlayService : LifecycleService() {

    private lateinit var windowManager: WindowManager
    private var rootView: LinearLayout? = null
    private var bubbleView: TextView? = null
    private var panelView: LinearLayout? = null
    private var toggleBtn: TextView? = null
    private var metricsText: TextView? = null
    private val presetButtons = mutableMapOf<VoicePreset, TextView>()
    private lateinit var params: WindowManager.LayoutParams
    private var expanded = false

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        buildOverlay()
        observeState()
        VoxShiftApp.instance.setOverlayVisible(true)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildOverlay() {
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(160)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Draggable collapsed bubble
        val bubble = TextView(this).apply {
            text = "VX"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            width = dp(48)
            height = dp(48)
            background = pillDrawable(Color.parseColor("#E6FF4D8D"), dp(24).toFloat(), Color.parseColor("#80FFFFFF"))
        }
        bubbleView = bubble

        // Drag vs Tap detector
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expanded = !expanded
                        panelView?.visibility = if (expanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }

        // Expandable compact control panel
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillDrawable(Color.parseColor("#E611131B"), dp(16).toFloat(), Color.parseColor("#44FF4D8D"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
            }
        }
        panelView = panel

        // Row 1: Power toggle + Close
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val powerBtn = TextView(this).apply {
            text = "VOICE: ON"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillDrawable(Color.parseColor("#FF2E9F6A"), dp(10).toFloat(), 0)
            setOnClickListener {
                val app = VoxShiftApp.instance
                app.updateSettings { it.copy(enabled = !it.enabled) }
            }
        }
        toggleBtn = powerBtn

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setPadding(dp(10), dp(4), dp(4), dp(4))
            setOnClickListener { stopSelf() }
        }
        headerRow.addView(powerBtn)
        headerRow.addView(closeBtn)
        panel.addView(headerRow)

        // Row 2: Preset chips
        val presets = listOf(
            VoicePreset.SOFT_GIRL to "Soft",
            VoicePreset.NATURAL_FEMALE to "Natural",
            VoicePreset.ANIME_CUTE to "Anime"
        )
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(6))
        }
        presets.forEachIndexed { idx, (preset, label) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                setOnClickListener { VoxShiftApp.instance.applyPreset(preset) }
            }
            presetButtons[preset] = chip
            presetRow.addView(chip)
        }
        panel.addView(presetRow)

        // Row 3: Telemetry HUD (Latency + Temp + XRuns)
        val metrics = TextView(this).apply {
            text = "Lat: -- ms | Temp: --"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FFC5CDE6"))
        }
        metricsText = metrics
        panel.addView(metrics)

        container.addView(bubble)
        container.addView(panel)
        rootView = container
        windowManager.addView(container, params)
    }

    private fun observeState() {
        val app = VoxShiftApp.instance
        lifecycleScope.launch {
            combine(app.settings, app.telemetry) { s, t -> s to t }.collect { (s, t) ->
                val activeColor = if (s.enabled && t.engineRunning) {
                    Color.parseColor("#E6FF4D8D")
                } else {
                    Color.parseColor("#CC3A3F55")
                }
                bubbleView?.background = pillDrawable(activeColor, dp(24).toFloat(), Color.parseColor("#66FFFFFF"))

                toggleBtn?.text = if (s.enabled) "VOICE: ON" else "BYPASS"
                toggleBtn?.background = pillDrawable(
                    if (s.enabled) Color.parseColor("#FF2E9F6A") else Color.parseColor("#FF5C6278"),
                    dp(10).toFloat(),
                    0
                )

                presetButtons.forEach { (preset, view) ->
                    val selected = s.preset == preset
                    view.background = pillDrawable(
                        if (selected) Color.parseColor("#FFFF4D8D") else Color.parseColor("#FF25293A"),
                        dp(8).toFloat(),
                        0
                    )
                }

                val tempStr = if (t.socTempC > 0f) "${t.socTempC.toInt()}°C" else t.thermalStatusLabel
                val latStr = if (t.engineRunning) "${t.totalLatencyMs.toInt()}ms" else "OFF"
                metricsText?.text = "Lat: $latStr | $tempStr | XR:${t.xrunCount}"
            }
        }
    }

    private fun pillDrawable(fill: Int, radiusPx: Float, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            if (strokeColor != 0) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    override fun onDestroy() {
        VoxShiftApp.instance.setOverlayVisible(false)
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            context.startService(Intent(context, FloatingOverlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingOverlayService::class.java))
        }
    }
}
