package com.khaled.rockstudio.record

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Isolated Android 10+ (API 29) internal game audio capture helper.
 * Kept in its own @RequiresApi class so Android 9 (API 28) devices like Huawei Y6s
 * never trigger VerifyError or NoClassDefFoundError when loading the recording service.
 */
@RequiresApi(Build.VERSION_CODES.Q)
object InternalAudioCapture {

    @SuppressLint("MissingPermission")
    fun createAudioRecord(
        mediaProjection: MediaProjection,
        sampleRate: Int,
        bufferSizeBytes: Int
    ): AudioRecord? {
        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSizeBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state == AudioRecord.STATE_INITIALIZED) {
                record
            } else {
                record.release()
                null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
