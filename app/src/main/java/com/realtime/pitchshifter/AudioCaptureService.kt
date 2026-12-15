package com.realtime.pitchshifter

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlin.math.sqrt

class AudioCaptureService : Service() {

    interface MetricsListener {
        fun onMetricsUpdated(
            isCapturing: Boolean,
            engineRunning: Boolean,
            signalPercent: Int,
            errorMessage: String?
        )
    }

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        const val ACTION_UPDATE_PITCH = "com.realtime.pitchshifter.ACTION_UPDATE_PITCH"
        const val ACTION_UPDATE_GAIN = "com.realtime.pitchshifter.ACTION_UPDATE_GAIN"
        const val ACTION_UPDATE_PROFILE = "com.realtime.pitchshifter.ACTION_UPDATE_PROFILE"
        const val ACTION_PITCH_UP = "com.realtime.pitchshifter.ACTION_PITCH_UP"
        const val ACTION_PITCH_DOWN = "com.realtime.pitchshifter.ACTION_PITCH_DOWN"
        const val ACTION_PITCH_RESET = "com.realtime.pitchshifter.ACTION_PITCH_RESET"
        const val ACTION_STOP_SERVICE = "com.realtime.pitchshifter.ACTION_STOP_SERVICE"

        const val EXTRA_PITCH = "extra_pitch"
        const val EXTRA_GAIN = "extra_gain"
        const val EXTRA_PROFILE = "extra_profile"

        const val PREFS_NAME = "PitchShifterPrefs"
        const val KEY_PITCH = "saved_pitch"
        const val KEY_GAIN = "saved_gain"
        const val KEY_PROFILE = "saved_profile"
        const val KEY_REVERB_ENABLED = "reverb_enabled"
        const val KEY_REVERB_MIX = "reverb_mix"
        const val KEY_REVERB_LOW_CUT = "reverb_low_cut"
        const val KEY_REVERB_HIGH_CUT = "reverb_high_cut"

        private const val TAG = "AudioCaptureService"
        private const val CHANNEL_ID = "pitch_shifter_channel"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNELS = 2

        @Volatile
        var currentInstance: AudioCaptureService? = null
            private set

        @Volatile
        var metricsListener: MetricsListener? = null

        @Volatile
        var capturedResultCode: Int = Activity.RESULT_CANCELED

