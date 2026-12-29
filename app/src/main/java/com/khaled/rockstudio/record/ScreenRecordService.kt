package com.khaled.rockstudio.record

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.khaled.rockstudio.R
import com.khaled.rockstudio.RockStudioApp
import com.khaled.rockstudio.data.AppSettings
import com.khaled.rockstudio.data.VideoGalleryRepo
import com.khaled.rockstudio.ui.MainActivity
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ScreenRecordService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var audioMixer: AudioCaptureMixer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputLegacyFile: File? = null
    private var outputDisplayName: String = ""

    private val muxerLock = Any()
    private var muxerStarted = false
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var expectAudioTrack = false
    private var startNanoTime = 0L
    private var recordingStartNanoTime = 0L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var videoFrameCount = 0

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private var videoThread: Thread? = null
    private val timerHandler = Handler(Looper.getMainLooper())
    private var elapsedSec = 0
    private var recordingStartMs = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRunning.get()) {
                elapsedSec++
                RecordingStateBus.update(
                    RecordUiState(
                        phase = RecordPhase.RECORDING,
                        elapsedSec = elapsedSec,
                        message = "جاري التسجيل..."
                    )
                )
                timerHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!isRunning.get() && !isStopping.get()) {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_DATA)
                    }
                    if (resultCode == Activity.RESULT_OK && data != null) {
                        startRecordingFlow(resultCode, data)
                    } else {
                        RecordingStateBus.setError("لم يتم منح إذن تسجيل الشاشة")
                        stopSelf()
                    }
                }
            }
            ACTION_STOP -> {
                stopRecordingFlow()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecordingFlow(resultCode: Int, data: Intent) {
        val audioMode = AppSettings.getAudioMode(this)
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val wantsMic = (audioMode == AppSettings.AUDIO_MIC || audioMode == AppSettings.AUDIO_BOTH) && hasMicPerm
        val wantsInternal = (audioMode == AppSettings.AUDIO_INTERNAL || audioMode == AppSettings.AUDIO_BOTH) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasMicPerm

        try {
            val notification = buildNotification("جاري تجهيز تسجيل الشاشة...")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wantsMic) {
                    fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIFICATION_ID, notification, fgType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            RecordingStateBus.setError("تعذر تشغيل خدمة التسجيل: ${e.message ?: "تحقق من الصلاحيات"}")
            stopSelf()
            return
        }

        val useCountdown = AppSettings.isCountdownEnabled(this)
        if (useCountdown) {
            isRunning.set(false)
            runCountdown(3) {
                launchRecorderEngine(resultCode, data, wantsInternal, wantsMic)
            }
        } else {
            launchRecorderEngine(resultCode, data, wantsInternal, wantsMic)
        }
    }

    private fun runCountdown(seconds: Int, onDone: () -> Unit) {
        var remaining = seconds
        val tick = object : Runnable {
            override fun run() {
                if (isStopping.get()) return
                if (remaining > 0) {
                    RecordingStateBus.update(
                        RecordUiState(
                            phase = RecordPhase.COUNTDOWN,
                            countdownSec = remaining,
                            message = "يبدأ التسجيل خلال $remaining..."
                        )
                    )
                    remaining--
                    timerHandler.postDelayed(this, 1000L)
                } else {
                    onDone()
                }
            }
        }
        timerHandler.post(tick)
    }

    private fun launchRecorderEngine(
        resultCode: Int,
        data: Intent,
        wantsInternal: Boolean,
        wantsMic: Boolean
    ) {
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, data)
            if (projection == null) {
                failAndStop("تعذر الحصول على جلسة تسجيل الشاشة")
                return
            }
            mediaProjection = projection

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    if (isRunning.get() && !isStopping.get()) {
                        stopRecordingFlow()
                    }
                }
            }, timerHandler)

            val (width, height, dpi) = computeVideoSize()
            val fps = AppSettings.getFps(this).coerceIn(24, 60)
            val quality = AppSettings.getQuality(this)
            val bitrate = computeBitrate(width, height, fps, quality)

            if (!prepareOutputMuxer()) {
                failAndStop("تعذر إنشاء ملف الفيديو — تأكد من توفر مساحة كافية على الهاتف")
                return
            }

            val encoderCreated = createVideoEncoder(width, height, fps, bitrate)
                ?: createVideoEncoder(
                    makeEven((width * 2) / 3).coerceAtLeast(480),
                    makeEven((height * 2) / 3).coerceAtLeast(640),
                    24,
                    1_800_000
                )
            if (encoderCreated == null) {
                failAndStop("معالج الفيديو في الجهاز لا يدعم هذه الدقة — جرّب دقة 480p")
                return
            }

            val (enc, encW, encH) = encoderCreated
            videoEncoder = enc
            inputSurface = enc.createInputSurface()
            enc.start()

            virtualDisplay = projection.createVirtualDisplay(
                "ROCK_STUDIO_DISPLAY",
                encW,
                encH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                timerHandler
            )

            val nowNano = System.nanoTime()
            startNanoTime = nowNano
            recordingStartNanoTime = nowNano
            recordingStartMs = System.currentTimeMillis()
            elapsedSec = 0
            videoFrameCount = 0
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L

            synchronized(muxerLock) {
                muxerStarted = false
                videoTrackIndex = -1
                audioTrackIndex = -1
            }

            val audioBitrate = if (quality == AppSettings.QUALITY_LOW) 64_000 else 128_000
            val micGain = AppSettings.getMicGainPercent(this) / 100f
            val noiseGate = AppSettings.isNoiseGateEnabled(this)

            val mixer = AudioCaptureMixer(
                mediaProjection = projection,
                captureInternal = wantsInternal,
                captureMic = wantsMic,
                micGain = micGain,
                noiseGate = noiseGate,
                bitrateBps = audioBitrate,
                startNanoTime = startNanoTime,
                onFormatChanged = { fmt -> onTrackFormatReady(isVideo = false, fmt) },
                onSampleEncoded = { buf, info -> writeSample(isVideo = false, buf, info) }
            )
            expectAudioTrack = if (mixer.isActive) mixer.start() else false
            audioMixer = if (expectAudioTrack) mixer else null

            isRunning.set(true)
            videoThread = Thread(::drainVideoLoop, "RockVideoEncoder").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

            RecordingStateBus.update(
                RecordUiState(
                    phase = RecordPhase.RECORDING,
                    elapsedSec = 0,
                    message = "جاري التسجيل الآن..."
                )
            )
            updateNotification("جاري تسجيل الشاشة • اضغط للإيقاف")
            timerHandler.postDelayed(timerRunnable, 1000L)
        } catch (e: Throwable) {
            failAndStop("تعذر بدء التسجيل: ${e.message ?: "خطأ غير متوقع"}")
        }
    }

    private fun createVideoEncoder(w: Int, h: Int, fps: Int, bitrate: Int): Triple<MediaCodec, Int, Int>? {
        return try {
            val ew = makeEven(w)
            val eh = makeEven(h)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ew, eh).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            Triple(enc, ew, eh)
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeVideoSize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val screenW = dm.widthPixels.coerceAtLeast(480)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val isLandscape = screenW > screenH
        val targetShortEdge = when (AppSettings.getResolution(this)) {
            AppSettings.RES_480P -> 480
            AppSettings.RES_1080P -> 1080
            else -> 720
        }

        val currentShort = minOf(screenW, screenH)
        val scale = if (currentShort > targetShortEdge) {
            targetShortEdge.toFloat() / currentShort.toFloat()
        } else {
            1.0f
        }

        val w = makeEven((screenW * scale).toInt()).coerceAtLeast(if (isLandscape) 640 else 360)
        val h = makeEven((screenH * scale).toInt()).coerceAtLeast(if (isLandscape) 360 else 640)
        return Triple(w, h, dm.densityDpi.coerceAtLeast(160))
    }

    private fun computeBitrate(w: Int, h: Int, fps: Int, quality: String): Int {
        val pixels = w.toLong() * h.toLong()
        val base = when {
            pixels >= 1920L * 1000L -> 8_000_000
            pixels >= 1280L * 700L -> 4_500_000
            else -> 2_200_000
        }
        val fpsMult = if (fps >= 55) 1.35 else if (fps <= 25) 0.8 else 1.0
        val qMult = when (quality) {
            AppSettings.QUALITY_HIGH -> 1.3
            AppSettings.QUALITY_LOW -> 0.65
            else -> 1.0
        }
        return (base * fpsMult * qMult).toInt().coerceIn(1_200_000, 14_000_000)
    }

    private fun makeEven(v: Int): Int = if (v % 2 == 0) v else v - 1

    private fun prepareOutputMuxer(): Boolean {
        return try {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            outputDisplayName = "ROCK_STUDIO_$stamp.mp4"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, outputDisplayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/${VideoGalleryRepo.FOLDER_NAME}")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                outputUri = uri
                val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: return false
                outputPfd = pfd
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val publicMovies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                val targetDir = File(publicMovies, VideoGalleryRepo.FOLDER_NAME)
                if (!targetDir.exists()) targetDir.mkdirs()
                val dir = if (targetDir.exists() && targetDir.canWrite()) {
                    targetDir
                } else {
                    VideoGalleryRepo.getLegacyOutputDir().apply { if (!exists()) mkdirs() }
                }
                val file = File(dir, outputDisplayName)
                outputLegacyFile = file
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun onTrackFormatReady(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (muxerStarted) return
            if (isVideo && videoTrackIndex == -1) {
                videoTrackIndex = m.addTrack(format)
            } else if (!isVideo && audioTrackIndex == -1) {
                audioTrackIndex = m.addTrack(format)
            }
            val ready = videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)
            if (ready) {
                try {
                    m.start()
                    muxerStarted = true
                } catch (_: Throwable) {
                    muxerStarted = false
                }
            }
        }
    }

    private fun writeSample(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return

        synchronized(muxerLock) {
            val m = muxer ?: return
            if (!muxerStarted) return
            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIdx < 0) return

            val nowElapsedUs = ((System.nanoTime() - recordingStartNanoTime).coerceAtLeast(0L)) / 1_000L

            val safePtsUs = if (isVideo) {
                if (lastVideoPtsUs < 0L) {
                    lastVideoPtsUs = 0L
                    0L
                } else {
                    val targetUs = if (nowElapsedUs > lastVideoPtsUs) nowElapsedUs else lastVideoPtsUs + 16_667L
                    lastVideoPtsUs = targetUs
                    targetUs
                }
            } else {
                if (lastAudioPtsUs < 0L) {
                    val initAudioUs = if (lastVideoPtsUs >= 0L) lastVideoPtsUs else 0L
                    lastAudioPtsUs = initAudioUs
                    initAudioUs
                } else {
                    val candidateUs = if (nowElapsedUs > lastAudioPtsUs) nowElapsedUs else lastAudioPtsUs + 21_333L
                    val cappedUs = if (lastVideoPtsUs >= 0L && candidateUs > lastVideoPtsUs + 250_000L) {
                        lastVideoPtsUs + 21_333L
                    } else {
                        candidateUs
                    }
                    lastAudioPtsUs = cappedUs
                    cappedUs
                }
            }

            val safeInfo = MediaCodec.BufferInfo().apply {
                set(0, info.size, safePtsUs, info.flags)
            }

            try {
                buffer.limit(info.offset + info.size)
                buffer.position(info.offset)
                m.writeSampleData(trackIdx, buffer, safeInfo)
                if (isVideo) {
                    videoFrameCount++
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun drainVideoLoop() {
        val info = MediaCodec.BufferInfo()
        val formatWaitStart = System.currentTimeMillis()
        try {
            while (isRunning.get()) {
                val enc = videoEncoder ?: break
                val outIdx = enc.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        synchronized(muxerLock) {
                            if (!muxerStarted && videoTrackIndex >= 0 && expectAudioTrack &&
                                System.currentTimeMillis() - formatWaitStart > 1500L
                            ) {
                                expectAudioTrack = false
                                try {
                                    muxer?.start()
                                    muxerStarted = true
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        onTrackFormatReady(isVideo = true, enc.outputFormat)
                    }
                    outIdx >= 0 -> {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            writeSample(isVideo = true, outBuf, info)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            val enc = videoEncoder
            if (enc != null) {
                try {
                    enc.signalEndOfInputStream()
                } catch (_: Throwable) {
                }
                var eosAttempts = 0
                while (eosAttempts < 30) {
                    val outIdx = enc.dequeueOutputBuffer(info, 10_000L)
                    if (outIdx >= 0) {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            writeSample(isVideo = true, outBuf, info)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    } else {
                        eosAttempts++
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopRecordingFlow() {
        if (isStopping.getAndSet(true)) return
        timerHandler.removeCallbacksAndMessages(null)
        isRunning.set(false)
        RecordingStateBus.update(
            RecordUiState(phase = RecordPhase.SAVING, message = "جاري حفظ الفيديو بجودة عالية...")
        )

        Thread {
            try {
                audioMixer?.stopAndJoin()
                audioMixer = null
                videoThread?.join(2500L)
                videoThread = null

                val durationMs = System.currentTimeMillis() - recordingStartMs
                val hasEnoughFrames = videoFrameCount >= 3 && durationMs >= 500L
                val savedOk = releaseMediaResources(finalizeSuccess = hasEnoughFrames)

                if (savedOk) {
                    RecordingStateBus.setIdle(
                        lastSaved = outputDisplayName,
                        message = "تم حفظ الفيديو في المعرض بنجاح ✓"
                    )
                } else {
                    RecordingStateBus.setError("التسجيل كان قصيراً جداً أو لم يكتمل — أعد المحاولة لعدة ثوانٍ")
                }
            } catch (_: Throwable) {
                releaseMediaResources(finalizeSuccess = false)
                RecordingStateBus.setError("حدث خطأ أثناء حفظ الفيديو")
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.start()
    }

    private fun failAndStop(errorAr: String) {
        timerHandler.removeCallbacksAndMessages(null)
        isRunning.set(false)
        releaseMediaResources(finalizeSuccess = false)
        RecordingStateBus.setError(errorAr)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun releaseMediaResources(finalizeSuccess: Boolean): Boolean {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            videoEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Throwable) {
        }
        videoEncoder = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        var muxerStoppedCleanly = false
        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                    muxerStoppedCleanly = true
                } catch (_: Throwable) {
                    muxerStoppedCleanly = false
                }
            }
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            muxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
        }

        try {
            outputPfd?.close()
        } catch (_: Throwable) {
        }
        outputPfd = null

        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        val shouldKeep = finalizeSuccess && muxerStoppedCleanly

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = outputUri
            if (uri != null) {
                if (shouldKeep) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    try {
                        contentResolver.update(uri, values, null, null)
                        return true
                    } catch (_: Throwable) {
                        return false
                    }
                } else {
                    try {
                        contentResolver.delete(uri, null, null)
                    } catch (_: Throwable) {
                    }
                    return false
                }
            }
            return false
        } else {
            val file = outputLegacyFile
            if (file != null) {
                if (shouldKeep && file.exists() && file.length() > 1024L) {
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(file.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                    return true
                } else {
                    try {
                        if (file.exists()) file.delete()
                    } catch (_: Throwable) {
                    }
                    return false
                }
            }
            return false
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ScreenRecordService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, RockStudioApp.CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_rock)
            .setContentTitle("ROCK STUDIO")
            .setContentText(text)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف وحفظ", stopPending)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        timerHandler.removeCallbacksAndMessages(null)
        if (isRunning.get() && !isStopping.get()) {
            stopRecordingFlow()
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.khaled.rockstudio.START_RECORD"
        const val ACTION_STOP = "com.khaled.rockstudio.STOP_RECORD"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        private const val NOTIFICATION_ID = 2027

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenRecordService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenRecordService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
         noiseGate = noiseGate,
                bitrateBps = audioBitrate,
                startNanoTime = startNanoTime,
                onFormatChanged = { fmt -> onTrackFormatReady(isVideo = false, fmt) },
                onSampleEncoded = { buf, info -> writeSample(isVideo = false, buf, info) }
            )
            expectAudioTrack = if (mixer.isActive) mixer.start() else false
            audioMixer = if (expectAudioTrack) mixer else null

            isRunning.set(true)
            videoThread = Thread(::drainVideoLoop, "RockVideoEncoder").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

            RecordingStateBus.update(
                RecordUiState(
                    phase = RecordPhase.RECORDING,
                    elapsedSec = 0,
                    message = "جاري التسجيل الآن..."
                )
            )
            updateNotification("جاري تسجيل الشاشة • اضغط للإيقاف")
            timerHandler.postDelayed(timerRunnable, 1000L)
        } catch (e: Throwable) {
            failAndStop("تعذر بدء التسجيل: ${e.message ?: "خطأ غير متوقع"}")
        }
    }

    private fun createVideoEncoder(w: Int, h: Int, fps: Int, bitrate: Int): Triple<MediaCodec, Int, Int>? {
        return try {
            val ew = makeEven(w)
            val eh = makeEven(h)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ew, eh).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            Triple(enc, ew, eh)
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeVideoSize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val screenW = dm.widthPixels.coerceAtLeast(480)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val isLandscape = screenW > screenH
        val targetShortEdge = when (AppSettings.getResolution(this)) {
            AppSettings.RES_480P -> 480
            AppSettings.RES_1080P -> 1080
            else -> 720
        }

        val currentShort = minOf(screenW, screenH)
        val scale = if (currentShort > targetShortEdge) {
            targetShortEdge.toFloat() / currentShort.toFloat()
        } else {
            1.0f
        }

        val w = makeEven((screenW * scale).toInt()).coerceAtLeast(if (isLandscape) 640 else 360)
        val h = makeEven((screenH * scale).toInt()).coerceAtLeast(if (isLandscape) 360 else 640)
        return Triple(w, h, dm.densityDpi.coerceAtLeast(160))
    }

    private fun computeBitrate(w: Int, h: Int, fps: Int, quality: String): Int {
        val pixels = w.toLong() * h.toLong()
        val base = when {
            pixels >= 1920L * 1000L -> 8_000_000
            pixels >= 1280L * 700L -> 4_500_000
            else -> 2_200_000
        }
        val fpsMult = if (fps >= 55) 1.35 else if (fps <= 25) 0.8 else 1.0
        val qMult = when (quality) {
            AppSettings.QUALITY_HIGH -> 1.3
            AppSettings.QUALITY_LOW -> 0.65
            else -> 1.0
        }
        return (base * fpsMult * qMult).toInt().coerceIn(1_200_000, 14_000_000)
    }

    private fun makeEven(v: Int): Int = if (v % 2 == 0) v else v - 1

    private fun prepareOutputMuxer(): Boolean {
        return try {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            outputDisplayName = "ROCK_STUDIO_$stamp.mp4"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, outputDisplayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/${VideoGalleryRepo.FOLDER_NAME}")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                outputUri = uri
                val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: return false
                outputPfd = pfd
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val publicMovies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                val targetDir = File(publicMovies, VideoGalleryRepo.FOLDER_NAME)
                if (!targetDir.exists()) targetDir.mkdirs()
                val dir = if (targetDir.exists() && targetDir.canWrite()) {
                    targetDir
                } else {
                    VideoGalleryRepo.getLegacyOutputDir().apply { if (!exists()) mkdirs() }
                }
                val file = File(dir, outputDisplayName)
                outputLegacyFile = file
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun onTrackFormatReady(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (muxerStarted) return
            if (isVideo && videoTrackIndex == -1) {
                videoTrackIndex = m.addTrack(format)
            } else if (!isVideo && audioTrackIndex == -1) {
                audioTrackIndex = m.addTrack(format)
            }
            val ready = videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)
            if (ready) {
                try {
                    m.start()
                    muxerStarted = true
                } catch (_: Throwable) {
                    muxerStarted = false
                }
            }
        }
    }

    private fun writeSample(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return

        synchronized(muxerLock) {
            val m = muxer ?: return
            if (!muxerStarted) return
            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIdx < 0) return

            val safePtsUs = if (isVideo) {
                val candidate = if (info.presentationTimeUs > 0L) {
                    info.presentationTimeUs
                } else {
                    ((System.nanoTime() - startNanoTime).coerceAtLeast(0L)) / 1000L
                }
                val enforced = if (candidate <= lastVideoPtsUs) lastVideoPtsUs + 16_667L else candidate
                lastVideoPtsUs = enforced
                enforced
            } else {
                val candidate = if (info.presentationTimeUs > 0L) {
                    info.presentationTimeUs
                } else {
                    ((System.nanoTime() - startNanoTime).coerceAtLeast(0L)) / 1000L
                }
                if (lastVideoPtsUs >= 0L && candidate > lastVideoPtsUs + 250_000L) return
                val enforced = if (candidate <= lastAudioPtsUs) lastAudioPtsUs + 21_333L else candidate
                lastAudioPtsUs = enforced
                enforced
            }

            val safeInfo = MediaCodec.BufferInfo().apply {
                set(info.offset, info.size, safePtsUs, info.flags)
            }

            try {
                buffer.position(safeInfo.offset)
                buffer.limit(safeInfo.offset + safeInfo.size)
                m.writeSampleData(trackIdx, buffer, safeInfo)
                if (isVideo) {
                    videoFrameCount++
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun drainVideoLoop() {
        val info = MediaCodec.BufferInfo()
        val formatWaitStart = System.currentTimeMillis()
        try {
            while (isRunning.get()) {
                val enc = videoEncoder ?: break
                val outIdx = enc.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        synchronized(muxerLock) {
                            if (!muxerStarted && videoTrackIndex >= 0 && expectAudioTrack &&
                                System.currentTimeMillis() - formatWaitStart > 1500L
                            ) {
                                expectAudioTrack = false
                                try {
                                    muxer?.start()
                                    muxerStarted = true
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        onTrackFormatReady(isVideo = true, enc.outputFormat)
                    }
                    outIdx >= 0 -> {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            writeSample(isVideo = true, outBuf, info)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            val enc = videoEncoder
            if (enc != null) {
                try {
                    enc.signalEndOfInputStream()
                } catch (_: Throwable) {
                }
                var eosAttempts = 0
                while (eosAttempts < 30) {
                    val outIdx = enc.dequeueOutputBuffer(info, 10_000L)
                    if (outIdx >= 0) {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            writeSample(isVideo = true, outBuf, info)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    } else {
                        eosAttempts++
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopRecordingFlow() {
        if (isStopping.getAndSet(true)) return
        timerHandler.removeCallbacksAndMessages(null)
        isRunning.set(false)
        RecordingStateBus.update(
            RecordUiState(phase = RecordPhase.SAVING, message = "جاري حفظ الفيديو بجودة عالية...")
        )

        Thread {
            try {
                audioMixer?.stopAndJoin()
                audioMixer = null
                videoThread?.join(2500L)
                videoThread = null

                val durationMs = System.currentTimeMillis() - recordingStartMs
                val hasEnoughFrames = videoFrameCount >= 3 && durationMs >= 500L
                val savedOk = releaseMediaResources(finalizeSuccess = hasEnoughFrames)

                if (savedOk) {
                    RecordingStateBus.setIdle(
                        lastSaved = outputDisplayName,
                        message = "تم حفظ الفيديو في المعرض بنجاح ✓"
                    )
                } else {
                    RecordingStateBus.setError("التسجيل كان قصيراً جداً أو لم يكتمل — أعد المحاولة لعدة ثوانٍ")
                }
            } catch (_: Throwable) {
                releaseMediaResources(finalizeSuccess = false)
                RecordingStateBus.setError("حدث خطأ أثناء حفظ الفيديو")
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.start()
    }

    private fun failAndStop(errorAr: String) {
        timerHandler.removeCallbacksAndMessages(null)
        isRunning.set(false)
        releaseMediaResources(finalizeSuccess = false)
        RecordingStateBus.setError(errorAr)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun releaseMediaResources(finalizeSuccess: Boolean): Boolean {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            videoEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Throwable) {
        }
        videoEncoder = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        var muxerStoppedCleanly = false
        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                    muxerStoppedCleanly = true
                } catch (_: Throwable) {
                    muxerStoppedCleanly = false
                }
            }
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            muxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
        }

        try {
            outputPfd?.close()
        } catch (_: Throwable) {
        }
        outputPfd = null

        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        val shouldKeep = finalizeSuccess && muxerStoppedCleanly

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = outputUri
            if (uri != null) {
                if (shouldKeep) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    try {
                        contentResolver.update(uri, values, null, null)
                        return true
                    } catch (_: Throwable) {
                        return false
                    }
                } else {
                    try {
                        contentResolver.delete(uri, null, null)
                    } catch (_: Throwable) {
                    }
                    return false
                }
            }
            return false
        } else {
            val file = outputLegacyFile
            if (file != null) {
                if (shouldKeep && file.exists() && file.length() > 1024L) {
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(file.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                    return true
                } else {
                    try {
                        if (file.exists()) file.delete()
                    } catch (_: Throwable) {
                    }
                    return false
                }
            }
            return false
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ScreenRecordService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, RockStudioApp.CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_rock)
            .setContentTitle("ROCK STUDIO")
            .setContentText(text)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف وحفظ", stopPending)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        timerHandler.removeCallbacksAndMessages(null)
        if (isRunning.get() && !isStopping.get()) {
            stopRecordingFlow()
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.khaled.rockstudio.START_RECORD"
        const val ACTION_STOP = "com.khaled.rockstudio.STOP_RECORD"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        private const val NOTIFICATION_ID = 2027

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenRecordService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenRecordService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
