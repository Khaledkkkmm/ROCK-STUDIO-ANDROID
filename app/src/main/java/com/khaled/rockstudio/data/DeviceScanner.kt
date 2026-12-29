package com.khaled.rockstudio.data

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import com.khaled.rockstudio.security.SecurityGuard

data class DeviceScanResult(
    val deviceName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val cpuAbi: String,
    val totalRamGb: Double,
    val freeRamGb: Double,
    val freeStorageGb: Double,
    val hasHardwareH264: Boolean,
    val supportsInternalAudio: Boolean,
    val overlayGranted: Boolean,
    val securitySummary: String,
    val securityOk: Boolean,
    val score: Int,
    val tierLabel: String,
    val recommendedRes: String,
    val recommendedFps: Int,
    val recommendedQuality: String,
    val recommendedAudio: String
)

object DeviceScanner {

    fun scan(context: Context): DeviceScanResult {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val freeRamGb = memInfo.availMem / (1024.0 * 1024.0 * 1024.0)

        val freeStorageGb = try {
            val dir = Environment.getExternalStorageDirectory()
            val stat = StatFs(dir.path)
            stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
        } catch (_: Throwable) {
            8.0
        }

        val hasHwH264 = try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
            }
        } catch (_: Throwable) {
            true
        }

        val supportsInternal = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val overlayGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }

        val sec = SecurityGuard.verify(context)

        // Smart tuning for weak (e.g., Huawei Y6s Android 9, 3GB RAM), mid, and flagship phones
        val recRes: String
        val recFps: Int
        val recQuality: String
        val tierLabel: String

        when {
            totalRamGb >= 5.5 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                recRes = AppSettings.RES_1080P
                recFps = 60
                recQuality = AppSettings.QUALITY_HIGH
                tierLabel = "أداء فائق للألعاب (High Gaming 60fps)"
            }
            totalRamGb >= 3.5 -> {
                recRes = AppSettings.RES_720P
                recFps = 30
                recQuality = AppSettings.QUALITY_BALANCED
                tierLabel = "أداء متوازن وسلس (Smooth 720p)"
            }
            else -> {
                recRes = AppSettings.RES_480P
                recFps = 24
                recQuality = AppSettings.QUALITY_LOW
                tierLabel = "وضع الأجهزة الضعيفة (Zero-Lag Eco)"
            }
        }

        val recAudio = if (supportsInternal) AppSettings.AUDIO_BOTH else AppSettings.AUDIO_MIC

        var score = 55
        if (hasHwH264) score += 15
        if (supportsInternal) score += 10
        if (freeStorageGb >= 1.0) score += 10
        if (sec.signatureValid && sec.packageValid) score += 5
        if (overlayGranted) score += 5
        score = score.coerceIn(0, 100)

        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val deviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()

        return DeviceScanResult(
            deviceName = deviceName,
            androidVersion = Build.VERSION.RELEASE ?: "?",
            apiLevel = Build.VERSION.SDK_INT,
            cpuAbi = abi,
            totalRamGb = totalRamGb,
            freeRamGb = freeRamGb,
            freeStorageGb = freeStorageGb,
            hasHardwareH264 = hasHwH264,
            supportsInternalAudio = supportsInternal,
            overlayGranted = overlayGranted,
            securitySummary = sec.statusSummaryAr,
            securityOk = !sec.isTampered,
            score = score,
            tierLabel = tierLabel,
            recommendedRes = recRes,
            recommendedFps = recFps,
            recommendedQuality = recQuality,
            recommendedAudio = recAudio
        )
    }
}
