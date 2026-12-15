package com.realtime.pitchshifter

import android.content.Context
import android.content.ContextWrapper
import android.content.AttributionSource
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Process
import android.os.Binder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Runs under Shizuku's shell identity. The registered policy lives only as long as this service. */
@Keep
class RoutingService : IRoutingService.Stub() {
    private companion object {
        const val RULE_MATCH_USAGE = 1
        const val RULE_MATCH_UID = 4
        const val ROUTE_LOOPBACK = 2
        const val REMOTE_SUBMIX = 8
        const val SAMPLE_RATE = 48000
    }

    private var policy: Any? = null
    private var audioManager: AudioManager? = null
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var running = false

    private external fun startEngine(rate: Int, channels: Int): Boolean
    private external fun pitchEngine(pitch: Float)
    private external fun gainEngine(gain: Float)
    private external fun profileEngine(profile: Int)
    private external fun reverbEngine(enabled: Boolean, mix: Float, lowCut: Float, highCut: Float)
    private external fun reverbAdvancedEngine(predelay: Float, decay: Float, width: Float)
    private external fun processEngine(buffer: ShortArray, size: Int)
    private external fun isEngineRunning(): Boolean
    private external fun stopEngine()

    @Synchronized override fun startRouting(appUid: Int, pitch: Float, gain: Float, profile: Int): String {
        if (running) return ""
        val identity = Binder.clearCallingIdentity()
        try {
            System.loadLibrary("pitchshifter_engine")
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getMethod("currentActivityThread").invoke(null)
            val context = activityThread.getMethod("getSystemContext").invoke(thread) as Context
            audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()
            val add = ruleBuilderClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
            val exclude = ruleBuilderClass.getMethod("excludeMixRule", Int::class.javaPrimitiveType, Any::class.java)
            add.invoke(ruleBuilder, RULE_MATCH_USAGE, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            exclude.invoke(ruleBuilder, RULE_MATCH_UID, Process.myUid())
            exclude.invoke(ruleBuilder, RULE_MATCH_UID, appUid)
            val rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)
            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule)
            val format = AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
            mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, ROUTE_LOOPBACK)
            val mix = mixBuilderClass.getMethod("build").invoke(mixBuilder)
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(context)
            policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix)
            val audioPolicy = policyBuilderClass.getMethod("build").invoke(policyBuilder)
            val register = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", policyClass)
            register.isAccessible = true
            check((register.invoke(null, audioPolicy) as Int) == 0) { "Audio policy registration failed" }
            policy = audioPolicy
            val address = mixClass.getMethod("getRegistration").invoke(mix) as String
            val attributes = AudioAttributes.Builder()
            val preset = AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            preset.invoke(attributes, REMOTE_SUBMIX)
            val addTag = AudioAttributes.Builder::class.java.getDeclaredMethod("addTag", String::class.java)
            addTag.isAccessible = true
            addTag.invoke(attributes, "addr=$address")
            addTag.invoke(attributes, "fixedVolume")
            val inputFormat = AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val recordBuilder = AudioRecord.Builder().setAudioFormat(inputFormat)
                .setBufferSizeInBytes(maxOf(8192, AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 4))
            // The user service runs as shell, even though its code comes from our APK.
            val shellContext = object : ContextWrapper(context) {
                override fun getPackageName() = "com.android.shell"
                override fun getOpPackageName() = "com.android.shell"
                override fun getAttributionSource(): AttributionSource =
                    AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build()
            }
            AudioRecord.Builder::class.java.getMethod("setContext", Context::class.java).invoke(recordBuilder, shellContext)
            val setAttributes = AudioRecord.Builder::class.java.getMethod("setAudioAttributes", AudioAttributes::class.java)
            setAttributes.invoke(recordBuilder, attributes.build())
            val record = recordBuilder.build()
            recorder = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Audio capture failed" }
            profileEngine(profile)
            pitchEngine(pitch)
            gainEngine(gain)
            check(startEngine(SAMPLE_RATE, 2)) { "Audio output failed" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Audio capture did not start" }
            running = true
            worker = Thread({
                val buffer = ShortArray(960)
                var lastOutputCheck = SystemClock.elapsedRealtime()
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    while (running) {
                        val count = record.read(buffer, 0, buffer.size)
                        if (count > 0) processEngine(buffer, count)
                        else if (count < 0) throw IllegalStateException("Audio capture failed: $count")
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastOutputCheck >= 1000) {
                            check(isEngineRunning()) { "Audio output stopped" }
                            lastOutputCheck = now
                        }
                    }
                } catch (error: Exception) {
                    if (running) Log.e("RoutingService", "Capture failed", error)
                } finally {
                    // Stop on a separate thread so cleanup never waits for this worker itself.
                    if (running) Thread({ stopRouting() }, "RoutingCleanup").start()
                }
            }, "RoutingCapture").also { it.start() }
            return ""
        } catch (error: Throwable) {
            Log.e("RoutingService", "Unable to start routing", error)
            try { stopRouting() } catch (cleanup: Exception) { Log.e("RoutingService", "Cleanup failed", cleanup) }
            return error.cause?.toString() ?: error.toString()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun setPitch(pitch: Float) { if (running) pitchEngine(pitch) }
    override fun setGain(gain: Float) { if (running) gainEngine(gain) }
    override fun setProfile(profile: Int) { if (running) profileEngine(profile) }
    override fun setReverb(enabled: Boolean, mix: Float, lowCut: Float, highCut: Float) {
        if (running) reverbEngine(enabled, mix, lowCut, highCut)
    }
    override fun setReverbAdvanced(predelay: Float, decay: Float, width: Float) {
        if (running) reverbAdvancedEngine(predelay, decay, width)
    }
    override fun isRouting(): Boolean = running

    @Synchronized override fun stopRouting() {
        val identity = Binder.clearCallingIdentity()
        try {
            running = false
            try { recorder?.stop() } catch (_: Exception) { }
            if (Thread.currentThread() != worker) worker?.join(1500)
            worker = null
            recorder?.release()
            recorder = null
            try { stopEngine() } catch (_: UnsatisfiedLinkError) { }
            policy?.let {
                val method = AudioManager::class.java.getMethod("unregisterAudioPolicy", it.javaClass)
                method.invoke(audioManager, it)
            }
            policy = null
            audioManager = null
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun destroy() {
        try { stopRouting() } catch (error: Exception) { Log.e("RoutingService", "Cleanup failed", error) }
        exitProcess(0)
    }
}