        @Volatile
        var capturedData: Intent? = null
    }

    private var mediaProjection: MediaProjection? = null
    private var shuttingDown = false
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var isCapturing = false
    private var captureThread: Thread? = null

    @Volatile
    private var currentPitch: Float = 0.0f
    @Volatile
    private var currentGain: Float = 1.5f
    @Volatile
    private var currentProfile: Int = 0 // 0 = Gaming (SoundTouch), 1 = Music (Signalsmith)

    private var reverbEnabled = false
    private var reverbMix = 0.3f
    private var reverbLowCut = 0f
    private var reverbHighCut = 0f
    private var lastErrorMessage: String? = null

    // JNI methods
    private external fun startNativeAudioEngine(sampleRate: Int, channels: Int): Boolean
    private external fun setNativePitch(semitones: Float)
    private external fun setNativeGain(gain: Float)
    private external fun setNativeProfile(profileId: Int)
    private external fun setNativeReverb(enabled: Boolean, mix: Float, lowCut: Float, highCut: Float)
    private external fun setNativeReverbAdvanced(predelay: Float, decay: Float, width: Float)
    private external fun isNativeEngineRunning(): Boolean
    private external fun processAudioBuffer(buffer: ShortArray, size: Int)
    private external fun stopNativeAudioEngine()

    init {
        System.loadLibrary("pitchshifter_engine")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        currentInstance = this

        // Load saved preferences
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        currentPitch = prefs.getFloat(KEY_PITCH, 0.0f)
        currentGain = prefs.getFloat(KEY_GAIN, 1.5f)
        currentProfile = prefs.getInt(KEY_PROFILE, 0).coerceIn(0, 2)
        reverbEnabled = prefs.getBoolean(KEY_REVERB_ENABLED, false)
        reverbMix = prefs.getFloat(KEY_REVERB_MIX, 0.3f).coerceIn(0f, 1f)
        reverbLowCut = prefs.getFloat(KEY_REVERB_LOW_CUT, 0f).coerceIn(0f, 1000f)
        reverbHighCut = prefs.getFloat(KEY_REVERB_HIGH_CUT, 0f).coerceIn(0f, 20000f)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PITCH_UP -> {
                setPitch((currentPitch + 1f).coerceIn(-12f, 12f))
                return START_NOT_STICKY
            }
            ACTION_PITCH_DOWN -> {
                setPitch((currentPitch - 1f).coerceIn(-12f, 12f))
                return START_NOT_STICKY
            }
            ACTION_PITCH_RESET -> {
                setPitch(0f)
                return START_NOT_STICKY
            }
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_PITCH -> {
                val pitch = intent.getFloatExtra(EXTRA_PITCH, currentPitch)
                setPitch(pitch)
                return START_NOT_STICKY
            }
            ACTION_UPDATE_GAIN -> {
                val gain = intent.getFloatExtra(EXTRA_GAIN, currentGain)
                setGain(gain)
                return START_NOT_STICKY
            }
            ACTION_UPDATE_PROFILE -> {
                val profile = intent.getIntExtra(EXTRA_PROFILE, currentProfile)
                setProfile(profile)
                return START_NOT_STICKY
            }
        }

        createNotificationChannel()
        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = if (intent?.hasExtra(EXTRA_RESULT_CODE) == true) {
            intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        } else {
            capturedResultCode
        }

        val data = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } catch (e: Exception) {
                null
            }
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }) ?: capturedData

        if (resultCode != Activity.RESULT_OK || data == null) {
            lastErrorMessage = "Screen capture permission not granted (resultCode=$resultCode, data=${if (data != null) "valid" else "null"})."
            Log.e(TAG, lastErrorMessage!!)
            notifyMetrics(0)
            stopSelf()
            return START_NOT_STICKY
        }

        val projectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        if (mediaProjection == null) {
            lastErrorMessage = "Failed to obtain MediaProjection. Permission was denied or revoked by system."
            Log.e(TAG, lastErrorMessage!!)
            notifyMetrics(0)
            stopSelf()
            return START_NOT_STICKY
        }

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (shuttingDown) return
                Log.i(TAG, "MediaProjection stopped by system")
                lastErrorMessage = "MediaProjection stopped by system."
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        startAudioCapture()
        return START_NOT_STICKY
    }

    fun getCurrentPitch(): Float = currentPitch
    fun getCurrentGain(): Float = currentGain
    fun getCurrentProfile(): Int = currentProfile
    fun isCaptureActive(): Boolean = isCapturing

    fun setPitch(semitones: Float) {
        currentPitch = semitones
        setNativePitch(semitones)
        savePref(KEY_PITCH, semitones)
        updateNotification()
        notifyMetrics(0)
        Log.i(TAG, "Pitch updated to $semitones semitones")
    }

    fun setGain(gain: Float) {
        currentGain = gain
        setNativeGain(gain)
        savePref(KEY_GAIN, gain)
        updateNotification()
        notifyMetrics(0)
        Log.i(TAG, "Gain updated to ${gain}x")
    }

    fun setProfile(profile: Int) {
        currentProfile = profile
        setNativeProfile(profile)
        savePref(KEY_PROFILE, profile)
        notifyMetrics(0)
        Log.i(TAG, "Profile updated to $profile")
    }

    fun setReverb(enabled: Boolean, mix: Float, lowCut: Float, highCut: Float) {
        reverbEnabled = enabled
        reverbMix = mix.coerceIn(0f, 1f)
        reverbLowCut = lowCut.coerceIn(0f, 1000f)
        reverbHighCut = highCut.coerceIn(0f, 20000f)
        setNativeReverb(reverbEnabled, reverbMix, reverbLowCut, reverbHighCut)
    }

    fun setReverbAdvanced(predelay: Float, decay: Float, width: Float) {
        setNativeReverbAdvanced(predelay, decay, width)
    }

    private fun savePref(key: String, value: Any) {
        val editor = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
        when (value) {
            is Float -> editor.putFloat(key, value)
            is Int -> editor.putInt(key, value)
        }
        editor.apply()
    }

    private fun startAudioCapture() {
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()

            var chosenSampleRate = 48000
            var record: AudioRecord? = null

            for (rate in intArrayOf(48000, 44100)) {
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                // Keep more captured audio available during brief scheduling stalls;
                // reads below remain small so processing still happens frequently.
                val bufferSize = if (minBuf > 0) minBuf * 16 else 32768

                try {
                    val candidate = AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(captureConfig)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(bufferSize)
                        .build()

                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        record = candidate
                        chosenSampleRate = rate
                        Log.i(TAG, "AudioRecord initialized successfully at $rate Hz")
                        break
                    } else {
                        candidate.release()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to initialize AudioRecord at $rate Hz", e)
                }
            }

            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                lastErrorMessage = "AudioRecord failed to initialize (Hardware capture unsupported or blocked by system)."
                Log.e(TAG, lastErrorMessage!!)
                notifyMetrics(0)
                stopSelf()
                return
            }
            audioRecord = record

            // Apply the saved profile before opening the stream so its initial
            // buffering and SoundTouch settings match the selected mode.
            setNativeProfile(currentProfile)
            val engineStarted = startNativeAudioEngine(chosenSampleRate, CHANNELS)
            if (!engineStarted) {
                lastErrorMessage = "Native audio output stream failed to start."
                Log.e(TAG, lastErrorMessage!!)
                notifyMetrics(0)
                stopSelf()
                return
            }

            setNativePitch(currentPitch)
            setNativeGain(currentGain)
            setNativeReverb(reverbEnabled, reverbMix, reverbLowCut, reverbHighCut)
            val reverbPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            setNativeReverbAdvanced(
                if (reverbPrefs.getBoolean("adv_delay_on", false)) reverbPrefs.getInt("adv_delay", 30).toFloat() else -1f,
                if (reverbPrefs.getBoolean("adv_decay_on", false)) reverbPrefs.getInt("adv_decay", 18) / 10f else -1f,
                if (reverbPrefs.getBoolean("adv_width_on", false)) reverbPrefs.getInt("adv_width", 100) / 100f else -1f
            )

            audioRecord?.startRecording()
            isCapturing = true
            lastErrorMessage = null

            val actualBufferSize = AudioRecord.getMinBufferSize(
                chosenSampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).let { if (it > 0) it * 4 else 8192 }

            captureThread = Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (e: SecurityException) {
                    Log.w(TAG, "Could not raise audio thread priority", e)
                }
                val buffer = ShortArray(actualBufferSize / 2)
                var lastUiUpdate = System.currentTimeMillis()
                var sumSquares = 0.0
                var sampleCountInInterval = 0

                while (isCapturing) {
                    // Smaller reads feed the low-latency processor more often.
                    // Music retains its existing larger read size.
                    val requestedSamples = if (currentProfile != 1) {
                        minOf(buffer.size, (chosenSampleRate / 100) * CHANNELS)
                    } else buffer.size
                    val read = audioRecord?.read(buffer, 0, requestedSamples) ?: 0
                    if (read > 0) {
                        processAudioBuffer(buffer, read)

                        for (i in 0 until read) {
                            val sample = buffer[i].toDouble() / 32768.0
                            sumSquares += sample * sample
                        }
                        sampleCountInInterval += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdate >= 80) {
                            val rms = if (sampleCountInInterval > 0) {
                                sqrt(sumSquares / sampleCountInInterval)
                            } else 0.0

                            val percent = (rms * 250).toInt().coerceIn(0, 100)
                            notifyMetrics(percent)

                            sumSquares = 0.0
                            sampleCountInInterval = 0
                            lastUiUpdate = now
                        }
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read returned error code: $read")
                    }
                }
            }, "AudioCaptureThread")
            captureThread?.start()

            Log.i(TAG, "Audio capture running at $chosenSampleRate Hz")
            updateNotification()
            notifyMetrics(0)
        } catch (e: Exception) {
            lastErrorMessage = "Exception starting capture: ${e.message}"
            Log.e(TAG, lastErrorMessage!!, e)
            notifyMetrics(0)
            stopSelf()
        }
    }

    private fun notifyMetrics(signalPercent: Int) {
        val listener = metricsListener ?: return
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            listener.onMetricsUpdated(
                isCapturing = isCapturing,
                engineRunning = if (isCapturing) isNativeEngineRunning() else false,
                signalPercent = signalPercent,
                errorMessage = lastErrorMessage
            )
        }
    }

    private fun updateNotification() {
        if (!isCapturing) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, createNotification())
    }

    private fun createNotification(): Notification {
        val sign = if (currentPitch > 0) "+" else ""
        val contentText = String.format("Pitch: %s%.1f st | Gain: %.1fx", sign, currentPitch, currentGain)

        // PendingIntent flags
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        // Tap to open MainActivity
        val openAppIntent = Intent(this, MainActivity::class.java)
        val openAppPendingIntent = PendingIntent.getActivity(this, 0, openAppIntent, flags)

        // Action: [-1 st]
        val downIntent = Intent(this, AudioCaptureService::class.java).apply { action = ACTION_PITCH_DOWN }
        val downPendingIntent = PendingIntent.getService(this, 1, downIntent, flags)

        // Action: [+1 st]
        val upIntent = Intent(this, AudioCaptureService::class.java).apply { action = ACTION_PITCH_UP }
        val upPendingIntent = PendingIntent.getService(this, 2, upIntent, flags)

        // Action: [0 st (Reset)]
        val resetIntent = Intent(this, AudioCaptureService::class.java).apply { action = ACTION_PITCH_RESET }
        val resetPendingIntent = PendingIntent.getService(this, 3, resetIntent, flags)

        // Action: [Stop]
        val stopIntent = Intent(this, AudioCaptureService::class.java).apply { action = ACTION_STOP_SERVICE }
        val stopPendingIntent = PendingIntent.getService(this, 4, stopIntent, flags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Pitch Shifter Active")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.arrow_down_float, "-1 st", downPendingIntent)
            .addAction(android.R.drawable.arrow_up_float, "+1 st", upPendingIntent)
            .addAction(android.R.drawable.ic_menu_rotate, "Reset", resetPendingIntent)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPendingIntent)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setShowActionsInCompactView(0, 1, 3))
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Audio capture notifications with playback controls"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        shuttingDown = true
        super.onDestroy()
        currentInstance = null
        isCapturing = false

        capturedResultCode = Activity.RESULT_CANCELED
        capturedData = null

        captureThread?.join(1500)
        captureThread = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing AudioRecord", e)
        }
        audioRecord = null

        stopNativeAudioEngine()

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping MediaProjection", e)
        }
        mediaProjection = null

        notifyMetrics(0)
        Log.i(TAG, "Audio capture service destroyed")
    }
}
