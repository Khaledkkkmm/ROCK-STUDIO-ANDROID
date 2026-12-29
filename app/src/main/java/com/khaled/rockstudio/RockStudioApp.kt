package com.khaled.rockstudio

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class RockStudioApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val recordChannel = NotificationChannel(
                CHANNEL_RECORDING,
                "تسجيل الشاشة — ROCK STUDIO",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار مستمر أثناء تسجيل الشاشة والألعاب"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val overlayChannel = NotificationChannel(
                CHANNEL_OVERLAY,
                "الزر العائم — ROCK STUDIO",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "إشعار تشغيل زر التحكم العائم فوق الألعاب"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(recordChannel)
            manager.createNotificationChannel(overlayChannel)
        }
    }

    companion object {
        const val CHANNEL_RECORDING = "rock_studio_recording"
        const val CHANNEL_OVERLAY = "rock_studio_overlay"
    }
}
