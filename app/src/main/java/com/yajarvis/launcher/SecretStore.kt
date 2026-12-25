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

    /** Status polling interval in seconds while app is open (0 = disabled, default = 5s). */
    var pollIntervalSec: Int
        get() = prefs.getInt(KEY_POLL_INTERVAL_SEC, 5).coerceIn(0, 60)
        set(value) = prefs.edit().putInt(KEY_POLL_INTERVAL_SEC, value.coerceIn(0, 60)).apply()

    var notifyCoreUpdates: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_CORE, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_CORE, value).apply()

    var notifyPluginUpdates: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_PLUGINS, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_PLUGINS, value).apply()

    /** Background WorkManager update check interval in minutes (WorkManager min = 15, default = 30). */
    var bgUpdateIntervalMin: Int
        get() = prefs.getInt(KEY_BG_UPDATE_MIN, 30).coerceIn(15, 180)
        set(value) = prefs.edit().putInt(KEY_BG_UPDATE_MIN, value.coerceIn(15, 180)).apply()

    var skippedAppVersion: String
        get() = prefs.getString(KEY_SKIPPED_APP_VERSION, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SKIPPED_APP_VERSION, value.trim()).apply()

    var mediaNotificationEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEDIA_NOTIFICATION, true)
        set(value) = prefs.edit().putBoolean(KEY_MEDIA_NOTIFICATION, value).apply()

    var lastShareSpeakerId: String
        get() = prefs.getString(KEY_LAST_SHARE_SPEAKER, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_SHARE_SPEAKER, value.trim()).apply()

    fun getWidgetSpeakerId(appWidgetId: Int): String =
        prefs.getString("widget_speaker_$appWidgetId", "").orEmpty()

    fun setWidgetSpeakerId(appWidgetId: Int, speakerId: String) {
        prefs.edit().putString("widget_speaker_$appWidgetId", speakerId.trim()).apply()
    }

    fun removeWidgetSpeaker(appWidgetId: Int) {
        prefs.edit().remove("widget_speaker_$appWidgetId").apply()
    }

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

    fun getLastNotified(kind: String, speakerId: String): String =
        prefs.getString("notified_${kind}_$speakerId", "").orEmpty()

    fun setLastNotified(kind: String, speakerId: String, signature: String) {
        val ed = prefs.edit()
        if (signature.isEmpty()) ed.remove("notified_${kind}_$speakerId")
        else ed.putString("notified_${kind}_$speakerId", signature)
        ed.apply()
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
                    coreUpdateVersion = o.optString("coreUpdateVersion", ""),
                    pluginUpdateCount = o.optInt("pluginUpdateCount", 0),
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
                    .put("coreUpdateVersion", it.coreUpdateVersion)
                    .put("pluginUpdateCount", it.pluginUpdateCount)
            )
        }
        prefs.edit().putString(KEY_SAVED_SPEAKERS, arr.toString()).apply()
    }

    fun removeSpeaker(id: String) {
        val remaining = loadSavedSpeakers().filterNot { it.id == id }
        saveSpeakers(remaining)
        prefs.edit()
            .remove("alias_$id")
            .remove("house_$id")
            .remove("notified_core_$id")
            .remove("notified_plugins_$id")
            .apply()
    }

    companion object {
        private const val KEY_SUBNET_SCAN = "subnet_scan"
        private const val KEY_HAS_SCANNED_ONCE = "has_scanned_once"
        private const val KEY_POLL_INTERVAL_SEC = "poll_interval_sec"
        private const val KEY_NOTIFY_CORE = "notify_core_updates"
        private const val KEY_NOTIFY_PLUGINS = "notify_plugin_updates"
        private const val KEY_BG_UPDATE_MIN = "bg_update_interval_min"
        private const val KEY_SKIPPED_APP_VERSION = "skipped_app_version"
        private const val KEY_MEDIA_NOTIFICATION = "media_notification_enabled"
        private const val KEY_LAST_SHARE_SPEAKER = "last_share_speaker_id"
        private const val KEY_SAVED_SPEAKERS = "saved_speakers"
    }
}
