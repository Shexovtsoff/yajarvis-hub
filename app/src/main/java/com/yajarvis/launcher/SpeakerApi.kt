package com.yajarvis.launcher

import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object SpeakerApi {
    private const val TIMEOUT_MS = 2200

    /** Fast unauthenticated check to recognize a YaJarvis web panel during optional subnet scan. */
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
            // YaJarvis responds 401 {"error":"Нужно войти"}, 428 {"setup":true,...}, or 200 {"name":...}
            (code == 401 && body.contains("Нужно войти")) ||
                (code == 428 && body.contains("setup")) ||
                (code == 200 && body.contains("\"name\"") && body.contains("\"linked\""))
        }.getOrDefault(false)
    }

    /**
     * Fetches the speaker's custom name from GET /api/speaker/house.
     * Reuses WebView CookieManager session first; falls back to POST /api/login if password is provided.
     */
    fun fetchHouseName(baseUrl: String, sharedPassword: String): String? {
        val cm = CookieManager.getInstance()
        val existingCookie = cm.getCookie(baseUrl).orEmpty()
        getHouseNameWithCookie(baseUrl, existingCookie)?.let { return it }

        if (sharedPassword.isBlank()) return null
        val newCookie = login(baseUrl, sharedPassword) ?: return null
        cm.setCookie(baseUrl, newCookie)
        cm.flush()
        return getHouseNameWithCookie(baseUrl, cm.getCookie(baseUrl).orEmpty())
    }

    private fun getHouseNameWithCookie(baseUrl: String, cookie: String): String? {
        return runCatching {
            val conn = (URL("$baseUrl/api/speaker/house").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
            }
            val code = conn.responseCode
            if (code != 200) {
                conn.disconnect()
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val name = JSONObject(text).optString("name", "").trim()
            name.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun login(baseUrl: String, password: String): String? {
        return runCatching {
            val payload = JSONObject().put("password", password).toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("$baseUrl/api/login").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val setCookies = conn.headerFields.entries
                .firstOrNull { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                ?.value
                .orEmpty()
            conn.disconnect()
            if (code !in 200..299) return null
            setCookies.firstOrNull { it.contains("jarvis_session=") }
        }.getOrNull()
    }
}
