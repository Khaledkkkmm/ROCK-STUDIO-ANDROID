package com.khaled.rockstudio.security

import android.util.Base64
import com.khaled.rockstudio.BuildConfig

/**
 * Runtime decoder for XOR-obfuscated URLs, hashes, and identifiers.
 * Keeps sensitive constants out of plaintext DEX string pools.
 */
object SecurityVault {

    private val pkgBytes = byteArrayOf(
        0x32, 0x3E, 0x3C, 0x7F, 0x3A, 0x39, 0x30, 0x3D, 0x34, 0x35,
        0x7F, 0x23, 0x3E, 0x32, 0x3A, 0x22, 0x25, 0x24, 0x35, 0x38, 0x3E
    )

    private fun decodeXor(encodedBase64: String, key: Int): String {
        if (encodedBase64.isBlank()) return ""
        return try {
            val raw = Base64.decode(encodedBase64, Base64.DEFAULT)
            val out = ByteArray(raw.size) { i ->
                (raw[i].toInt() xor ((key + i * 7) and 0xFF)).toByte()
            }
            String(out, Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    fun getUpdateUrl(): String = decodeXor(BuildConfig.OBF_UPDATE_URL, 0x3D)

    fun getExpectedCertSha256(): String = decodeXor(BuildConfig.OBF_CERT_HASH, 0x5A)

    fun getExpectedPackageName(): String {
        val out = ByteArray(pkgBytes.size) { i -> (pkgBytes[i].toInt() xor 0x51).toByte() }
        return String(out, Charsets.UTF_8)
    }
}
