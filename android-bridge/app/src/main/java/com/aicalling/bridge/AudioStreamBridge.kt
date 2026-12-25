package com.aicalling.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * AudioStreamBridge (Production Zero-Echo DSP Engine — Android 12–17 Compatible)
 * - Modern AudioManager.setCommunicationDevice(TYPE_BUILTIN_SPEAKER) + OnCommunicationDeviceChangedListener
 * - Explicit AudioFocusRequest (AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
 * - USAGE_ASSISTANCE_NAVIGATION_GUIDANCE + CONTENT_TYPE_SPEECH AudioTrack for in-call speech playback
 * - 95% max volume enforcement on STREAM_MUSIC, STREAM_VOICE_CALL, and STREAM_ACCESSIBILITY
 * - WebRTC SDK native AEC probe + AcousticEchoCanceler + NoiseSuppressor + AutomaticGainControl
 * - Real-time 16kHz PCM16 Jitter Buffer (<1.0s latency) + adaptive Smart VAD with barge-in
 */
class AudioStreamBridge(
    private val context: Context,
    private val onUplinkSpeechFrame: (ByteArray) -> Unit
) {
    companion object {
        private const val TAG = "AudioStreamBridge"
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_SAMPLES = 320
        const val FRAME_BYTES = FRAME_SAMPLES * 2

        private const val JITTER_QUEUE_CAPACITY = 18
        private const val JITTER_PREBUFFER_FRAMES = 2

        private const val MIN_SPEECH_RMS = 380.0
        private const val AI_SPEAKING_BARGEIN_MULTIPLIER = 3.2
        private const val AI_SPEAKING_BARGEIN_FLOOR = 1550.0
        private const val HANGOVER_FRAMES = 12
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val ownerTakeoverActive = AtomicBoolean(false)
    private val listenLiveEnabled = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    private var audioFocusRequest: AudioFocusRequest? = null
    private var commDeviceChangedListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private var captureJob: Job? = null
    private var playbackJob: Job? = null

    private val jitterQueue = ArrayBlockingQueue<ByteArray>(JITTER_QUEUE_CAPACITY)
    private val downlinkRemainder = ArrayList<Byte>(FRAME_BYTES * 2)

    @Volatile private var lastAiOutputRms: Double = 0.0
    private val lastAiOutputTsMs = AtomicLong(0L)

    @Volatile
    var webRtcHardwareAecSupported: Boolean = false
        private set

    fun setOwnerTakeover(active: Boolean) {
        ownerTakeoverActive.set(active)
        if (active) {
            jitterQueue.clear()
            synchronized(downlinkRemainder) { downlinkRemainder.clear() }
            try { audioTrack?.pause(); audioTrack?.flush() } catch (_: Exception) {}
            configureAudioManager(enableSpeakerphone = true, inCallTakeover = true)
            Log.i(TAG, "Owner Takeover ACTIVE: AI muted, local mic routed directly to call.")
        } else {
            try { audioTrack?.play() } catch (_: Exception) {}
            configureAudioManager(enableSpeakerphone = true, inCallTakeover = false)
            Log.i(TAG, "Owner Takeover ENDED: AI audio pipeline resumed for farewell.")
        }
    }

    fun setListenLive(enabled: Boolean) {
        listenLiveEnabled.set(enabled)
        if (running.get() && !ownerTakeoverActive.get()) {
            boostActiveCallVolumes()
        }
        Log.i(TAG, "Listen Live monitoring enabled=$enabled")
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        ownerTakeoverActive.set(false)

        webRtcHardwareAecSupported = try {
            JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        } catch (t: Throwable) {
            false
        }

        registerCommunicationDeviceGuard()
        configureAudioManager(enableSpeakerphone = true, inCallTakeover = false)
        boostActiveCallVolumes()
        requestTransientAudioFocus()

        jitterQueue.clear()
        synchronized(downlinkRemainder) { downlinkRemainder.clear() }

        val minRecBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_BYTES * 8)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecBuf
        )
        audioRecord = recorder
        val sessionId = recorder.audioSessionId

        if (AcousticEchoCanceler.isAvailable()) {
            aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
        }
        if (AutomaticGainControl.isAvailable()) {
            agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
        }

        val minPlayBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_BYTES * 6)

        val player = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(minPlayBuf)
            .setSessionId(sessionId)
            .build()

        audioTrack = player
        player.play()
        recorder.startRecording()

        startCaptureLoop(recorder)
        startJitterPlaybackLoop(player)
        Log.i(TAG, "AudioStreamBridge started (Android 17 nav-speech + setCommunicationDevice + AudioFocus + AEC/NS/AGC).")
    }

    fun playDownlinkAudio(pcm16Bytes: ByteArray) {
        if (!running.get() || ownerTakeoverActive.get() || pcm16Bytes.isEmpty()) return
        synchronized(downlinkRemainder) {
            for (b in pcm16Bytes) {
                downlinkRemainder.add(b)
            }
            while (downlinkRemainder.size >= FRAME_BYTES) {
                val chunk = ByteArray(FRAME_BYTES) { idx -> downlinkRemainder[idx] }
                downlinkRemainder.subList(0, FRAME_BYTES).clear()
                if (!jitterQueue.offer(chunk)) {
                    jitterQueue.poll()
                    jitterQueue.offer(chunk)
                }
            }
        }
    }

    private fun startCaptureLoop(recorder: AudioRecord) {
        captureJob = scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val frameBuf = ByteArray(FRAME_BYTES)
            var noiseFloorRms = 220.0
            var hangoverLeft = 0

            while (isActive && running.get()) {
                val read = recorder.read(frameBuf, 0, FRAME_BYTES)
                if (read != FRAME_BYTES) continue

                if (ownerTakeoverActive.get()) continue

                val rms = computeRms(frameBuf)
                val zcr = computeZeroCrossingRate(frameBuf)
                val aiRecentlySpoke = (System.currentTimeMillis() - lastAiOutputTsMs.get()) < 320L

                val adaptiveThreshold = max(MIN_SPEECH_RMS, noiseFloorRms * 2.4)
                val effectiveThreshold = if (aiRecentlySpoke && lastAiOutputRms > 280.0) {
                    max(AI_SPEAKING_BARGEIN_FLOOR, adaptiveThreshold * AI_SPEAKING_BARGEIN_MULTIPLIER)
                } else {
                    adaptiveThreshold
                }

                val isVoice = rms >= effectiveThreshold && zcr in 0.015..0.44

                if (isVoice) {
                    if (aiRecentlySpoke) {
                        jitterQueue.clear()
                    }
                    hangoverLeft = HANGOVER_FRAMES
                    onUplinkSpeechFrame(frameBuf.copyOf())
                } else {
                    if (!aiRecentlySpoke) {
                        noiseFloorRms = (noiseFloorRms * 0.95) + (rms * 0.05)
                    }
                    if (hangoverLeft > 0) {
                        hangoverLeft--
                        onUplinkSpeechFrame(frameBuf.copyOf())
                    }
                }
            }
        }
    }

    private fun startJitterPlaybackLoop(player: AudioTrack) {
        playbackJob = scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var primed = false
            while (isActive && running.get()) {
                if (ownerTakeoverActive.get()) {
                    Thread.sleep(30)
                    continue
                }
                if (!primed) {
                    if (jitterQueue.size < JITTER_PREBUFFER_FRAMES) {
                        val first = jitterQueue.poll(30, TimeUnit.MILLISECONDS) ?: continue
                        writeFrameToTrack(player, first)
                        primed = true
                        continue
                    }
                    primed = true
                }

                val frame = jitterQueue.poll(40, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    writeFrameToTrack(player, frame)
                } else {
                    primed = false
                }
            }
        }
    }

    private fun writeFrameToTrack(player: AudioTrack, frame: ByteArray) {
        if (ownerTakeoverActive.get()) return
        lastAiOutputRms = computeRms(frame)
        lastAiOutputTsMs.set(System.currentTimeMillis())
        try {
            player.write(frame, 0, frame.size, AudioTrack.WRITE_BLOCKING)
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack write error: ${e.message}")
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        ownerTakeoverActive.set(false)
        captureJob?.cancel()
        playbackJob?.cancel()
        captureJob = null
        playbackJob = null
        jitterQueue.clear()

        unregisterCommunicationDeviceGuard()
        abandonTransientAudioFocus()

        try { aec?.release() } catch (_: Exception) {}
        try { ns?.release() } catch (_: Exception) {}
        try { agc?.release() } catch (_: Exception) {}
        aec = null; ns = null; agc = null

        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null

        configureAudioManager(enableSpeakerphone = false, inCallTakeover = false)
    }

    private fun forceSpeakerCommunicationDevice(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val speakerDevice = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speakerDevice != null) {
                    val ok = am.setCommunicationDevice(speakerDevice)
                    Log.i(TAG, "setCommunicationDevice(TYPE_BUILTIN_SPEAKER) -> $ok")
                }
            } catch (e: Exception) {
                Log.w(TAG, "setCommunicationDevice failed: ${e.message}")
            }
        }
    }

    private fun registerCommunicationDeviceGuard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        unregisterCommunicationDeviceGuard()
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (running.get() && !ownerTakeoverActive.get() &&
                device?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            ) {
                Log.i(TAG, "Dialer reset route to ${device?.type}; forcing TYPE_BUILTIN_SPEAKER back on.")
                forceSpeakerCommunicationDevice(am)
            }
        }
        commDeviceChangedListener = listener
        try {
            am.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
        } catch (e: Exception) {
            Log.w(TAG, "addOnCommunicationDeviceChangedListener failed: ${e.message}")
        }
    }

    private fun unregisterCommunicationDeviceGuard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val listener = commDeviceChangedListener ?: return
        commDeviceChangedListener = null
        try {
            am.removeOnCommunicationDeviceChangedListener(listener)
        } catch (_: Exception) {}
    }

    private fun requestTransientAudioFocus() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { focusChange ->
                    Log.d(TAG, "AudioFocus changed: $focusChange")
                }
                .build()
            audioFocusRequest = req
            val res = am.requestAudioFocus(req)
            Log.i(TAG, "AudioFocusRequest(GAIN_TRANSIENT_MAY_DUCK) result=$res")
        } catch (e: Exception) {
            Log.w(TAG, "requestAudioFocus failed: ${e.message}")
        }
    }

    private fun abandonTransientAudioFocus() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val req = audioFocusRequest ?: return
        audioFocusRequest = null
        try {
            am.abandonAudioFocusRequest(req)
        } catch (_: Exception) {}
    }

    private fun boostActiveCallVolumes() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        for (stream in intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_VOICE_CALL,
            AudioManager.STREAM_ACCESSIBILITY
        )) {
            try {
                val maxVol = am.getStreamMaxVolume(stream)
                if (maxVol > 0) {
                    val target = (maxVol * 0.95).roundToInt().coerceIn(1, maxVol)
                    am.setStreamVolume(stream, target, 0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Volume boost failed for stream $stream: ${e.message}")
            }
        }
    }

    private fun configureAudioManager(enableSpeakerphone: Boolean, inCallTakeover: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            am.mode = when {
                inCallTakeover -> AudioManager.MODE_IN_CALL
                enableSpeakerphone -> AudioManager.MODE_IN_COMMUNICATION
                else -> AudioManager.MODE_NORMAL
            }
            if (enableSpeakerphone) {
                forceSpeakerCommunicationDevice(am)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { am.clearCommunicationDevice() } catch (_: Exception) {}
            }
            am.isMicrophoneMute = false
        } catch (e: Exception) {
            Log.w(TAG, "Failed configuring AudioManager: ${e.message}")
        }
    }

    private fun computeRms(pcm16: ByteArray): Double {
        val count = pcm16.size / 2
        if (count == 0) return 0.0
        val bb = ByteBuffer.wrap(pcm16).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = bb.short.toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / count)
    }

    private fun computeZeroCrossingRate(pcm16: ByteArray): Double {
        val count = pcm16.size / 2
        if (count <= 1) return 0.0
        val bb = ByteBuffer.wrap(pcm16).order(ByteOrder.LITTLE_ENDIAN)
        var prev = bb.short.toInt()
        var crossings = 0
        for (i in 1 until count) {
            val cur = bb.short.toInt()
            if ((prev >= 0 && cur < 0) || (prev < 0 && cur >= 0)) {
                crossings++
            }
            prev = cur
        }
        return crossings.toDouble() / (count - 1).toDouble()
    }
}
