package com.yajarvis.launcher

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("yajarvis_launcher", Context.MODE_PRIVATE)

    var subnetScanEnabled: Boolean
        get() = prefs.getBoolean(KEY_SUBNET_SCAN, false)
        set(value) = prefs.edit().putBoolean(KEY_SUBNET_SCAN, value).apply()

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

    fun savePanelPassword(password: String) {
        val clean = password
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_PWD_CT).remove(KEY_PWD_IV).apply()
            return
        }
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ct = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString(KEY_PWD_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_PWD_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .apply()
        }
    }

    fun loadPanelPassword(): String {
        val ctB64 = prefs.getString(KEY_PWD_CT, null) ?: return ""
        val ivB64 = prefs.getString(KEY_PWD_IV, null) ?: return ""
        return runCatching {
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "yajarvis_panel_pwd_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_PWD_CT = "pwd_ct"
        private const val KEY_PWD_IV = "pwd_iv"
        private const val KEY_SUBNET_SCAN = "subnet_scan"
        private const val KEY_SAVED_SPEAKERS = "saved_speakers"
    }
}
