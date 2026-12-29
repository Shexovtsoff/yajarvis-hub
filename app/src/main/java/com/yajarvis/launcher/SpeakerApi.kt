package com.yajarvis.launcher

import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

data class PluginUpdate(
    val id: String,
    val name: String,
    val currentVersion: String,
    val latestVersion: String,
    val source: String = "",
    val expectedVersion: String = "",
)

data class SpeakerUpdateInfo(
    val coreUpdateVersion: String = "",
    val pluginUpdates: List<PluginUpdate> = emptyList(),
)

data class SpeakerVolume(
    val percent: Int,
    val level: Int,
    val fineSteps: Boolean? = null,
)

data class SpeakerQuickStatus(
    val playing: Boolean = false,
    val paused: Boolean = false,
    val trackTitle: String = "",
    val trackAuthor: String = "",
    val musicSource: String = "",
    val timersCount: Int = 0,
    val timersRinging: Boolean = false,
    val nightMode: Boolean = false,
    val talking: Boolean = false,
    val volume: Int = -1,
)

data class LampState(
    val available: Boolean = false,
    val activeLamp: String? = null,
    val lamps: List<String> = emptyList(),
    val supportsNight: Boolean = available,
)

data class MusicSnapshot(
    val playing: Boolean = false,
    val paused: Boolean = false,
    val trackId: String = "",
    val title: String = "",
    val author: String = "",
    val artUrl: String = "",
    val fallbackArtUrl: String = "",
    val source: String = "",
    val sourceName: String = "",
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val liked: Boolean = false,
    val canLike: Boolean = false,
)

data class OutputDeviceItem(
    val id: String,
    val kind: String,
    val group: String,
    val houseId: String = "",
    val nodeId: String = "",
    val label: String,
    val sub: String = "",
    val online: Boolean = false,
    val active: Boolean = false,
    val channel: String = "",
    val model: String = "",
    val icon: String = "",
)

data class OutputsSnapshot(
    val available: Boolean,
    val hasVirtual: Boolean,
    val hasExtra: Boolean,
    val localName: String,
    val activeIds: List<String>,
    val activeLabel: String,
    val allActive: Boolean,
    val onlineCount: Int,
    val stereoSide: String,
    val stereoPartnerId: String,
    val isFollower: Boolean,
    val leadName: String,
    val syncVolume: Boolean,
    val canStereo: Boolean,
    val outputs: List<OutputDeviceItem>,
) {
    val canShowPicker: Boolean
        get() = available && onlineCount >= 2 && !isFollower

    val hasNonLocalRouting: Boolean
        get() = isFollower ||
            stereoSide == "left" ||
            stereoSide == "right" ||
            activeIds.size > 1 ||
            (activeIds.isNotEmpty() && !activeIds.contains("station"))

    val displayRouteLabel: String
        get() = if (isFollower) "Ведомая · ${leadName.ifBlank { "пара" }}" else activeLabel
}

sealed class OutputsFetchResult {
    data class Supported(val snapshot: OutputsSnapshot) : OutputsFetchResult()
    data object Unsupported : OutputsFetchResult()
    data object Unauthorized : OutputsFetchResult()
    data class Error(val message: String) : OutputsFetchResult()
}

sealed class OutputsCommandResult {
    data class Ok(val snapshot: OutputsSnapshot) : OutputsCommandResult()
    data class Error(val message: String) : OutputsCommandResult()
}

enum class ShareTargetKind {
    YOUTUBE_VIDEO,
    YOUTUBE_PLAYLIST,
    YANDEX_TRACK,
    YANDEX_ALBUM,
    YANDEX_PLAYLIST,
    GENERIC_URL,
}

data class ShareTarget(
    val kind: ShareTargetKind,
    val canonicalUrl: String,
    val itemId: String = "",
    val titleHint: String = "",
    val sourceLabel: String = "",
)

sealed class ApiActionResult {
    data class Ok(val message: String = "") : ApiActionResult()
    data class Error(val message: String) : ApiActionResult()
}

sealed class VolumeSetResult {
    data class Ok(val volume: SpeakerVolume) : VolumeSetResult()
    data object Unauthorized : VolumeSetResult()
    data object Error : VolumeSetResult()
}

