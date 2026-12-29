package com.khaled.rockstudio.data

import android.content.Context
import android.os.Build

object AppSettings {

    private const val PREF_NAME = "rock_studio_prefs"

    const val RES_480P = "480p"
    const val RES_720P = "720p"
    const val RES_1080P = "1080p"

    const val AUDIO_BOTH = "both"
    const val AUDIO_INTERNAL = "internal"
    const val AUDIO_MIC = "mic"
    const val AUDIO_NONE = "none"

    const val QUALITY_LOW = "low"
    const val QUALITY_BALANCED = "balanced"
    const val QUALITY_HIGH = "high"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    val supportsInternalAudio: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun getResolution(ctx: Context): String =
        prefs(ctx).getString("resolution", RES_720P) ?: RES_720P

    fun setResolution(ctx: Context, value: String) {
        prefs(ctx).edit().putString("resolution", value).apply()
    }

    fun getFps(ctx: Context): Int = prefs(ctx).getInt("fps", 30)

    fun setFps(ctx: Context, value: Int) {
        prefs(ctx).edit().putInt("fps", value).apply()
    }

    fun getQuality(ctx: Context): String =
        prefs(ctx).getString("quality", QUALITY_BALANCED) ?: QUALITY_BALANCED

    fun setQuality(ctx: Context, value: String) {
        prefs(ctx).edit().putString("quality", value).apply()
    }

    fun getAudioMode(ctx: Context): String {
        val defaultMode = if (supportsInternalAudio) AUDIO_BOTH else AUDIO_MIC
        val saved = prefs(ctx).getString("audio_mode", defaultMode) ?: defaultMode
        // Safely guard Android 9 and below from choosing internal-only playback capture
        if (!supportsInternalAudio && saved == AUDIO_INTERNAL) return AUDIO_MIC
        if (!supportsInternalAudio && saved == AUDIO_BOTH) return AUDIO_MIC
        return saved
    }

    fun setAudioMode(ctx: Context, value: String) {
        val safeValue = if (!supportsInternalAudio && (value == AUDIO_INTERNAL || value == AUDIO_BOTH)) {
            AUDIO_MIC
        } else {
            value
        }
        prefs(ctx).edit().putString("audio_mode", safeValue).apply()
    }

    fun getMicGainPercent(ctx: Context): Int = prefs(ctx).getInt("mic_gain", 130)

    fun setMicGainPercent(ctx: Context, value: Int) {
        prefs(ctx).edit().putInt("mic_gain", value.coerceIn(50, 250)).apply()
    }

    fun isNoiseGateEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("noise_gate", true)

    fun setNoiseGateEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean("noise_gate", enabled).apply()
    }

    fun isFloatingButtonEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean("floating_btn", true)

    fun setFloatingButtonEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean("floating_btn", enabled).apply()
    }

    fun isCountdownEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("countdown_3s", true)

    fun setCountdownEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean("countdown_3s", enabled).apply()
    }

    fun isActivated(ctx: Context): Boolean = prefs(ctx).getBoolean("activated", false)

    fun setActivated(ctx: Context, activated: Boolean) {
        prefs(ctx).edit().putBoolean("activated", activated).apply()
    }

    fun getRecommendedTierLabel(ctx: Context): String =
        prefs(ctx).getString("tier_label", "") ?: ""

    fun setRecommendedTierLabel(ctx: Context, label: String) {
        prefs(ctx).edit().putString("tier_label", label).apply()
    }
}
