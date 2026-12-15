package com.realtime.pitchshifter

import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

class FloatingControlService : Service() {

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    companion object {
        @Volatile
        var isRunning = false
            private set
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        setupFloatingView()
    }

    private fun setupFloatingView() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        floatingView = LayoutInflater.from(this).inflate(R.layout.layout_floating_widget, null)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 30
            y = 200
        }

        windowManager?.addView(floatingView, layoutParams)

        val layoutCollapsed = floatingView!!.findViewById<LinearLayout>(R.id.layoutCollapsed)
        val layoutExpanded = floatingView!!.findViewById<LinearLayout>(R.id.layoutExpanded)
        val tvBadge = floatingView!!.findViewById<TextView>(R.id.tvFloatingPitchBadge)
        val tvPitch = floatingView!!.findViewById<TextView>(R.id.tvFloatingPitchText)
        val tvGain = floatingView!!.findViewById<TextView>(R.id.tvFloatingGainText)
        val sbGain = floatingView!!.findViewById<SeekBar>(R.id.sbFloatingGain)
        val btnCollapse = floatingView!!.findViewById<TextView>(R.id.btnFloatingCollapse)

        fun updateLabels(pitch: Float, gain: Float) {
            val sign = if (pitch > 0) "+" else ""
            tvBadge.text = String.format("🎵 %s%.0f st", sign, pitch)
            tvPitch.text = String.format("Pitch: %s%.1f semitones", sign, pitch)
            tvGain.text = String.format("Volume Boost: %.1fx (Soft Limited)", gain)
        }

        val prefs = getSharedPreferences(AudioCaptureService.PREFS_NAME, MODE_PRIVATE)
        val currentPitch = if (RoutingSession.service != null) prefs.getFloat(AudioCaptureService.KEY_PITCH, 0f)
            else AudioCaptureService.currentInstance?.getCurrentPitch() ?: 0f
        val currentGain = if (RoutingSession.service != null) prefs.getFloat(AudioCaptureService.KEY_GAIN, 1.5f)
            else AudioCaptureService.currentInstance?.getCurrentGain() ?: 1.5f
        updateLabels(currentPitch, currentGain)
        sbGain.progress = ((currentGain - 0.5f) / 0.1f).toInt().coerceIn(0, 25)

        // Expand / collapse
        layoutCollapsed.setOnClickListener {
            layoutCollapsed.visibility = View.GONE
            layoutExpanded.visibility = View.VISIBLE
        }

        btnCollapse.setOnClickListener {
            layoutExpanded.visibility = View.GONE
            layoutCollapsed.visibility = View.VISIBLE
        }

        fun setWidgetPitch(pitch: Float) {
            val value = pitch.coerceIn(-12f, 12f)
            AudioCaptureService.currentInstance?.setPitch(value)
            try { RoutingSession.service?.setPitch(value) } catch (_: Exception) { }
            prefs.edit().putFloat(AudioCaptureService.KEY_PITCH, value).apply()
            updateLabels(value, prefs.getFloat(AudioCaptureService.KEY_GAIN, 1.5f))
        }
        fun currentWidgetPitch(): Float = AudioCaptureService.currentInstance?.getCurrentPitch()
            ?: prefs.getFloat(AudioCaptureService.KEY_PITCH, 0f)
        floatingView!!.findViewById<Button>(R.id.btnPitchDown).setOnClickListener { setWidgetPitch(currentWidgetPitch() - 1f) }
        floatingView!!.findViewById<Button>(R.id.btnPitchReset).setOnClickListener { setWidgetPitch(0f) }
        floatingView!!.findViewById<Button>(R.id.btnPitchUp).setOnClickListener { setWidgetPitch(currentWidgetPitch() + 1f) }
        floatingView!!.findViewById<Button>(R.id.btnOpenApp).setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }

        sbGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val gain = 0.5f + (progress * 0.1f)
                AudioCaptureService.currentInstance?.setGain(gain)
                try { RoutingSession.service?.setGain(gain) } catch (_: Exception) { }
                if (RoutingSession.service != null) prefs.edit().putFloat(AudioCaptureService.KEY_GAIN, gain).apply()
                val pitch = if (RoutingSession.service != null) prefs.getFloat(AudioCaptureService.KEY_PITCH, 0f)
                    else AudioCaptureService.currentInstance?.getCurrentPitch() ?: 0f
                updateLabels(pitch, gain)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Touch & Drag handler for the floating view
        floatingView!!.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View?, event: MotionEvent?): Boolean {
                if (event == null || layoutParams == null) return false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = layoutParams!!.x
                        initialY = layoutParams!!.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return false // Allow click listener to trigger if not dragged
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) {
                            layoutParams!!.x = initialX + dx
                            layoutParams!!.y = initialY + dy
                            windowManager?.updateViewLayout(floatingView, layoutParams)
                            return true
                        }
                    }
                }
                return false
            }
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        floatingView?.let {
            try {
                windowManager?.removeView(it)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }
}
