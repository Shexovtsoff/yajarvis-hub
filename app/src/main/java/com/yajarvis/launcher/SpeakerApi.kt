package com.yajarvis.launcher

import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class PluginUpdate(
    val id: String,
    val name: String,
    val currentVersion: String,
    val latestVersion: String,
)

data class SpeakerUpdateInfo(
    val coreUpdateVersion: String = "",
    val pluginUpdates: List<PluginUpdate> = emptyList(),
)

object SpeakerApi {
    private const val TIMEOUT_MS = 2500
    private const val CATALOG_TIMEOUT_MS = 6000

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
        val text = getJsonWithCookie(baseUrl, "/api/speaker/house", TIMEOUT_MS) ?: return null
        return runCatching {
            JSONObject(text).optString("name", "").trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Checks available core and plugin updates using the saved WebView session cookie.
     * Returns null if there is no valid session cookie or the speaker is unreachable.
     */
    fun fetchUpdates(baseUrl: String): SpeakerUpdateInfo? {
        val cookie = runCatching { CookieManager.getInstance().getCookie(baseUrl) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return null

        val coreLatest = checkCoreUpdate(baseUrl, cookie) ?: return null
        val pluginUpdates = checkPluginUpdates(baseUrl, cookie)
        return SpeakerUpdateInfo(
            coreUpdateVersion = coreLatest,
            pluginUpdates = pluginUpdates,
        )
    }

    /** Returns new core version string (or "новая" if version missing), "" if up-to-date, null if unauthenticated. */
    private fun checkCoreUpdate(baseUrl: String, cookie: String): String? {
        val updText = getJson("$baseUrl/api/update", cookie, TIMEOUT_MS)
        if (updText != null) {
            return parseCoreUpdateJson(updText)
        }
        val stateText = getJson("$baseUrl/api/state", cookie, TIMEOUT_MS) ?: return null
        return parseCoreStateJson(stateText)
    }

    internal fun parseCoreUpdateJson(raw: String): String? = runCatching {
        val obj = JSONObject(raw)
        if (obj.optBoolean("available", false)) {
            obj.optString("latest", "").trim().ifBlank { "новая" }
        } else ""
    }.getOrNull()

    internal fun parseCoreStateJson(raw: String): String? = runCatching {
        val obj = JSONObject(raw)
        if (obj.optBoolean("update_available", false)) "новая" else ""
    }.getOrNull()

    private fun checkPluginUpdates(baseUrl: String, cookie: String): List<PluginUpdate> {
        val installedText = getJson("$baseUrl/api/plugins", cookie, TIMEOUT_MS) ?: return emptyList()
        val catalogText = getJson("$baseUrl/api/plugins/catalog", cookie, CATALOG_TIMEOUT_MS) ?: return emptyList()
        return parsePluginUpdatesJson(installedText, catalogText)
    }

    internal fun parsePluginUpdatesJson(installedText: String, catalogText: String): List<PluginUpdate> {
        return runCatching {
            val installedArr = JSONObject(installedText).optJSONArray("installed") ?: return@runCatching emptyList()
            val catalogArr = JSONObject(catalogText).optJSONArray("items") ?: return@runCatching emptyList()

            val officialById = mutableMapOf<String, JSONObject>()
            val communityByRepo = mutableMapOf<String, JSONObject>()
            for (i in 0 until catalogArr.length()) {
                val item = catalogArr.optJSONObject(i) ?: continue
                if (item.optBoolean("official", false)) {
                    val id = item.optString("id", "").trim()
                    if (id.isNotEmpty()) officialById[id] = item
                } else {
                    val repo = item.optString("repo", "").trim().lowercase()
                    if (repo.isNotEmpty()) communityByRepo[repo] = item
                }
            }

            val updates = mutableListOf<PluginUpdate>()
            for (i in 0 until installedArr.length()) {
                val p = installedArr.optJSONObject(i) ?: continue
                if (p.optString("kind") == "module") continue
                val id = p.optString("id", "").trim()
                val curVer = p.optString("version", "").trim()
                val official = p.optBoolean("official", false)
                val cat = if (official) {
                    officialById[id]
                } else {
                    communityByRepo[p.optString("source", "").trim().lowercase()]
                } ?: continue
                val latest = cat.optString("version", "").trim()
                    .ifBlank { cat.optString("release_tag", "").trim() }
                if (isNewerVersion(latest, curVer)) {
                    updates += PluginUpdate(
                        id = id,
                        name = p.optString("name", "").trim().ifBlank { id },
                        currentVersion = curVer,
                        latestVersion = latest.removePrefix("v"),
                    )
                }
            }
            updates
        }.getOrDefault(emptyList())
    }

    /** Matches YaJarvis panel plHasUpdate() semver comparison. */
    internal fun isNewerVersion(candidate: String, current: String): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return false
        val maxLen = maxOf(a.nums.size, b.nums.size)
        for (i in 0 until maxLen) {
            val diff = (a.nums.getOrNull(i) ?: 0) - (b.nums.getOrNull(i) ?: 0)
            if (diff != 0) return diff > 0
        }
        if (a.pre.isEmpty() || b.pre.isEmpty()) return a.pre.isEmpty() && b.pre.isNotEmpty()
        for (i in 0 until maxOf(a.pre.size, b.pre.size)) {
            val x = a.pre.getOrNull(i)
            val y = b.pre.getOrNull(i)
            if (x == y) continue
            if (x == null || y == null) return x != null
            val nx = x.all { it.isDigit() }
            val ny = y.all { it.isDigit() }
            return if (nx != ny) ny else if (nx) x.toInt() > y.toInt() else x > y
        }
        return false
    }

    private data class ParsedVersion(val nums: List<Int>, val pre: List<String>)

    private fun parseVersion(raw: String): ParsedVersion? {
        val m = Regex("""^v?(\d+(?:\.\d+)*)(?:-([a-z\d.-]+))?(?:\+[a-z\d.-]+)?$""", RegexOption.IGNORE_CASE)
            .find(raw.trim()) ?: return null
        val nums = m.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
        val pre = m.groupValues[2].takeIf { it.isNotEmpty() }?.split('.') ?: emptyList()
        return ParsedVersion(nums, pre)
    }

    private fun getJsonWithCookie(baseUrl: String, path: String, timeoutMs: Int): String? {
        val cookie = runCatching { CookieManager.getInstance().getCookie(baseUrl) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return null
        return getJson("$baseUrl$path", cookie, timeoutMs)
    }

    private fun getJson(fullUrl: String, cookie: String, timeoutMs: Int): String? {
        return runCatching {
            val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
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
            text
        }.getOrNull()
    }
}
