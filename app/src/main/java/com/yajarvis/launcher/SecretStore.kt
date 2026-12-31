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

    var notifyCoreUpdates: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_CORE, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_CORE, value).apply()

    var notifyPluginUpdates: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_PLUGINS, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_PLUGINS, value).apply()

    var skippedAppVersion: String
        get() = prefs.getString(KEY_SKIPPED_APP_VERSION, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SKIPPED_APP_VERSION, value.trim()).apply()

    var mediaNotificationEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEDIA_NOTIFICATION, true)
        set(value) = prefs.edit().putBoolean(KEY_MEDIA_NOTIFICATION, value).apply()

    var syncAllVolumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ALL_VOLUME, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_ALL_VOLUME, value).apply()

    var hardwareVolumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_HARDWARE_VOLUME, true)
        set(value) = prefs.edit().putBoolean(KEY_HARDWARE_VOLUME, value).apply()

    var lastShareSpeakerId: String
        get() = prefs.getString(KEY_LAST_SHARE_SPEAKER, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_SHARE_SPEAKER, value.trim()).apply()

    var bridgeEnabled: Boolean
        get() = prefs.getBoolean(KEY_BRIDGE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BRIDGE_ENABLED, value).apply()

    var bridgeHost: String
        get() = prefs.getString(KEY_BRIDGE_HOST, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_BRIDGE_HOST, value.trim()).apply()

    var bridgePort: Int
        get() = prefs.getInt(KEY_BRIDGE_PORT, 8095).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_BRIDGE_PORT, value.coerceIn(1024, 65535)).apply()

    var bridgeToken: String
        get() = prefs.getString(KEY_BRIDGE_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_BRIDGE_TOKEN, value.trim()).apply()

    var bridgeReplyTarget: String
        get() = prefs.getString(KEY_BRIDGE_REPLY_TARGET, "self").orEmpty().ifBlank { "self" }
        set(value) = prefs.edit().putString(KEY_BRIDGE_REPLY_TARGET, value.trim().ifBlank { "self" }).apply()

    var bridgeSpeakerEnabled: Boolean
        get() = prefs.getBoolean(KEY_BRIDGE_SPEAKER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_BRIDGE_SPEAKER_ENABLED, value).apply()

    var bridgeMutePhoneOnStream: Boolean
        get() = prefs.getBoolean(KEY_BRIDGE_MUTE_PHONE_ON_STREAM, true)
        set(value) = prefs.edit().putBoolean(KEY_BRIDGE_MUTE_PHONE_ON_STREAM, value).apply()

    var bridgeAecEnabled: Boolean
        get() = prefs.getBoolean(KEY_BRIDGE_AEC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_BRIDGE_AEC_ENABLED, value).apply()

    var bridgeMediaControlsEnabled: Boolean
        get() = prefs.getBoolean(KEY_BRIDGE_MEDIA_CONTROLS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_BRIDGE_MEDIA_CONTROLS_ENABLED, value).apply()

    var bridgeNodeName: String
        get() = prefs.getString(KEY_BRIDGE_NODE_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_BRIDGE_NODE_NAME, value.trim()).apply()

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
        private const val KEY_NOTIFY_CORE = "notify_core_updates"
        private const val KEY_NOTIFY_PLUGINS = "notify_plugin_updates"
        private const val KEY_SKIPPED_APP_VERSION = "skipped_app_version"
        private const val KEY_MEDIA_NOTIFICATION = "media_notification_enabled"
        private const val KEY_SYNC_ALL_VOLUME = "sync_all_volume_enabled"
        private const val KEY_HARDWARE_VOLUME = "hardware_volume_enabled"
        private const val KEY_LAST_SHARE_SPEAKER = "last_share_speaker_id"
        private const val KEY_BRIDGE_ENABLED = "bridge_enabled"
        private const val KEY_BRIDGE_HOST = "bridge_host"
        private const val KEY_BRIDGE_PORT = "bridge_port"
        private const val KEY_BRIDGE_TOKEN = "bridge_token"
        private const val KEY_BRIDGE_REPLY_TARGET = "bridge_reply_target"
        private const val KEY_BRIDGE_SPEAKER_ENABLED = "bridge_speaker_enabled"
        private const val KEY_BRIDGE_MUTE_PHONE_ON_STREAM = "bridge_mute_phone_on_stream"
        private const val KEY_BRIDGE_AEC_ENABLED = "bridge_aec_enabled"
        private const val KEY_BRIDGE_MEDIA_CONTROLS_ENABLED = "bridge_media_controls_enabled"
        private const val KEY_BRIDGE_NODE_NAME = "bridge_node_name"
        private const val KEY_SAVED_SPEAKERS = "saved_speakers"
    }
}
