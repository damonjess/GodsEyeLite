package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches the current RainViewer radar frame manifest.
 * Uses the 2026 hash-based `path` entries from `radar.past` (keyless).
 */
internal class RadarRepository {

    companion object {
        private const val TAG = "RadarRepository"
        private const val TIMEOUT_MS = 10_000
        private const val MAX_FRAMES = 6
        private const val MANIFEST_URL = "https://api.rainviewer.com/public/weather-maps.json"
    }

    private val userAgent =
        "GodsEyeLite/1.0 (Android; radar layer; contact: dev@godseye-lite.app)"

    fun load(): JSONObject? {
        val body = httpGet(MANIFEST_URL) ?: return null
        return runCatching {
            val root = JSONObject(body)
            val host = root.optString("host", "https://tilecache.rainviewer.com")
                .trimEnd('/')
                .ifBlank { "https://tilecache.rainviewer.com" }
            val past = root.optJSONObject("radar")?.optJSONArray("past") ?: return null
            val frames = JSONArray()
            val start = maxOf(0, past.length() - MAX_FRAMES)
            for (i in start until past.length()) {
                val item = past.optJSONObject(i) ?: continue
                val time = item.optLong("time", 0L)
                val path = item.optString("path", "").trim()
                if (time <= 0L || path.isBlank()) continue
                frames.put(JSONObject().put("t", time).put("p", path))
            }
            if (frames.length() == 0) null
            else JSONObject().put("host", host).put("frames", frames)
        }.onFailure {
            android.util.Log.w(TAG, "parse failed: ${it.message}")
        }.getOrNull()
    }

    private fun httpGet(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } catch (error: Exception) {
            android.util.Log.w(TAG, "GET failed: ${error.message}")
            null
        } finally {
            connection.disconnect()
        }
    }
}
