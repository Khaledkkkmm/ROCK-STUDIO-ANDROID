package com.khaled.rockstudio.updater

import com.khaled.rockstudio.BuildConfig
import com.khaled.rockstudio.security.SecurityVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val displayVersion: String,
    val changelog: String,
    val downloadUrl: String,
    val mandatory: Boolean
)

object UpdateChecker {

    /**
     * Checks version.json on GitHub over HTTPS.
     * Completely offline-safe: returns null silently on any network/parsing error.
     */
    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val urlStr = SecurityVault.getUpdateUrl()
            if (!urlStr.startsWith("https://")) return@withContext null

            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Accept", "application/json")
            }

            if (conn.responseCode != HttpURLConnection.HTTP_OK) return@withContext null

            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (body.isBlank()) return@withContext null

            val json = JSONObject(body)
            val remoteCode = json.optInt("versionCode", 0)
            val remoteName = json.optString("versionName", "")
            val display = json.optString("displayVersion", "V$remoteName")
            val changelog = json.optString("changelog", "تحسينات في الأداء والاستقرار.")
            val downloadUrl = json.optString("downloadUrl", "")
            val mandatory = json.optBoolean("mandatory", false)

            if (remoteCode > BuildConfig.VERSION_CODE && downloadUrl.startsWith("https://")) {
                UpdateInfo(
                    versionCode = remoteCode,
                    versionName = remoteName,
                    displayVersion = display,
                    changelog = changelog,
                    downloadUrl = downloadUrl,
                    mandatory = mandatory
                )
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