object SpeakerApi {
    private const val TIMEOUT_MS = 2500
    private const val CATALOG_TIMEOUT_MS = 6000
    private const val OUTPUT_CMD_TIMEOUT_MS = 8000
    private const val CHECK_AUDIO_TIMEOUT_MS = 10_000
    private const val SHARE_TIMEOUT_MS = 15_000
    private const val UPDATE_TIMEOUT_MS = 120_000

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
     * Fetches current core version from unauthenticated GET /healthz (fast, 1.5s timeout).
     */
    fun fetchHealthVersion(baseUrl: String): String? = runCatching {
        val conn = (URL("$baseUrl/healthz").openConnection() as HttpURLConnection).apply {
            connectTimeout = 1500
            readTimeout = 1500
            requestMethod = "GET"
        }
        val code = conn.responseCode
        if (code != 200) {
            conn.disconnect()
            return@runCatching null
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        parseHealthVersionJson(text)
    }.getOrNull()

    internal fun parseHealthVersionJson(raw: String): String? = runCatching {
        optNullableString(JSONObject(raw), "version").takeIf { it.isNotEmpty() }
    }.getOrNull()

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
     * Fetches current speaker volume from GET /api/state using the saved WebView cookie.
     */
    fun fetchSpeakerVolume(baseUrl: String): SpeakerVolume? {
        val text = getJsonWithCookie(baseUrl, "/api/state", TIMEOUT_MS) ?: return null
        return parseSpeakerVolumeFromState(text)
    }

    internal fun parseSpeakerVolumeFromState(raw: String): SpeakerVolume? = runCatching {
        val root = JSONObject(raw)
        val speaker = root.optJSONObject("speaker") ?: return@runCatching null
        val standalone = root.optJSONObject("standalone")
        val fineSteps = if (standalone != null) {
            val aliceRunning = standalone.optBoolean("alice_running", true)
            val timersRinging = standalone.optBoolean("timers_ringing", false)
            !aliceRunning && !timersRinging
        } else {
            false
        }
        val pct = speaker.optInt("volume_pct", -1)
        if (pct in 0..100) {
            return@runCatching SpeakerVolume(pct, ((pct + 5) / 10).coerceIn(0, 10), fineSteps)
        }
        val vol = speaker.optInt("volume", -1)
        if (vol in 0..10) {
            SpeakerVolume(vol * 10, vol, fineSteps)
        } else {
            null
        }
    }.getOrNull()

    /**
     * Sets speaker volume via POST /api/speaker/volume with required X-Jarvis: 1 header and WebView cookie.
     */
    fun setSpeakerVolume(baseUrl: String, percent: Int, button: Boolean = true): VolumeSetResult {
        val cookie = runCatching { CookieManager.getInstance().getCookie(baseUrl) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return VolumeSetResult.Unauthorized
        val clamped = percent.coerceIn(0, 100)
        return runCatching {
            val payload = JSONObject()
                .put("percent", clamped)
                .put("button", button)
                .toString()
                .toByteArray(Charsets.UTF_8)
            val conn = (URL("$baseUrl/api/speaker/volume").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Cookie", cookie)
                setRequestProperty("X-Jarvis", "1")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(payload.size)
            }
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
            }.getOrDefault("")
            conn.disconnect()
            when (code) {
                401, 428 -> VolumeSetResult.Unauthorized
                200 -> {
                    val parsed = parseSpeakerVolumeResponse(body)
                        ?: SpeakerVolume(clamped, ((clamped + 5) / 10).coerceIn(0, 10))
                    VolumeSetResult.Ok(parsed)
                }
                else -> VolumeSetResult.Error
            }
        }.getOrDefault(VolumeSetResult.Error)
    }

    /**
     * Sets volume on primaryBaseUrl and, when syncAll is enabled, mirrors the same percentage
     * to every other saved speaker regardless of stereo pair membership (best-effort).
     */
    fun setVolumeWithOptionalSync(
        primaryBaseUrl: String,
        percent: Int,
        syncAll: Boolean,
        allSpeakers: List<SpeakerItem>,
        button: Boolean = true,
    ): VolumeSetResult {
        val primaryResult = setSpeakerVolume(primaryBaseUrl, percent, button)
        if (syncAll) {
            val targetPct = if (primaryResult is VolumeSetResult.Ok) primaryResult.volume.percent else percent
            for (sp in allSpeakers) {
                if (sp.baseUrl != primaryBaseUrl) {
                    setSpeakerVolume(sp.baseUrl, targetPct, button)
                }
            }
        }
        return primaryResult
    }

    internal fun parseSpeakerVolumeResponse(raw: String): SpeakerVolume? = runCatching {
        val obj = JSONObject(raw)
        val pct = obj.optInt("percent", -1)
        if (pct !in 0..100) return@runCatching null
        val vol = obj.optInt("volume", ((pct + 5) / 10).coerceIn(0, 10)).coerceIn(0, 10)
        SpeakerVolume(pct, vol)
    }.getOrNull()

    fun fetchQuickStatus(baseUrl: String): SpeakerQuickStatus? {
        val text = getJsonWithCookie(baseUrl, "/api/ha/status", TIMEOUT_MS) ?: return null
        return parseQuickStatusJson(text)
    }

    internal fun parseQuickStatusJson(raw: String): SpeakerQuickStatus? = runCatching {
        val obj = JSONObject(raw)
        val music = obj.optJSONObject("music")
        SpeakerQuickStatus(
            playing = music?.optBoolean("playing", false) == true,
            paused = music?.optBoolean("paused", false) == true,
            trackTitle = music?.optString("title", "").orEmpty().trim(),
            trackAuthor = music?.optString("author", "").orEmpty().trim(),
            musicSource = music?.optString("source", "").orEmpty().trim(),
            timersCount = obj.optInt("timers_count", 0).coerceAtLeast(0),
            timersRinging = obj.optBoolean("timers_ringing", false),
            nightMode = obj.optBoolean("night_mode", false),
            talking = obj.optBoolean("talking", false),
            volume = obj.optInt("volume", -1),
        )
    }.getOrNull()

    fun fetchLampState(baseUrl: String): LampState? {
        val text = getJsonWithCookie(baseUrl, "/api/leds/lamp", TIMEOUT_MS) ?: return null
        return parseLampStateJson(text)
    }

    internal fun parseLampStateJson(raw: String): LampState? = runCatching {
        val obj = JSONObject(raw)
        val lampRaw = if (obj.isNull("lamp")) null else obj.optString("lamp", "").trim().takeIf { it.isNotEmpty() }
        val available = obj.optBoolean("available", false)
        val hasLamps = obj.has("lamps") && !obj.isNull("lamps")
        val lamps = if (hasLamps) {
            val arr = obj.optJSONArray("lamps")
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i, "").trim()
                        if (id.isNotEmpty()) add(id)
                    }
                }
            }
        } else {
            emptyList()
        }
        LampState(
            available = available,
            activeLamp = lampRaw,
            lamps = lamps,
            supportsNight = if (hasLamps) available && lamps.contains("night") else available,
        )
    }.getOrNull()

    fun fetchMusicSnapshot(baseUrl: String): MusicSnapshot? {
        val text = getJsonWithCookie(baseUrl, "/api/music", TIMEOUT_MS) ?: return null
        return parseMusicSnapshotJson(text, baseUrl)
    }

    internal fun parseMusicSnapshotJson(raw: String, baseUrl: String): MusicSnapshot? = runCatching {
        val obj = JSONObject(raw)
        val track = obj.optJSONObject("track") ?: obj.optJSONObject("cur")
        val coverKeys = arrayOf(
            "Art", "art", "cover", "Cover", "coverUrl", "cover_url", "coverUri",
            "Thumb", "thumb", "thumbnail", "artwork", "image",
        )
        fun pickFrom(sourceObj: JSONObject?, vararg keys: String): String {
            if (sourceObj == null) return ""
            for (k in keys) {
                val v = sourceObj.optString(k, "").trim()
                if (v.isNotEmpty()) return v
            }
            return ""
        }
        val trackId = pickFrom(track, "ID", "id")
        val source = obj.optString("source", "").trim()
        val primaryRaw = pickFrom(track, *coverKeys).ifBlank { pickFrom(obj, *coverKeys) }
        val thumbRaw = pickFrom(track, "Thumb", "thumb", "thumbnail")
        val artUrl: String
        val fallbackArtUrl: String
        if (primaryRaw.isNotEmpty()) {
            artUrl = CoverArtLoader.normalizeArtUrl(primaryRaw, baseUrl)
            val normThumb = CoverArtLoader.normalizeArtUrl(thumbRaw, baseUrl)
            fallbackArtUrl = if (normThumb.isNotEmpty() && normThumb != artUrl) normThumb else ""
        } else if (trackId.isNotEmpty() && (source.isEmpty() || source.equals("youtube", ignoreCase = true))) {
            val encodedId = URLEncoder.encode(trackId, "UTF-8")
            artUrl = "https://i.ytimg.com/vi/$encodedId/maxresdefault.jpg"
            fallbackArtUrl = "https://i.ytimg.com/vi/$encodedId/mqdefault.jpg"
        } else {
            artUrl = ""
            fallbackArtUrl = ""
        }
        val rawPos = obj.optDouble("pos", 0.0)
        val posSec = if (rawPos.isFinite() && rawPos >= 0.0) rawPos else 0.0
        val topDur = obj.optDouble("dur", Double.NaN)
        val trackDur = track?.optDouble("Duration", track.optDouble("duration", Double.NaN)) ?: Double.NaN
        val durSec = when {
            topDur.isFinite() && topDur > 0.0 -> topDur
            trackDur.isFinite() && trackDur > 0.0 -> trackDur
            else -> 0.0
        }
        val isYoutube = source.isEmpty() || source.equals("youtube", ignoreCase = true)
        val likedIdsArr = obj.optJSONArray("liked_ids")
        var inLikedIds = false
        if (trackId.isNotEmpty() && likedIdsArr != null) {
            for (i in 0 until likedIdsArr.length()) {
                if (likedIdsArr.optString(i, "").trim() == trackId) {
                    inLikedIds = true
                    break
                }
            }
        }
        val liked = obj.optBoolean("liked", false) || inLikedIds
        val canLike = trackId.isNotEmpty() && (isYoutube || obj.optBoolean("can_like", false))
        MusicSnapshot(
            playing = obj.optBoolean("playing", false),
            paused = obj.optBoolean("paused", false),
            trackId = trackId,
            title = pickFrom(track, "Title", "title"),
            author = pickFrom(track, "Author", "author", "artist"),
            artUrl = artUrl,
            fallbackArtUrl = fallbackArtUrl,
            source = source,
            sourceName = obj.optString("source_name", "").trim(),
            positionSec = posSec,
            durationSec = durSec,
            liked = liked,
            canLike = canLike,
        )
    }.getOrNull()

    fun setTrackLike(baseUrl: String, snap: MusicSnapshot, liked: Boolean): ApiActionResult {
        if (snap.trackId.isBlank()) return ApiActionResult.Error("Трек не выбран")
        val isYoutube = snap.source.isEmpty() || snap.source.equals("youtube", ignoreCase = true)
        return if (isYoutube) {
            val payload = JSONObject()
                .put("id", snap.trackId)
                .put("liked", liked)
                .put("title", snap.title)
                .put("author", snap.author)
                .toString()
            simplePostResult(baseUrl, "/api/youtube/like", payload, "Не удалось обновить лайк")
        } else {
            val payload = JSONObject()
                .put("action", if (liked) "like" else "unlike")
                .put("source", snap.source)
                .put("id", snap.trackId)
                .put("title", snap.title)
                .put("author", snap.author)
                .toString()
            simplePostResult(baseUrl, "/api/music", payload, "Не удалось обновить лайк")
        }
    }

    fun sendMusicAction(baseUrl: String, action: String, sec: Double? = null): ApiActionResult {
        val payload = JSONObject().put("action", action)
        if (sec != null && sec.isFinite() && sec >= 0.0) {
            payload.put("sec", sec)
        }
        return simplePostResult(baseUrl, "/api/music", payload.toString(), "Не удалось управлять музыкой")
    }

    private fun optNullableString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()

    internal fun parseOutputsSnapshotJson(raw: String): OutputsSnapshot? = runCatching {
        val obj = JSONObject(raw)
        if (!obj.has("available") || !obj.has("outputs")) return@runCatching null
        val outputsArr = obj.optJSONArray("outputs") ?: return@runCatching null
        val parsedOutputs = mutableListOf<OutputDeviceItem>()
        for (i in 0 until outputsArr.length()) {
            val o = outputsArr.optJSONObject(i) ?: continue
            val id = optNullableString(o, "id")
            if (id.isEmpty()) continue
            val kind = optNullableString(o, "kind")
            val group = optNullableString(o, "group").ifBlank {
                if (kind == "node") "virtual" else "physical"
            }
            val online = o.optBoolean("online", false)
            // Defense in depth: never expose offline virtual speakers in the picker.
            if ((group == "virtual" || kind == "node") && !online) continue
            parsedOutputs += OutputDeviceItem(
                id = id,
                kind = kind,
                group = group,
                houseId = optNullableString(o, "house_id"),
                nodeId = optNullableString(o, "node_id"),
                label = optNullableString(o, "label").ifBlank { id },
                sub = optNullableString(o, "sub"),
                online = online,
                active = o.optBoolean("active", false),
                channel = optNullableString(o, "channel"),
                model = optNullableString(o, "model"),
                icon = optNullableString(o, "icon"),
            )
        }
        val activeIdsArr = obj.optJSONArray("active_ids")
        val activeIds = mutableListOf<String>()
        if (activeIdsArr != null) {
            for (i in 0 until activeIdsArr.length()) {
                val item = activeIdsArr.optString(i, "").trim()
                if (item.isNotEmpty() && item != "null") activeIds += item
            }
        }
        val localName = optNullableString(obj, "local_name").ifBlank { "Колонка" }
        val activeLabel = optNullableString(obj, "active_label").ifBlank { localName }
        val stereoSide = optNullableString(obj, "stereo_side").ifBlank { "off" }
        val stereoPartnerId = optNullableString(obj, "stereo_partner_id")
        val isFollower = obj.optBoolean("is_follower", false)
        val leadName = optNullableString(obj, "lead_name")
        val syncVolume = obj.optBoolean("sync_volume", false)
        val onlineCount = parsedOutputs.count { it.online }
        val canStereo = if (obj.has("can_stereo")) {
            obj.optBoolean("can_stereo", false)
        } else {
            !isFollower && parsedOutputs.any { it.kind == "house" && it.online }
        }
        val hasVirtual = parsedOutputs.any { it.group == "virtual" }
        OutputsSnapshot(
            available = obj.optBoolean("available", false),
            hasVirtual = hasVirtual,
            hasExtra = obj.optBoolean("has_extra", onlineCount >= 2),
            localName = localName,
            activeIds = activeIds,
            activeLabel = activeLabel,
            allActive = obj.optBoolean("all_active", false),
            onlineCount = onlineCount,
            stereoSide = stereoSide,
            stereoPartnerId = stereoPartnerId,
            isFollower = isFollower,
            leadName = leadName,
            syncVolume = syncVolume,
            canStereo = canStereo,
            outputs = parsedOutputs,
        )
    }.getOrNull()

    fun fetchOutputsSnapshot(baseUrl: String): OutputsFetchResult {
        val cookie = runCatching { CookieManager.getInstance().getCookie(baseUrl) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return OutputsFetchResult.Unauthorized
        return try {
            val conn = (URL("$baseUrl/api/audio-bridge/outputs").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Cookie", cookie)
            }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
            }.getOrDefault("")
            conn.disconnect()
            when (code) {
                200 -> parseOutputsSnapshotJson(body)
                    ?.let { OutputsFetchResult.Supported(it) }
                    ?: OutputsFetchResult.Unsupported
                404, 405, 501 -> OutputsFetchResult.Unsupported
                401, 428 -> OutputsFetchResult.Unauthorized
                else -> OutputsFetchResult.Error("HTTP $code")
            }
        } catch (_: Throwable) {
            OutputsFetchResult.Error("Колонка недоступна")
        }
    }

    internal fun buildOutputTogglePayload(id: String): String =
        JSONObject().put("toggle", id).toString()

    internal fun buildOutputAllPayload(): String =
        JSONObject().put("target", "all").toString()

    internal fun buildOutputStereoPayload(partnerId: String, side: String): String =
        JSONObject().put(
            "stereo",
            JSONObject()
                .put("partner_id", if (side == "off") "" else partnerId)
                .put("side", side),
        ).toString()

    internal fun buildOutputSyncVolumePayload(enabled: Boolean): String =
        JSONObject().put("sync_volume", enabled).toString()

    internal fun buildOutputLeaveFollowerPayload(): String =
        JSONObject().put("leave_follower", true).toString()

    internal fun buildOutputOrderPayload(order: List<String>): String =
        JSONObject().put("order", org.json.JSONArray(order)).toString()

    fun sendOutputCommand(baseUrl: String, payloadJson: String): OutputsCommandResult {
        val resp = postJsonWithCookie(baseUrl, "/api/audio-bridge/output", payloadJson, OUTPUT_CMD_TIMEOUT_MS)
            ?: return OutputsCommandResult.Error("Нет сессии входа или колонка недоступна")
        val (code, body) = resp
        return when {
            code in 200..299 -> parseOutputsSnapshotJson(body)
                ?.let { OutputsCommandResult.Ok(it) }
                ?: OutputsCommandResult.Error("Некорректный ответ колонки")
            code == 401 || code == 428 -> OutputsCommandResult.Error("Войдите в веб-панель колонки")
            else -> OutputsCommandResult.Error(extractServerError(body, "Не удалось переключить устройство (HTTP $code)"))
        }
    }

    fun checkStereoChannels(baseUrl: String, partnerId: String): ApiActionResult {
        val payload = JSONObject()
            .put("op", "check_audio")
            .put("id", partnerId)
            .toString()
        val resp = postJsonWithCookie(baseUrl, "/api/speaker/house", payload, CHECK_AUDIO_TIMEOUT_MS)
            ?: return ApiActionResult.Error("Нет сессии входа или колонка недоступна")
        val (code, body) = resp
        return when {
            code in 200..299 -> {
                val answer = runCatching { optNullableString(JSONObject(body), "answer") }.getOrDefault("")
                ApiActionResult.Ok(answer.ifBlank { "Проверка каналов выполнена" })
            }
            code == 401 || code == 428 -> ApiActionResult.Error("Войдите в веб-панель колонки")
            else -> ApiActionResult.Error(extractServerError(body, "Не удалось проверить каналы (HTTP $code)"))
        }
    }

    internal fun parseShareText(rawText: String, subjectHint: String = ""): ShareTarget? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        val urlMatch = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE).find(trimmed)
        val rawUrl = urlMatch?.value?.trimEnd('.', ',', ';', ')', ']', '>', '!', '?')
            ?: run {
                val bareHost = Regex(
                    """(?:youtu\.be|youtube\.com|music\.youtube\.com|music\.yandex\.[a-z.]+)/[^\s<>"']+""",
                    RegexOption.IGNORE_CASE,
                ).find(trimmed)?.value?.trimEnd('.', ',', ';', ')', ']')
                if (bareHost != null) "https://$bareHost" else return null
            }
        val parsedUri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        val scheme = parsedUri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return null
        val host = parsedUri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return null

        val extractedHint = subjectHint.trim().ifBlank {
            urlMatch?.let { m ->
                trimmed.removeRange(m.range).replace(Regex("""\s+"""), " ").trim(' ', '-', '—', '|', ':', '\n', '\r')
            }.orEmpty().take(120)
        }

        val rawPath = parsedUri.path.orEmpty()
        val segs = rawPath.split('/').filter { it.isNotBlank() }
        fun queryParam(name: String): String? {
            val q = parsedUri.rawQuery ?: return null
            for (pair in q.split('&')) {
                val idx = pair.indexOf('=')
                val k = if (idx >= 0) pair.substring(0, idx) else pair
                if (k == name) {
                    val v = if (idx >= 0) pair.substring(idx + 1) else ""
                    return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                }
            }
            return null
        }

        if (host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")) {
            val isMusic = host == "music.youtube.com"
            val labelPrefix = if (isMusic) "YouTube Music" else "YouTube"
            if (host == "youtu.be") {
                val id = segs.firstOrNull().orEmpty()
                if (isValidYtId(id)) {
                    return ShareTarget(
                        kind = ShareTargetKind.YOUTUBE_VIDEO,
                        canonicalUrl = "https://www.youtube.com/watch?v=$id",
                        itemId = id,
                        titleHint = extractedHint,
                        sourceLabel = "$labelPrefix · трек / видео",
                    )
                }
            }
            val path = rawPath.trim('/')
            val vid = when {
                path == "watch" -> queryParam("v")?.takeIf { isValidYtId(it) }
                segs.size >= 2 && segs[0] in setOf("shorts", "live", "embed") && isValidYtId(segs[1]) -> segs[1]
                else -> null
            }
            if (vid != null) {
                val prefix = if (isMusic) "https://music.youtube.com/watch?v=" else "https://www.youtube.com/watch?v="
                return ShareTarget(
                    kind = ShareTargetKind.YOUTUBE_VIDEO,
                    canonicalUrl = "$prefix$vid",
                    itemId = vid,
                    titleHint = extractedHint,
                    sourceLabel = "$labelPrefix · трек / видео",
                )
            }
            if (path == "playlist" || path == "watch") {
                val pid = queryParam("list")?.takeIf { isValidYtPlaylistId(it) }
                if (pid != null) {
                    val prefix = if (isMusic) "https://music.youtube.com/playlist?list=" else "https://www.youtube.com/playlist?list="
                    return ShareTarget(
                        kind = ShareTargetKind.YOUTUBE_PLAYLIST,
                        canonicalUrl = "$prefix$pid",
                        itemId = pid,
                        titleHint = extractedHint,
                        sourceLabel = "$labelPrefix · плейлист",
                    )
                }
            }
            return ShareTarget(
                kind = ShareTargetKind.GENERIC_URL,
                canonicalUrl = rawUrl,
                titleHint = extractedHint,
                sourceLabel = labelPrefix,
            )
        }

        if (host.startsWith("music.yandex.") && host.length > "music.yandex.".length) {
            return when {
                segs.size >= 4 && segs[0] == "album" && segs[2] == "track" &&
                    segs[1].all(Char::isDigit) && segs[3].all(Char::isDigit) -> {
                    ShareTarget(
                        kind = ShareTargetKind.YANDEX_TRACK,
                        canonicalUrl = "https://music.yandex.ru/album/${segs[1]}/track/${segs[3]}",
                        itemId = segs[3],
                        titleHint = extractedHint,
                        sourceLabel = "Яндекс Музыка · трек",
                    )
                }
                segs.size >= 2 && segs[0] == "track" && segs[1].all(Char::isDigit) -> {
                    ShareTarget(
                        kind = ShareTargetKind.YANDEX_TRACK,
                        canonicalUrl = "https://music.yandex.ru/track/${segs[1]}",
                        itemId = segs[1],
                        titleHint = extractedHint,
                        sourceLabel = "Яндекс Музыка · трек",
                    )
                }
                segs.size >= 2 && segs[0] == "album" && segs[1].all(Char::isDigit) -> {
                    ShareTarget(
                        kind = ShareTargetKind.YANDEX_ALBUM,
                        canonicalUrl = "https://music.yandex.ru/album/${segs[1]}",
                        itemId = segs[1],
                        titleHint = extractedHint,
                        sourceLabel = "Яндекс Музыка · альбом",
                    )
                }
                segs.size >= 4 && segs[0] == "users" && segs[2] == "playlists" && segs[3].all(Char::isDigit) -> {
                    ShareTarget(
                        kind = ShareTargetKind.YANDEX_PLAYLIST,
                        canonicalUrl = "https://music.yandex.ru/users/${segs[1]}/playlists/${segs[3]}",
                        titleHint = extractedHint,
                        sourceLabel = "Яндекс Музыка · плейлист",
                    )
                }
                segs.size >= 2 && segs[0] == "playlists" -> {
                    ShareTarget(
                        kind = ShareTargetKind.YANDEX_PLAYLIST,
                        canonicalUrl = "https://music.yandex.ru/playlists/${segs[1]}",
                        titleHint = extractedHint,
                        sourceLabel = "Яндекс Музыка · плейлист",
                    )
                }
                else -> ShareTarget(
                    kind = ShareTargetKind.GENERIC_URL,
                    canonicalUrl = rawUrl,
                    titleHint = extractedHint,
                    sourceLabel = "Яндекс Музыка",
                )
            }
        }

        return ShareTarget(
            kind = ShareTargetKind.GENERIC_URL,
            canonicalUrl = rawUrl,
            titleHint = extractedHint,
            sourceLabel = host,
        )
    }

    private fun isValidYtId(id: String): Boolean =
        id.length == 11 &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
            !id.all(Char::isDigit)

    private fun isValidYtPlaylistId(id: String): Boolean =
        id.length in 2..128 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    internal fun buildShareMusicPayload(target: ShareTarget, enqueue: Boolean): String {
        val obj = JSONObject()
        when (target.kind) {
            ShareTargetKind.YOUTUBE_VIDEO -> {
                if (enqueue) {
                    obj.put("action", "queue")
                        .put("source", "youtube")
                        .put("id", target.itemId)
                        .put("query", target.canonicalUrl)
                        .put("title", target.titleHint)
                } else {
                    obj.put("action", "id")
                        .put("source", "youtube")
                        .put("query", target.itemId)
                        .put("title", target.titleHint)
                }
            }
            ShareTargetKind.YOUTUBE_PLAYLIST -> {
                obj.put("action", "playlist")
                    .put("source", "youtube")
                    .put("id", target.itemId)
                    .put("queue", enqueue)
            }
            ShareTargetKind.YANDEX_TRACK -> {
                if (enqueue) {
                    obj.put("action", "queue")
                        .put("source", "yandex-music")
                        .put("id", target.itemId)
                        .put("query", target.canonicalUrl)
                        .put("title", target.titleHint)
                } else {
                    obj.put("action", "id")
                        .put("source", "yandex-music")
                        .put("query", target.itemId)
                        .put("title", target.titleHint)
                }
            }
            ShareTargetKind.YANDEX_ALBUM -> {
                obj.put("action", "album")
                    .put("source", "yandex-music")
                    .put("id", target.itemId)
                    .put("queue", enqueue)
            }
            ShareTargetKind.YANDEX_PLAYLIST -> {
                obj.put("action", if (enqueue) "queue" else "play")
                    .put("source", "yandex-music")
                    .put("query", target.canonicalUrl)
            }
            ShareTargetKind.GENERIC_URL -> {
                obj.put("action", if (enqueue) "queue" else "play")
                    .put("query", target.canonicalUrl)
            }
        }
        return obj.toString()
    }

    fun playSharedTarget(baseUrl: String, target: ShareTarget, enqueue: Boolean = false): ApiActionResult {
        val payload = buildShareMusicPayload(target, enqueue)
        val resp = postJsonWithCookie(baseUrl, "/api/music", payload, SHARE_TIMEOUT_MS)
            ?: return ApiActionResult.Error("Нет сессии входа или колонка недоступна")
        val (code, body) = resp
        return when {
            code in 200..299 -> ApiActionResult.Ok()
            code == 401 || code == 428 -> ApiActionResult.Error("Войдите в веб-панель колонки")
            else -> ApiActionResult.Error(extractServerError(body, "Не удалось запустить ссылку (HTTP $code)"))
        }
    }

    fun sendStop(baseUrl: String): ApiActionResult =
        simplePostResult(baseUrl, "/api/stop", "{}", "Не удалось остановить колонку")

    fun dismissTimers(baseUrl: String): ApiActionResult =
        simplePostResult(baseUrl, "/api/timers/dismiss", "{}", "Не удалось выключить таймер")

    fun setNightMode(baseUrl: String, enabled: Boolean): ApiActionResult {
        val payload = JSONObject().put("action", "night").put("enabled", enabled).toString()
        return simplePostResult(baseUrl, "/api/ha/action", payload, "Не удалось переключить ночной режим")
    }

    fun setLamp(baseUrl: String, lamp: String): ApiActionResult {
        val payload = JSONObject().put("lamp", lamp).toString()
        return simplePostResult(baseUrl, "/api/leds/lamp", payload, "Не удалось переключить подсветку")
    }

    fun installCoreUpdate(baseUrl: String): ApiActionResult {
        val resp = postJsonWithCookie(baseUrl, "/api/update/install", "{}", UPDATE_TIMEOUT_MS)
            ?: return ApiActionResult.Error("Нет сессии входа или колонка недоступна")
        val (code, body) = resp
        return if (code in 200..299) {
            ApiActionResult.Ok("Обновление ядра запущено — колонка перезапустится")
        } else {
            ApiActionResult.Error(extractServerError(body, "Не удалось обновить ядро (HTTP $code)"))
        }
    }

    internal fun buildPluginUpdateAllPayload(updates: List<PluginUpdate>): String {
        val arr = JSONArray()
        for (p in updates) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("repo", p.source)
                    .put("expected_version", p.expectedVersion)
                    .put("update", true)
            )
        }
        return arr.toString()
    }

    internal fun parsePluginUpdateAllResponse(raw: String, updates: List<PluginUpdate>): ApiActionResult = runCatching {
        val obj = JSONObject(raw)
        val updatedCount = obj.optJSONArray("updated")?.length() ?: 0
        val errorsArr = obj.optJSONArray("errors")
        val rebootFrom = if (obj.isNull("reboot_from")) "" else obj.optString("reboot_from", "").trim()
        val summary = buildString {
            append("Обновлено плагинов: $updatedCount")
            if (rebootFrom.isNotEmpty()) append(". Колонка перезагружается")
        }
        if (errorsArr != null && errorsArr.length() > 0) {
            val errs = mutableListOf<String>()
            for (i in 0 until errorsArr.length()) {
                val e = errorsArr.optJSONObject(i) ?: continue
                val id = e.optString("id", "").trim()
                val label = updates.find { it.id == id }?.name ?: id
                val msg = e.optString("error", "ошибка").trim()
                errs += "$label: $msg"
            }
            ApiActionResult.Error("$summary. ${errs.joinToString(". ")}")
        } else {
            ApiActionResult.Ok(if (updatedCount > 0) summary else "Плагины уже актуальны")
        }
    }.getOrElse { ApiActionResult.Error("Не удалось разобрать ответ обновления плагинов") }

    fun updateAllPlugins(baseUrl: String, updates: List<PluginUpdate>): ApiActionResult {
        if (updates.isEmpty()) return ApiActionResult.Ok("Плагины уже актуальны")
        val payload = buildPluginUpdateAllPayload(updates)
        val resp = postJsonWithCookie(baseUrl, "/api/plugins/update-all", payload, UPDATE_TIMEOUT_MS)
            ?: return ApiActionResult.Error("Нет сессии входа или колонка недоступна")
        val (code, body) = resp
        return if (code in 200..299) {
            parsePluginUpdateAllResponse(body, updates)
        } else {
            ApiActionResult.Error(extractServerError(body, "Не удалось обновить плагины (HTTP $code)"))
        }
    }

    private fun simplePostResult(baseUrl: String, path: String, payload: String, fallbackError: String): ApiActionResult {
        val resp = postJsonWithCookie(baseUrl, path, payload, TIMEOUT_MS)
            ?: return ApiActionResult.Error("Нет сессии входа или колонка недоступна")
        val (code, body) = resp
        return when {
            code in 200..299 -> ApiActionResult.Ok()
            code == 401 || code == 428 -> ApiActionResult.Error("Войдите в веб-панель колонки")
            else -> ApiActionResult.Error(extractServerError(body, "$fallbackError (HTTP $code)"))
        }
    }

    private fun extractServerError(raw: String, fallback: String): String =
        runCatching { JSONObject(raw).optString("error", "").trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: fallback

    private fun postJsonWithCookie(
        baseUrl: String,
        path: String,
        jsonBody: String,
        readTimeoutMs: Int = TIMEOUT_MS,
    ): Pair<Int, String>? {
        val cookie = runCatching { CookieManager.getInstance().getCookie(baseUrl) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return null
        return runCatching {
            val payload = jsonBody.toByteArray(Charsets.UTF_8)
            val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = readTimeoutMs
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Cookie", cookie)
                setRequestProperty("X-Jarvis", "1")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(payload.size)
            }
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
            }.getOrDefault("")
            conn.disconnect()
            code to body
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
                        source = p.optString("source", "").trim(),
                        expectedVersion = cat.optString("version", "").trim(),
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
