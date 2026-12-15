package com.realtime.pitchshifter

import android.Manifest
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import rikka.shizuku.Shizuku
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity(), AudioCaptureService.MetricsListener {

    private var routing: IRoutingService? = null
    private var routingRequested = false
    private var routingBound = false
    private var captureInProgress = false
    private val routingHandler = Handler(Looper.getMainLooper())
    private val routingMonitor = object : Runnable {
        override fun run() {
            if (routingRequested && routing != null) {
                try {
                    if (routing?.isRouting() != true) {
                        stopRouting("Routing stopped")
                        return
                    }
                } catch (_: Exception) {
                    stopRouting("Routing disconnected")
                    return
                }
            }
            routingHandler.postDelayed(this, 2000)
        }
    }
    private val routingArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, RoutingService::class.java))
            .processNameSuffix("audio_routing").daemon(false).version(1)
    }
    private val routingConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!routingRequested) {
                try { Shizuku.unbindUserService(routingArgs, this, true) } catch (_: Exception) { }
                routingBound = false
                return
            }
            routing = IRoutingService.Stub.asInterface(binder)
            try {
                val service = requireNotNull(routing) { "Shizuku service unavailable" }
                val error = service.startRouting(android.os.Process.myUid(), currentPitch, currentGain, currentProfile)
                if (error.isNotEmpty()) {
                    stopRouting("Routing failed: $error")
                    return
                }
                service.setReverb(reverbEnabled, reverbMix, lowCutHz(), highCutHz())
                applyRoutingAdvancedReverb(service)
                RoutingSession.service = service
                findViewById<TextView>(R.id.tvRoutingStatus).text = "Routing active"
                refreshRoutingControls()
            } catch (error: Exception) {
                stopRouting("Routing failed: ${error.message}")
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            val wasRequested = routingRequested
            routingRequested = false
            routingBound = false
            routing = null
            RoutingSession.service = null
            findViewById<TextView>(R.id.tvRoutingStatus).text = if (wasRequested) "Routing disconnected" else "Stopped"
            refreshRoutingControls()
        }
    }
    private val routingPermission = Shizuku.OnRequestPermissionResultListener { requestCode, result ->
        if (requestCode == 42 && routingRequested) {
            if (result == PackageManager.PERMISSION_GRANTED) bindRouting()
            else stopRouting("Shizuku permission denied")
        }
    }
    private fun bindRouting() {
        if (routingBound) return
        findViewById<TextView>(R.id.tvRoutingStatus).text = "Starting routing"
        try {
            routingBound = true
            Shizuku.bindUserService(routingArgs, routingConnection)
        } catch (error: Exception) {
            routingBound = false
            stopRouting("Shizuku unavailable: ${error.message}")
        }
    }
    private fun stopRouting(message: String = "Stopped") {
        routingRequested = false
        RoutingSession.service = null
        var error: Exception? = null
        try { routing?.stopRouting() } catch (exception: Exception) { error = exception }
        routing = null
        if (routingBound) {
            try { Shizuku.unbindUserService(routingArgs, routingConnection, true) }
            catch (exception: Exception) { error = exception }
        }
        routingBound = false
        findViewById<TextView>(R.id.tvRoutingStatus).text = if (error == null) message else "Unable to stop routing: ${error.message}"
        refreshRoutingControls()
    }
    private fun refreshRoutingControls() {
        findViewById<Button>(R.id.btnRoutingStart).isEnabled = !routingRequested && !captureInProgress
        findViewById<Button>(R.id.btnRoutingStop).isEnabled = routingRequested
        btnStart.isEnabled = !captureInProgress && !routingRequested
        btnStart.visibility = if (captureInProgress) View.GONE else View.VISIBLE
        btnStop.visibility = if (captureInProgress) View.VISIBLE else View.GONE
        btnStart.alpha = if (btnStart.isEnabled) 1f else 0.5f
        if (routingRequested && routing != null) {
            tvStatus.text = "Status: Processing audio"
            tvStatus.setTextColor(Color.parseColor("#66BB6A"))
            tvEngineInfo.text = "Shizuku routing active"
        } else if (!captureInProgress) {
            tvStatus.text = "Status: Stopped"
            tvStatus.setTextColor(Color.parseColor("#9E9E9E"))
            tvEngineInfo.text = "Engine: Offline"
        }
    }

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var switchOverlay: SwitchCompat
    private lateinit var tvStatus: TextView
    private lateinit var tvEngineInfo: TextView
    private lateinit var pbAudioLevel: ProgressBar

    private lateinit var tvPitchValue: TextView
    private lateinit var sbPitch: SeekBar
    private lateinit var tvGainValue: TextView
    private lateinit var sbGain: SeekBar
    private lateinit var rgProfile: RadioGroup
    private lateinit var switchReverb: SwitchCompat
    private lateinit var sbReverb: SeekBar
    private lateinit var tvReverbMix: TextView
    private lateinit var sbLowCut: SeekBar
    private lateinit var sbHighCut: SeekBar
    private lateinit var tvLowCut: TextView
    private lateinit var tvHighCut: TextView

    private lateinit var prefs: SharedPreferences

    private var currentPitch = 0.0f
    private var currentGain = 1.5f
    private var currentProfile = 0
    private var reverbEnabled = false
    private var reverbMix = 0.3f
    private var lowCutProgress = 0
    private var highCutProgress = 100

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (Settings.canDrawOverlays(this)) {
                    startFloatingOverlay()
                } else {
                    switchOverlay.isChecked = false
                    Toast.makeText(this, "Overlay permission not granted", Toast.LENGTH_SHORT).show()
                }
            }
        }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val audioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
            if (audioGranted) {
                launchScreenCapture()
            } else {
                Toast.makeText(this, "RECORD_AUDIO permission is required for pitch shifting", Toast.LENGTH_LONG).show()
            }
        }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                startCaptureService(result.resultCode, result.data!!)
            } else {
                Toast.makeText(this, "Screen capture was not started", Toast.LENGTH_SHORT).show()
                updateUiState(isCapturing = false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(AudioCaptureService.PREFS_NAME, MODE_PRIVATE)
        currentPitch = prefs.getFloat(AudioCaptureService.KEY_PITCH, 0.0f)
        currentGain = prefs.getFloat(AudioCaptureService.KEY_GAIN, 1.5f)
        currentProfile = prefs.getInt(AudioCaptureService.KEY_PROFILE, 0).coerceIn(0, 2)
        reverbEnabled = prefs.getBoolean(AudioCaptureService.KEY_REVERB_ENABLED, false)
        reverbMix = prefs.getFloat(AudioCaptureService.KEY_REVERB_MIX, 0.3f).coerceIn(0f, 1f)
        lowCutProgress = prefs.getInt("reverb_low_progress", 0).coerceIn(0, 100)
        highCutProgress = prefs.getInt("reverb_high_progress", 100).coerceIn(0, 100)

        mediaProjectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        initViews()
        setupListeners()
        loadSavedState()
        refreshRoutingControls()
    }

    private fun initViews() {
        btnStart = findViewById(R.id.btnStartCapture)
        btnStop = findViewById(R.id.btnStopCapture)
        switchOverlay = findViewById(R.id.switchFloatingOverlay)
        tvStatus = findViewById(R.id.tvStatus)
        tvEngineInfo = findViewById(R.id.tvEngineInfo)
        pbAudioLevel = findViewById(R.id.pbAudioLevel)

        tvPitchValue = findViewById(R.id.tvPitchValue)
        sbPitch = findViewById(R.id.sbPitch)
        tvGainValue = findViewById(R.id.tvGainValue)
        sbGain = findViewById(R.id.sbGain)
        rgProfile = findViewById(R.id.rgProfile)
        switchReverb = findViewById(R.id.switchReverb)
        sbReverb = findViewById(R.id.sbReverb)
        tvReverbMix = findViewById(R.id.tvReverbMix)
        sbLowCut = findViewById(R.id.sbLowCut)
        sbHighCut = findViewById(R.id.sbHighCut)
        tvLowCut = findViewById(R.id.tvLowCut)
        tvHighCut = findViewById(R.id.tvHighCut)
    }

    private fun setupListeners() {
        val experimental = findViewById<View>(R.id.experimentalRouting)
        val experimentalButton = findViewById<Button>(R.id.btnExperimental)
        experimentalButton.setOnClickListener {
            val show = experimental.visibility != View.VISIBLE
            experimental.visibility = if (show) View.VISIBLE else View.GONE
            experimentalButton.text = if (show) "Experimental settings ▴" else "Experimental settings ▾"
        }
        findViewById<Button>(R.id.btnShizukuGuide).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")))
        }
        Shizuku.addRequestPermissionResultListener(routingPermission)
        findViewById<Button>(R.id.btnRoutingStart).setOnClickListener {
            try {
                if (Build.VERSION.SDK_INT < 33) {
                    findViewById<TextView>(R.id.tvRoutingStatus).text = "Routing requires Android 13 or newer"
                } else if (captureInProgress) {
                    findViewById<TextView>(R.id.tvRoutingStatus).text = "Stop capture before starting routing"
                } else if (!Shizuku.pingBinder()) {
                    findViewById<TextView>(R.id.tvRoutingStatus).text = "Start Shizuku first"
                } else {
                    routingRequested = true
                    refreshRoutingControls()
                    if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bindRouting()
                    else Shizuku.requestPermission(42)
                }
            } catch (error: Exception) {
                stopRouting("Shizuku unavailable: ${error.message}")
            }
        }
        findViewById<Button>(R.id.btnRoutingStop).setOnClickListener { stopRouting() }
        findViewById<Button>(R.id.btnHelp).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.tips_title)
                .setMessage(R.string.tips_message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        // Pitch Slider: 0..24 maps to -12..+12 semitones
        sbPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val semitones = (progress - 12).toFloat()
                currentPitch = semitones
                updatePitchLabel(semitones)
                if (fromUser) applyPitch(semitones)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnResetPitch).setOnClickListener { setPitchProgress(0) }
        findViewById<Button>(R.id.btnResetReverb).setOnClickListener {
            sbReverb.progress = 30
            sbLowCut.progress = 0
            sbHighCut.progress = 100
            findViewById<SwitchCompat>(R.id.switchAdvDelay).isChecked = false
            findViewById<SwitchCompat>(R.id.switchAdvDecay).isChecked = false
            findViewById<SwitchCompat>(R.id.switchAdvWidth).isChecked = false
            reverbMix = 0.3f
            lowCutProgress = 0
            highCutProgress = 100
            switchReverb.isChecked = false
            updateReverbControls()
            saveReverb()
        }
        // Quick pitch presets
        findViewById<Button>(R.id.btnP_minus1).setOnClickListener { setPitchProgress(-1) }
        findViewById<Button>(R.id.btnP_0).setOnClickListener { setPitchProgress(0) }
        findViewById<Button>(R.id.btnP_plus1).setOnClickListener { setPitchProgress(1) }

        switchReverb.setOnCheckedChangeListener { _, enabled ->
            reverbEnabled = enabled
            updateReverbControls()
            saveReverb()
        }
        sbReverb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                reverbMix = progress / 100f
                updateReverbControls()
                if (fromUser) saveReverb()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        fun cutListener(isLow: Boolean) = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (isLow) lowCutProgress = progress else highCutProgress = progress
                updateReverbControls()
                if (fromUser) saveReverb()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        sbLowCut.setOnSeekBarChangeListener(cutListener(true))
        sbHighCut.setOnSeekBarChangeListener(cutListener(false))

        setupAdvancedReverb()

        // Volume Boost Slider: 0..25 maps to 0.5x..3.0x (0.5 + progress * 0.1)
        sbGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val gain = 0.5f + (progress * 0.1f)
                currentGain = gain
                updateGainLabel(gain)
                if (fromUser) applyGain(gain)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Profile Radio Buttons
        rgProfile.setOnCheckedChangeListener { _, checkedId ->
            val profile = when (checkedId) { R.id.rbMusic -> 1; R.id.rbOff -> 2; else -> 0 }
            currentProfile = profile
            updateEffectAvailability()
            applyProfile(profile)
        }

        // Start / Stop capture
        btnStart.setOnClickListener { checkAndRequestPermissions() }
        btnStop.setOnClickListener {
            stopService(Intent(this, AudioCaptureService::class.java))
            updateUiState(isCapturing = false)
        }

        // Floating Overlay Switch
        switchOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    overlayPermissionLauncher.launch(intent)
                } else {
                    startFloatingOverlay()
                }
            } else {
                stopService(Intent(this, FloatingControlService::class.java))
            }
        }
    }

    private fun loadSavedState() {
        sbPitch.progress = (currentPitch + 12).toInt().coerceIn(0, 24)
        updatePitchLabel(currentPitch)


        sbReverb.progress = (reverbMix * 100).toInt()
        sbLowCut.progress = lowCutProgress
        sbHighCut.progress = highCutProgress
        switchReverb.isChecked = reverbEnabled
        updateReverbControls()

        sbGain.progress = ((currentGain - 0.5f) / 0.1f).toInt().coerceIn(0, 25)
        updateGainLabel(currentGain)

        val profileButton = when (currentProfile) { 1 -> R.id.rbMusic; 2 -> R.id.rbOff; else -> R.id.rbGaming }
        findViewById<RadioButton>(profileButton).isChecked = true
        updateEffectAvailability()

        switchOverlay.isChecked = FloatingControlService.isRunning
    }

    override fun onResume() {
        super.onResume()
        AudioCaptureService.metricsListener = this
        val isRunning = AudioCaptureService.currentInstance?.isCaptureActive() == true
        updateUiState(isRunning)
        switchOverlay.isChecked = FloatingControlService.isRunning
        routingHandler.post(routingMonitor)
    }

    override fun onPause() {
        super.onPause()
        AudioCaptureService.metricsListener = null
        routingHandler.removeCallbacks(routingMonitor)
    }

    override fun onDestroy() {
        routingHandler.removeCallbacks(routingMonitor)
        Shizuku.removeRequestPermissionResultListener(routingPermission)
        if (routingRequested || routingBound) stopRouting()
        super.onDestroy()
    }

    private fun setPitchProgress(semitones: Int) {
        sbPitch.progress = semitones + 12
        currentPitch = semitones.toFloat()
        applyPitch(currentPitch)
    }

    private fun updatePitchLabel(semitones: Float) {
        val sign = if (semitones > 0) "+" else ""
        val noteDescription = when (semitones.toInt()) {
            -6 -> " (Deep Voice)"
            -1 -> " (Semitone Down)"
            0 -> " (Original Pitch)"
            1 -> " (Semitone Up)"
            3 -> " (Minor Third Up)"
            12 -> " (Chipmunk / Octave Up)"
            else -> ""
        }
        tvPitchValue.text = String.format("Pitch Shift: %s%.1f semitones%s", sign, semitones, noteDescription)
        updateEffectsSummary()
    }

    private fun applyPitch(semitones: Float) {
        try { routing?.setPitch(semitones) } catch (_: Exception) { }
        if (routingRequested && AudioCaptureService.currentInstance == null) {
            prefs.edit().putFloat(AudioCaptureService.KEY_PITCH, semitones).apply()
            return
        }
        AudioCaptureService.currentInstance?.setPitch(semitones) ?: run {
            val intent = Intent(this, AudioCaptureService::class.java).apply {
                action = AudioCaptureService.ACTION_UPDATE_PITCH
                putExtra(AudioCaptureService.EXTRA_PITCH, semitones)
            }
            startService(intent)
        }
    }

    private fun lowCutHz(): Float = if (lowCutProgress == 0) 0f else (20.0 * Math.pow(50.0, (lowCutProgress - 1) / 99.0)).toFloat()
    private fun highCutHz(): Float = if (highCutProgress == 100) 0f else (1000.0 * Math.pow(20.0, highCutProgress / 99.0)).toFloat()
    private fun formatCut(hz: Float): String = when {
        hz == 0f -> "Off"
        hz >= 1000f -> String.format("%.1f kHz", hz / 1000f)
        else -> "${hz.toInt()} Hz"
    }

    private fun setupAdvancedReverb() {
        val panel = findViewById<View>(R.id.reverbAdvanced)
        val more = findViewById<Button>(R.id.btnReverbMore)
        more.setOnClickListener {
            val expanded = panel.visibility != View.VISIBLE
            panel.visibility = if (expanded) View.VISIBLE else View.GONE
            more.text = if (expanded) "Less reverb settings ▴" else "More reverb settings ▾"
        }
        val switches = intArrayOf(R.id.switchAdvDelay, R.id.switchAdvDecay, R.id.switchAdvWidth)
        val sliders = intArrayOf(R.id.sbAdvDelay, R.id.sbAdvDecay, R.id.sbAdvWidth)
        val names = arrayOf("delay", "decay", "width")
        val defaults = intArrayOf(30, 18, 100)
        for (i in names.indices) {
            val toggle = findViewById<SwitchCompat>(switches[i])
            val slider = findViewById<SeekBar>(sliders[i])
            val name = names[i]
            val stored = prefs.getInt("adv_$name", defaults[i])
            slider.progress = if (i == 1) (stored - 3).coerceIn(0, 57) else stored.coerceIn(0, 200)
            toggle.isChecked = prefs.getBoolean("adv_${name}_on", false)
            fun refresh() {
                val value = if (i == 1) slider.progress + 3 else slider.progress
                val detail = when (i) {
                    0 -> "$value ms"
                    1 -> String.format("%.1f s", value / 10f)
                    else -> "$value%"
                }
                val label = arrayOf("Pre-delay", "Decay", "Stereo width")[i]
                toggle.text = "$label: ${if (toggle.isChecked) detail else "Off"}"
                toggle.isEnabled = reverbEnabled
                slider.isEnabled = reverbEnabled && toggle.isChecked
                slider.alpha = if (slider.isEnabled) 1f else 0.5f
            }
            fun persist() {
                val value = if (i == 1) slider.progress + 3 else slider.progress
                prefs.edit().putBoolean("adv_${name}_on", toggle.isChecked)
                    .putInt("adv_$name", value).apply()
                applyAdvancedReverb()
            }
            toggle.setOnCheckedChangeListener { _, _ -> refresh(); persist() }
            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    refresh()
                    if (fromUser) persist()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            refresh()
        }
    }

    private fun applyAdvancedReverb() {
        fun value(name: String, default: Int, divisor: Float): Float =
            if (prefs.getBoolean("adv_${name}_on", false)) prefs.getInt("adv_$name", default) / divisor else -1f
        AudioCaptureService.currentInstance?.setReverbAdvanced(
            value("delay", 30, 1f), value("decay", 18, 10f), value("width", 100, 100f))
        routing?.let { applyRoutingAdvancedReverb(it) }
    }

    private fun applyRoutingAdvancedReverb(service: IRoutingService) {
        fun value(name: String, default: Int, divisor: Float): Float =
            if (prefs.getBoolean("adv_${name}_on", false)) prefs.getInt("adv_$name", default) / divisor else -1f
        try { service.setReverbAdvanced(value("delay", 30, 1f), value("decay", 18, 10f), value("width", 100, 100f)) }
        catch (_: Exception) { }
    }

    private fun updateEffectsSummary() {
        val mode = when (currentProfile) { 1 -> "Music"; 2 -> "Off"; else -> "Gaming" }
        val pitch = if (currentPitch > 0) "+${currentPitch.toInt()}" else "${currentPitch.toInt()}"
        findViewById<TextView>(R.id.tvEffectsSummary).text = "$mode · $pitch semitones · Reverb ${if (reverbEnabled && currentProfile != 2) "on" else "off"}"
    }

    private fun updateReverbControls() {
        updateEffectsSummary()
        tvReverbMix.text = "Reverb mix: ${(reverbMix * 100).toInt()}%"
        for ((toggleId, sliderId) in listOf(
            R.id.switchAdvDelay to R.id.sbAdvDelay,
            R.id.switchAdvDecay to R.id.sbAdvDecay,
            R.id.switchAdvWidth to R.id.sbAdvWidth)) {
            val toggle = findViewById<SwitchCompat>(toggleId)
            val slider = findViewById<SeekBar>(sliderId)
            toggle.isEnabled = reverbEnabled && currentProfile != 2
            slider.isEnabled = reverbEnabled && currentProfile != 2 && toggle.isChecked
            slider.alpha = if (slider.isEnabled) 1f else 0.5f
        }
        tvLowCut.text = "Low cut: ${formatCut(lowCutHz())}"
        tvHighCut.text = "High cut: ${formatCut(highCutHz())}"
        val effectsEnabled = reverbEnabled && currentProfile != 2
        sbLowCut.isEnabled = effectsEnabled
        sbHighCut.isEnabled = effectsEnabled
        sbLowCut.alpha = if (effectsEnabled) 1f else 0.5f
        sbHighCut.alpha = if (effectsEnabled) 1f else 0.5f
        sbReverb.isEnabled = effectsEnabled
        sbReverb.alpha = if (effectsEnabled) 1f else 0.5f
    }

    private fun saveReverb() {
        prefs.edit().putBoolean(AudioCaptureService.KEY_REVERB_ENABLED, reverbEnabled)
            .putFloat(AudioCaptureService.KEY_REVERB_MIX, reverbMix)
            .putFloat(AudioCaptureService.KEY_REVERB_LOW_CUT, lowCutHz())
            .putFloat(AudioCaptureService.KEY_REVERB_HIGH_CUT, highCutHz())
            .putInt("reverb_low_progress", lowCutProgress)
            .putInt("reverb_high_progress", highCutProgress).apply()
        AudioCaptureService.currentInstance?.setReverb(reverbEnabled, reverbMix, lowCutHz(), highCutHz())
        try { routing?.setReverb(reverbEnabled, reverbMix, lowCutHz(), highCutHz()) } catch (_: Exception) { }
    }

    private fun updateEffectAvailability() {
        val enabled = currentProfile != 2
        for (id in intArrayOf(R.id.sbPitch, R.id.btnP_minus1, R.id.btnP_0, R.id.btnP_plus1,
                R.id.switchReverb, R.id.sbGain, R.id.btnResetPitch, R.id.btnResetReverb)) {
            val control = findViewById<View>(id)
            control.isEnabled = enabled
            control.alpha = if (enabled) 1f else 0.45f
        }
        updateReverbControls()
    }

    private fun updateGainLabel(gain: Float) {
        val limiter = if (kotlin.math.abs(gain - 1.0f) < 0.0001f) "Limiter bypassed" else "Soft limiter active"
        tvGainValue.text = String.format("Output gain: %.1fx", gain)
        findViewById<TextView>(R.id.tvLimiterStatus).text = limiter
    }

    private fun applyGain(gain: Float) {
        try { routing?.setGain(gain) } catch (_: Exception) { }
        if (routingRequested && AudioCaptureService.currentInstance == null) {
            prefs.edit().putFloat(AudioCaptureService.KEY_GAIN, gain).apply()
            return
        }
        AudioCaptureService.currentInstance?.setGain(gain) ?: run {
            val intent = Intent(this, AudioCaptureService::class.java).apply {
                action = AudioCaptureService.ACTION_UPDATE_GAIN
                putExtra(AudioCaptureService.EXTRA_GAIN, gain)
            }
            startService(intent)
        }
    }

    private fun applyProfile(profile: Int) {
        try { routing?.setProfile(profile) } catch (_: Exception) { }
        if (routingRequested && AudioCaptureService.currentInstance == null) {
            prefs.edit().putInt(AudioCaptureService.KEY_PROFILE, profile).apply()
            return
        }
        AudioCaptureService.currentInstance?.setProfile(profile) ?: run {
            val intent = Intent(this, AudioCaptureService::class.java).apply {
                action = AudioCaptureService.ACTION_UPDATE_PROFILE
                putExtra(AudioCaptureService.EXTRA_PROFILE, profile)
            }
            startService(intent)
        }
    }

    private fun startFloatingOverlay() {
        startService(Intent(this, FloatingControlService::class.java))
    }

    private fun checkAndRequestPermissions() {
        val permissionsToRequest = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val allGranted = permissionsToRequest.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

        if (allGranted) {
            launchScreenCapture()
        } else {
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        }
    }

    private fun launchScreenCapture() {
        screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
    }

    private fun startCaptureService(resultCode: Int, data: Intent) {
        AudioCaptureService.capturedResultCode = resultCode
        AudioCaptureService.capturedData = data

        val serviceIntent = Intent(this, AudioCaptureService::class.java).apply {
            putExtra(AudioCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(AudioCaptureService.EXTRA_DATA, data)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        updateUiState(isCapturing = true)
    }

    private fun updateUiState(isCapturing: Boolean) {
        captureInProgress = isCapturing
        btnStart.isEnabled = !isCapturing && !routingRequested
        btnStop.isEnabled = isCapturing
        btnStart.alpha = if (btnStart.isEnabled) 1.0f else 0.5f
        btnStop.alpha = if (isCapturing) 1.0f else 0.5f
        refreshRoutingControls()

        if (!isCapturing && !(routingRequested && routing != null)) {
            tvStatus.text = "Status: Stopped"
            tvStatus.setTextColor(Color.parseColor("#9E9E9E"))
            tvEngineInfo.text = "Engine: Offline"
            pbAudioLevel.progress = 0
        }
    }

    override fun onMetricsUpdated(
        isCapturing: Boolean,
        engineRunning: Boolean,
        signalPercent: Int,
        errorMessage: String?
    ) {
        updateUiState(isCapturing)

        if (errorMessage != null) {
            tvStatus.text = "Status: Error - $errorMessage"
            tvStatus.setTextColor(Color.parseColor("#EF5350"))
            tvEngineInfo.text = "Check Android 14+ permissions and select 'Entire screen'"
            return
        }

        if (isCapturing) {
            tvStatus.text = "Status: 🟢 Capturing System Audio"
            tvStatus.setTextColor(Color.parseColor("#66BB6A"))
            tvEngineInfo.text = if (engineRunning) {
                "Engine: 🟢 Oboe Stream Running (Shared Mode)"
            } else {
                "Engine: 🟡 Starting Oboe Stream..."
            }
            pbAudioLevel.progress = signalPercent
        } else {
            updateUiState(isCapturing = false)
        }
    }
}
