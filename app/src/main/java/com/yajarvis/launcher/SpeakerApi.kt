package com.yajarvis.launcher

import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object SpeakerApi {
    private const val TIMEOUT_MS = 2200

    /** Fast check to recognize a YaJarvis web panel during optional subnet scan or online ping. */
    fun probePanel(ip: String, port: Int): Boolean {
        return runCatching {
            val url = URL("http://$ip:$port/api/speaker/house")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 450
                readTimeout = 450
                instanceFollowRedirects = false
                requestMethod = "GET"
            }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText().take(512) }
                    .orEmpty()
            }.getOrDefault("")
            conn.disconnect()
            (code == 401 && body.contains("Нужно войти")) ||
                (code == 428 && body.contains("setup")) ||
                (code == 200 && body.contains("\"name\"") && body.contains("\"linked\""))
        }.getOrDefault(false)
    }

    /**
     * Fetches the speaker's custom name from GET /api/speaker/house using the saved WebView cookie.
     */
    fun fetchHouseName(baseUrl: String): String? {
        val cookie = CookieManager.getInstance().getCookie(baseUrl).orEmpty()
        if (cookie.isBlank()) return null
        return runCatching {
            val conn = (URL("$baseUrl/api/speaker/house").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Cookie", cookie)
            }
            val code = conn.responseCode
            if (code != 200) {
                conn.disconnect()
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONObject(text).optString("name", "").trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
