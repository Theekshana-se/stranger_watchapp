package com.theekshana.strangerwatchapp

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifierResult
import com.google.mediapipe.tasks.audio.core.RunningMode
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.components.containers.AudioData.AudioDataFormat
import com.google.mediapipe.tasks.core.BaseOptions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.sqrt

class AudioClassifierHelper(
    val context: Context,
    var classificationThreshold: Float = DISPLAY_THRESHOLD,
    var overlap: Int = DEFAULT_OVERLAP,
    var numOfResults: Int = DEFAULT_NUM_OF_RESULTS,
    var runningMode: RunningMode = RunningMode.AUDIO_STREAM,
    var listener: ClassifierListener? = null,
) {

    private var recorder: AudioRecord? = null
    private var executor: ScheduledThreadPoolExecutor? = null
    private var audioClassifier: AudioClassifier? = null
    private val restarting = AtomicBoolean(false)
    private var lastResultUptimeMs: Long = 0L
    private val requiredInputSamples: Int = SAMPLING_RATE_IN_HZ
    private val audioBuffer: FloatArray = FloatArray(requiredInputSamples)
    private var nextTimestampMs: Long = 0L
    private var intervalMs: Long = 0L
    private val classifyRunnable = Runnable {
        recorder?.let { classifyAudioAsync(it) }
    }
    private val watchdogRunnable = Runnable {
        val now = SystemClock.uptimeMillis()
        val last = lastResultUptimeMs
        if (last != 0L && now - last > WATCHDOG_STALL_MS) {
            restart("Audio stream stalled")
        }
    }

    init {
        initClassifier()
    }

    @SuppressLint("MissingPermission")
    fun initClassifier() {
        val baseOptionsBuilder = BaseOptions.builder()
        baseOptionsBuilder.setModelAssetPath(YAMNET_MODEL)

        try {
            val baseOptions = baseOptionsBuilder.build()
            val optionsBuilder =
                AudioClassifier.AudioClassifierOptions.builder()
                    .setScoreThreshold(classificationThreshold)
                    .setMaxResults(numOfResults)
                    .setBaseOptions(baseOptions)
                    .setRunningMode(runningMode)

            if (runningMode == RunningMode.AUDIO_STREAM) {
                optionsBuilder
                    .setResultListener(this::streamAudioResultListener)
                    .setErrorListener(this::streamAudioErrorListener)
            }

            val options = optionsBuilder.build()
            audioClassifier = AudioClassifier.createFromOptions(context, options)

            if (runningMode == RunningMode.AUDIO_STREAM) {
                // Manually create AudioRecord with MIC source to ensure we capture input
                try {
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLING_RATE_IN_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_FLOAT,
                        bufferSizeInBytes()
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to create AudioRecord with MIC source: ${e.message}")
                    // Fallback to MediaPipe helper if manual creation fails
                    recorder = audioClassifier!!.createAudioRecord(
                        AudioFormat.CHANNEL_IN_DEFAULT,
                        SAMPLING_RATE_IN_HZ,
                        bufferSizeInBytes()
                    )
                }
                startAudioClassification()
            }
        } catch (e: IllegalStateException) {
            listener?.onError("Audio Classifier failed to initialize.")
            Log.e(TAG, "MP task failed to load with error: ${e.message}")
        } catch (e: RuntimeException) {
            listener?.onError("Audio Classifier failed to initialize.")
            Log.e(TAG, "MP task failed to load with error: ${e.message}")
        }
    }

    private fun startAudioClassification() {
        if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            return
        }

        lastResultUptimeMs = 0L
        nextTimestampMs = 0L
        recorder?.startRecording()
        executor = ScheduledThreadPoolExecutor(2)

        val lengthInMilliSeconds =
            ((requiredInputSamples * 1.0f) / SAMPLING_RATE_IN_HZ) * 1000
        val interval = (lengthInMilliSeconds * (1 - (overlap * 0.25))).toLong()
        if (interval <= 0L) {
            listener?.onError("Invalid overlap setting.")
            restart("Invalid interval: $interval")
            return
        }
        intervalMs = interval

        executor?.scheduleAtFixedRate(
            classifyRunnable,
            0,
            interval,
            TimeUnit.MILLISECONDS
        )

        executor?.scheduleAtFixedRate(
            watchdogRunnable,
            WATCHDOG_CHECK_MS,
            WATCHDOG_CHECK_MS,
            TimeUnit.MILLISECONDS
        )
    }

    private fun classifyAudioAsync(audioRecord: AudioRecord) {
        val classifier = audioClassifier ?: return
        val rec = recorder ?: return
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            restart("AudioRecord not initialized")
            return
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            restart("AudioRecord not recording")
            return
        }

        try {
            Arrays.fill(audioBuffer, 0f)
            val read = readBestEffort(audioRecord, audioBuffer)
            Log.v(TAG, "Read audio samples: $read")
            if (read < 0) {
                restart("AudioRecord read failed: $read")
                return
            }

            val (rms, peak) = computeLevels(audioBuffer, requiredInputSamples)
            listener?.onAudioLevel(rms = rms, peak = peak)

            val audioData = AudioData.create(
                AudioDataFormat.create(rec.format),
                requiredInputSamples
            )
            audioData.load(audioBuffer)
            val timestampMs = nextTimestampMs
            nextTimestampMs += intervalMs
            classifier.classifyAsync(audioData, timestampMs)
        } catch (t: Throwable) {
            listener?.onError(t.message ?: "Audio classification failed")
            restart("Exception: ${t.javaClass.simpleName}")
        }
    }

    fun stopAudioClassification() {
        executor?.shutdownNow()
        executor = null

        try {
            recorder?.stop()
        } catch (_: Throwable) {
        }
        try {
            recorder?.release()
        } catch (_: Throwable) {
        }
        recorder = null

        try {
            audioClassifier?.close()
        } catch (_: Throwable) {
        }
        audioClassifier = null
        lastResultUptimeMs = 0L
        restarting.set(false)
    }

    fun isClosed(): Boolean = audioClassifier == null

    private fun streamAudioResultListener(resultListener: AudioClassifierResult) {
        lastResultUptimeMs = SystemClock.uptimeMillis()
        listener?.onResult(ResultBundle(listOf(resultListener), 0))
    }

    private fun streamAudioErrorListener(e: RuntimeException) {
        listener?.onError(e.message.toString())
    }

    data class ResultBundle(
        val results: List<AudioClassifierResult>,
        val inferenceTime: Long,
    )

    companion object {
        private const val TAG = "WearAudioClassifier"
        const val DISPLAY_THRESHOLD = 0.1f
        const val DEFAULT_NUM_OF_RESULTS = 2
        const val DEFAULT_OVERLAP = 2
        const val YAMNET_MODEL = "yamnet.tflite"

        private const val SAMPLING_RATE_IN_HZ = 16000
        private const val BUFFER_SIZE_FACTOR: Int = 8   // 4× larger to avoid overrun
        const val EXPECTED_INPUT_LENGTH = 0.975F
        private const val MAX_READ_ATTEMPTS = 10

        private const val WATCHDOG_CHECK_MS = 2_000L
        private const val WATCHDOG_STALL_MS = 8_000L
    }

    interface ClassifierListener {
        fun onError(error: String)
        fun onAudioLevel(rms: Float, peak: Float)
        fun onResult(resultBundle: ResultBundle)
    }

    private fun restart(reason: String) {
        if (!restarting.compareAndSet(false, true)) return
        Log.e(TAG, "Restarting classifier: $reason")
        Thread {
            try {
                stopAudioClassification()
                initClassifier()
            } finally {
                restarting.set(false)
            }
        }.start()
    }

    private fun bufferSizeInBytes(): Int {
        val requested = requiredInputSamples * Float.SIZE_BYTES * BUFFER_SIZE_FACTOR
        val minSize =
            AudioRecord.getMinBufferSize(
                SAMPLING_RATE_IN_HZ,
                AudioFormat.CHANNEL_IN_DEFAULT,
                AudioFormat.ENCODING_PCM_FLOAT
            )
        return maxOf(requested, minSize)
    }

    private fun readBestEffort(audioRecord: AudioRecord, target: FloatArray): Int {
        var offset = 0
        repeat(MAX_READ_ATTEMPTS) {
            if (offset >= target.size) return offset
            val read =
                audioRecord.read(target, offset, target.size - offset, AudioRecord.READ_NON_BLOCKING)
            if (read < 0) return read
            if (read == 0) return offset
            offset += read
        }
        return offset
    }

    private fun computeLevels(buffer: FloatArray, count: Int): Pair<Float, Float> {
        var peak = 0f
        var sumSquares = 0.0
        for (i in 0 until count) {
            val v = buffer[i]
            val av = abs(v)
            if (av > peak) peak = av
            sumSquares += (v * v).toDouble()
        }
        val rms = sqrt(sumSquares / count)
        return rms.toFloat().coerceIn(0f, 1f) to peak.coerceIn(0f, 1f)
    }
}

