package com.khaled.rockstudio.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.khaled.rockstudio.BuildConfig
import java.io.File
import java.security.MessageDigest

data class SecurityReport(
    val signatureValid: Boolean,
    val packageValid: Boolean,
    val debuggerDetected: Boolean,
    val hookSuspected: Boolean,
    val rootSuspected: Boolean,
    val currentCertSha256: String,
    val statusSummaryAr: String
) {
    val isTampered: Boolean
        get() = !signatureValid || !packageValid || (debuggerDetected && !BuildConfig.DEBUG)
}

object SecurityGuard {

    fun verify(context: Context): SecurityReport {
        val liveCert = readSigningCertSha256(context)
        val expectedCert = SecurityVault.getExpectedCertSha256().replace(":", "").uppercase()

        // Signature check strictly enforced in signed release builds
        val signatureValid = if (BuildConfig.DEBUG || expectedCert.isBlank()) {
            true
        } else {
            liveCert.isNotBlank() && constantTimeEquals(liveCert, expectedCert)
        }

        val expectedPkg = SecurityVault.getExpectedPackageName()
        val packageValid = if (BuildConfig.DEBUG) {
            context.packageName.startsWith(expectedPkg)
        } else {
            context.packageName == expectedPkg
        }

        val isDebuggableFlag = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val debuggerDetected = !BuildConfig.DEBUG && (Debug.isDebuggerConnected() || Debug.waitingForDebugger() || isDebuggableFlag)

        val hookSuspected = detectHookingArtifacts()
        val rootSuspected = detectRootIndicators()

        val summary = when {
            !signatureValid -> "تحذير: توقيع التطبيق غير مطابق للنسخة الأصلية"
            !packageValid -> "تحذير: تم تعديل معرّف الحزمة"
            debuggerDetected -> "تحذير: تم اكتشاف محاولة فحص أو تنقيح غير مصرح بها"
            hookSuspected -> "تم تفعيل الحماية — بيئة تشغيل تتطلب انتباهاً"
            rootSuspected -> "التطبيق أصلي ومحمي (الجهاز بصلاحيات Root)"
            else -> "توقيع التطبيق أصلي ومحمي بالكامل ✓"
        }

        return SecurityReport(
            signatureValid = signatureValid,
            packageValid = packageValid,
            debuggerDetected = debuggerDetected,
            hookSuspected = hookSuspected,
            rootSuspected = rootSuspected,
            currentCertSha256 = liveCert,
            statusSummaryAr = summary
        )
    }

    @Suppress("DEPRECATION")
    private fun readSigningCertSha256(context: Context): String {
        return try {
            val pm = context.packageManager
            val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pkgInfo = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                val signingInfo = pkgInfo.signingInfo
                if (signingInfo != null) {
                    val sigs = if (signingInfo.hasMultipleSigners()) {
                        signingInfo.apkContentsSigners
                    } else {
                        signingInfo.signingCertificateHistory
                    }
                    sigs?.firstOrNull()?.toByteArray()
                } else {
                    null
                }
            } else {
                val pkgInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                pkgInfo.signatures?.firstOrNull()?.toByteArray()
            }

            if (certBytes == null) return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
            digest.joinToString("") { "%02X".format(it) }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    private fun detectHookingArtifacts(): Boolean {
        // Check stack trace for common Xposed/Frida hooks
        return try {
            val maps = File("/proc/self/maps")
            if (maps.exists() && maps.canRead()) {
                val suspicious = listOf("frida", "xposed", "substrate", "lsposed")
                maps.useLines { lines ->
                    lines.any { line ->
                        val lower = line.lowercase()
                        suspicious.any { lower.contains(it) }
                    }
                }
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun detectRootIndicators(): Boolean {
        val paths = listOf(
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su"
        )
        return try {
            paths.any { File(it).exists() } ||
                (Build.TAGS != null && Build.TAGS.contains("test-keys"))
        } catch (_: Throwable) {
            false
        }
    }
}
