package com.khaled.rockstudio.record

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.tanh

/**
 * Real-time AAC audio encoder mixing Microphone + Internal Game Audio (Android 10+).
 * On Android 9 (API 28) and below, safely falls back to Microphone only without crashing.
 * Uses monotonic timestamps anchored to a single startNanoTime clock to keep audio strictly synced.
 */
class AudioCaptureMixer(
    private val mediaProjection: MediaProjection?,
    private val captureInternal: Boolean,
    private val captureMic: Boolean,
    private val micGain: Float,
    private val noiseGate: Boolean,
    private val bitrateBps: Int,
    private val startNanoTime: Long,
    private val onFormatChanged: (MediaFormat) -> Unit,
    private val onSampleEncoded: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
) {
    private val sampleRate = 48_000
    private val chunkSamples = 1024 // ~21.3ms per AAC frame
    private val running = AtomicBoolean(false)

    private var encoder: MediaCodec? = null
    private var micRecord: AudioRecord? = null
    private var internalRecord: AudioRecord? = null
    private var workerThread: Thread? = null

    val isActive: Boolean
        get() = captureInternal || captureMic

    fun start(): Boolean {
        if (!isActive) return false

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkSamples * 4)
        val bufferBytes = max(minBuf * 2, chunkSamples * 8)

        if (captureMic) {
            micRecord = createMicRecord(bufferBytes)
        }

        // Safely guard AudioPlaybackCapture behind SDK_INT >= Q (API 29)
        if (captureInternal && mediaProjection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            internalRecord = InternalAudioCapture.createAudioRecord(
                mediaProjection = mediaProjection,
                sampleRate = sampleRate,
                bufferSizeBytes = bufferBytes
            )
        }

        if (micRecord == null && internalRecord == null) {
            return false
        }

        return try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, chunkSamples * 4)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            micRecord?.startRecording()
            internalRecord?.startRecording()

            running.set(true)
            workerThread = Thread(::runLoop, "RockAudioMixer").apply {
                priority = Thread.MAX_PRIORITY - 1
                start()
            }
            true
        } catch (_: Throwable) {
            releaseAll()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun createMicRecord(bufferBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun runLoop() {
        val micBuf = ShortArray(chunkSamples)
        val intBuf = ShortArray(chunkSamples)
        val mixBuf = ByteArray(chunkSamples * 2)
        val mixShort = ByteBuffer.wrap(mixBuf).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val bufferInfo = MediaCodec.BufferInfo()
        var gateEnv = 1.0f
        var hpPrevIn = 0.0f
        var hpPrevOut = 0.0f
        var totalSamplesSent = 0L

        try {
            while (running.get()) {
                val micRead = if (micRecord != null) {
                    readFully(micRecord!!, micBuf, chunkSamples)
                } else {
                    0
                }
                val intRead = if (internalRecord != null) {
                    readNonBlocking(internalRecord!!, intBuf, chunkSamples)
                } else {
                    0
                }

                val samples = max(micRead, intRead).takeIf { it > 0 } ?: run {
                    // Emit silence chunk so A/V clock never stalls during quiet PUBG scenes
                    Thread.sleep(15)
                    chunkSamples
                }

                mixShort.clear()
                for (i in 0 until samples) {
                    var m = if (i < micRead) micBuf[i] / 32768.0f else 0.0f
                    val g = if (i < intRead) intBuf[i] / 32768.0f else 0.0f

                    if (noiseGate && micRead > 0) {
                        // Gentle 80Hz high-pass filter cuts handling rumble & fan hum
                        val hp = 0.9896f * (hpPrevOut + m - hpPrevIn)
                        hpPrevIn = m
                        hpPrevOut = hp
                        m = hp

                        val target = if (abs(m) > 0.01f) 1.0f else 0.28f
                        val coeff = if (target > gateEnv) 0.02f else 0.001f
                        gateEnv += (target - gateEnv) * coeff
                        m *= gateEnv
                    }

                    m *= micGain
                    var combined = m + g
                    // Soft tanh limiter stops gunfire + loud voice from clipping
                    if (combined > 0.85f || combined < -0.85f) {
                        combined = (tanh(combined * 1.15) * 0.96).toFloat()
                    }
                    val pcm = (combined.coerceIn(-1.0f, 1.0f) * 32767.0f).toInt().toShort()
                    mixShort.put(pcm)
                }

                val enc = encoder ?: break
                val inIdx = enc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inputBuf = enc.getInputBuffer(inIdx)
                    if (inputBuf != null) {
                        inputBuf.clear()
                        val bytesToWrite = samples * 2
                        inputBuf.put(mixBuf, 0, bytesToWrite)
                        // Lock PTS monotonically to exact sample count anchored to recording start
                        val wallUs = ((System.nanoTime() - startNanoTime) / 1000L).coerceAtLeast(0L)
                        val sampleUs = (totalSamplesSent * 1_000_000L) / sampleRate
                        val ptsUs = if (abs(wallUs - sampleUs) > 150_000L) wallUs else sampleUs
                        totalSamplesSent += samples
                        enc.queueInputBuffer(inIdx, 0, bytesToWrite, ptsUs, 0)
                    }
                }
                drainEncoder(enc, bufferInfo, endOfStream = false)
            }

            // Signal EOS cleanly
            val enc = encoder
            if (enc != null) {
                val inIdx = enc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val ptsUs = ((System.nanoTime() - startNanoTime) / 1000L).coerceAtLeast(0L)
                    enc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drainEncoder(enc, bufferInfo, endOfStream = true)
            }
        } catch (_: Throwable) {
        } finally {
            releaseAll()
        }
    }

    private fun readFully(record: AudioRecord, dst: ShortArray, count: Int): Int {
        return try {
            val n = record.read(dst, 0, count)
            if (n > 0) n else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun readNonBlocking(record: AudioRecord, dst: ShortArray, count: Int): Int {
        return try {
            val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                record.read(dst, 0, count, AudioRecord.READ_NON_BLOCKING)
            } else {
                record.read(dst, 0, count)
            }
            if (n > 0) n else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun drainEncoder(enc: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
        var attempts = 0
        while (true) {
            val outIdx = enc.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++attempts > 25) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onFormatChanged(enc.outputFormat)
                }
                outIdx >= 0 -> {
                    val outBuf = enc.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        onSampleEncoded(outBuf, info)
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                else -> break
            }
        }
    }

    fun stopAndJoin() {
        running.set(false)
        try {
            workerThread?.join(1500L)
        } catch (_: Throwable) {
        }
        releaseAll()
    }

    private fun releaseAll() {
        try {
            micRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            micRecord?.release()
        } catch (_: Throwable) {
        }
        micRecord = null

        try {
            internalRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            internalRecord?.release()
        } catch (_: Throwable) {
        }
        internalRecord = null

        try {
            encoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            encoder?.release()
        } catch (_: Throwable) {
        }
        encoder = null
    }
}
