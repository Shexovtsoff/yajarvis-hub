package com.yajarvis.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("yajarvis_launcher", Context.MODE_PRIVATE)

    var subnetScanEnabled: Boolean
        get() = prefs.getBoolean(KEY_SUBNET_SCAN, false)
        set(value) = prefs.edit().putBoolean(KEY_SUBNET_SCAN, value).apply()

    var hasScannedOnce: Boolean
        get() = prefs.getBoolean(KEY_HAS_SCANNED_ONCE, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SCANNED_ONCE, value).apply()

    /** Status polling interval in seconds (0 = disabled, default = 5s). */
    var pollIntervalSec: Int
        get() = prefs.getInt(KEY_POLL_INTERVAL_SEC, 5).coerceIn(0, 60)
        set(value) = prefs.edit().putInt(KEY_POLL_INTERVAL_SEC, value.coerceIn(0, 60)).apply()

    fun getAlias(ipPort: String): String = prefs.getString("alias_$ipPort", "").orEmpty()

    fun setAlias(ipPort: String, alias: String) {
        val clean = alias.trim()
        val ed = prefs.edit()
        if (clean.isEmpty()) ed.remove("alias_$ipPort") else ed.putString("alias_$ipPort", clean)
        ed.apply()
    }

    fun getCachedHouseName(ipPort: String): String = prefs.getString("house_$ipPort", "").orEmpty()

    fun setCachedHouseName(ipPort: String, name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        prefs.edit().putString("house_$ipPort", clean).apply()
    }

    fun loadSavedSpeakers(): List<SpeakerItem> {
        val raw = prefs.getString(KEY_SAVED_SPEAKERS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                val ip = o.optString("ip", "").trim()
                val port = o.optInt("port", 8080)
                if (ip.isEmpty()) return@mapNotNull null
                val id = o.optString("id", "$ip:$port")
                SpeakerItem(
                    id = id,
                    ip = ip,
                    port = port,
                    mdnsName = o.optString("mdnsName", ""),
                    hostLabel = o.optString("hostLabel", ""),
                    model = o.optString("model", ""),
                    version = o.optString("version", ""),
                    houseName = getCachedHouseName(id).ifBlank { o.optString("houseName", "") },
                    alias = getAlias(id),
                    online = false,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveSpeakers(items: List<SpeakerItem>) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("ip", it.ip)
                    .put("port", it.port)
                    .put("mdnsName", it.mdnsName)
                    .put("hostLabel", it.hostLabel)
                    .put("model", it.model)
                    .put("version", it.version)
                    .put("houseName", it.houseName)
            )
        }
        prefs.edit().putString(KEY_SAVED_SPEAKERS, arr.toString()).apply()
    }

    fun removeSpeaker(id: String) {
        val remaining = loadSavedSpeakers().filterNot { it.id == id }
        saveSpeakers(remaining)
        prefs.edit().remove("alias_$id").remove("house_$id").apply()
    }

    companion object {
        private const val KEY_SUBNET_SCAN = "subnet_scan"
        private const val KEY_HAS_SCANNED_ONCE = "has_scanned_once"
        private const val KEY_POLL_INTERVAL_SEC = "poll_interval_sec"
        private const val KEY_SAVED_SPEAKERS = "saved_speakers"
    }
}
