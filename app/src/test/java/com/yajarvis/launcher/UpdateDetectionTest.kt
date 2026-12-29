package com.yajarvis.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDetectionTest {

    @Test
    fun comparesVersionsLikePanel() {
        assertTrue(SpeakerApi.isNewerVersion("0.11.5", "0.11.4"))
        assertTrue(SpeakerApi.isNewerVersion("v1.2.0", "1.1.17"))
        assertTrue(SpeakerApi.isNewerVersion("1.0.0", "1.0.0-beta.1"))
        assertFalse(SpeakerApi.isNewerVersion("1.0.0", "1.0.0"))
        assertFalse(SpeakerApi.isNewerVersion("0.11.3", "0.11.4"))
        assertFalse(SpeakerApi.isNewerVersion("1.0.0-alpha", "1.0.0"))
        assertFalse(SpeakerApi.isNewerVersion("invalid", "1.0.0"))
    }

    @Test
    fun parsesCoreUpdateEndpoints() {
        assertEquals("0.11.5", SpeakerApi.parseCoreUpdateJson("""{"available":true,"latest":"0.11.5"}"""))
        assertEquals("новая", SpeakerApi.parseCoreUpdateJson("""{"available":true,"latest":""}"""))
        assertEquals("", SpeakerApi.parseCoreUpdateJson("""{"available":false,"latest":"0.11.4"}"""))
        assertNull(SpeakerApi.parseCoreUpdateJson("not-json"))

        assertEquals("новая", SpeakerApi.parseCoreStateJson("""{"update_available":true}"""))
        assertEquals("", SpeakerApi.parseCoreStateJson("""{"update_available":false}"""))
    }

    @Test
    fun detectsOfficialAndCommunityPluginUpdatesOnly() {
        val installed = """
            {
              "installed": [
                {"id": "youtube", "name": "YouTube", "version": "1.1.17", "official": true, "kind": "rust"},
                {"id": "radio", "name": "Радио", "version": "0.1.2", "official": false, "kind": "rust", "source": "Shexovtsoff/yajarvis-plugin-radio"},
                {"id": "weather", "name": "Погода", "version": "1.2.0", "official": true, "kind": "lua"},
                {"id": "builtin", "name": "Built-in", "version": "0.1.0", "official": true, "kind": "module"}
              ]
            }
        """.trimIndent()
        val catalog = """
            {
              "items": [
                {"id": "youtube", "official": true, "version": "1.1.18"},
                {"id": "radio", "official": false, "repo": "shexovtsoff/yajarvis-plugin-radio", "release_tag": "v0.1.3"},
                {"id": "weather", "official": true, "version": "1.2.0"},
                {"id": "builtin", "official": true, "version": "9.9.9"}
              ]
            }
        """.trimIndent()

        val updates = SpeakerApi.parsePluginUpdatesJson(installed, catalog)
        assertEquals(2, updates.size)
        assertEquals("youtube", updates[0].id)
        assertEquals("1.1.18", updates[0].latestVersion)
        assertEquals("radio", updates[1].id)
        assertEquals("0.1.3", updates[1].latestVersion)
    }

    @Test
    fun formatsSpeakerUpdateBadges() {
        val base = SpeakerItem(id = "1", ip = "192.168.1.31", port = 8080)
        assertNull(base.updateBadge)
        assertEquals("Ядро ↑", base.copy(coreUpdateVersion = "0.11.5").updateBadge)
        assertEquals("Плагин ↑", base.copy(pluginUpdateCount = 1).updateBadge)
        assertEquals("Плагины · 3", base.copy(pluginUpdateCount = 3).updateBadge)
        assertEquals("Ядро + 2", base.copy(coreUpdateVersion = "0.11.5", pluginUpdateCount = 2).updateBadge)
    }

    @Test
    fun parsesSpeakerVolumeFromStateAndResponse() {
        val withAlice = SpeakerApi.parseSpeakerVolumeFromState(
            """{"speaker":{"volume":5,"volume_pct":50},"standalone":{"alice_running":true,"timers_ringing":false}}"""
        )
        assertEquals(SpeakerVolume(percent = 50, level = 5, fineSteps = false), withAlice)

        val standaloneNoAlice = SpeakerApi.parseSpeakerVolumeFromState(
            """{"speaker":{"volume":5,"volume_pct":45},"standalone":{"alice_running":false,"timers_ringing":false}}"""
        )
        assertEquals(SpeakerVolume(percent = 45, level = 5, fineSteps = true), standaloneNoAlice)

        val alarmRinging = SpeakerApi.parseSpeakerVolumeFromState(
            """{"speaker":{"volume":7,"volume_pct":70},"standalone":{"alice_running":false,"timers_ringing":true}}"""
        )
        assertEquals(SpeakerVolume(percent = 70, level = 7, fineSteps = false), alarmRinging)

        val fromLevelNoStandalone = SpeakerApi.parseSpeakerVolumeFromState(
            """{"speaker":{"volume":7,"volume_pct":-1}}"""
        )
        assertEquals(SpeakerVolume(percent = 70, level = 7, fineSteps = false), fromLevelNoStandalone)

        assertNull(SpeakerApi.parseSpeakerVolumeFromState("""{"speaker":{"volume":-1,"volume_pct":-1}}"""))
        assertNull(SpeakerApi.parseSpeakerVolumeFromState("""{"speaker":{}}"""))
        assertNull(SpeakerApi.parseSpeakerVolumeFromState("bad-json"))

        assertEquals(SpeakerVolume(percent = 50, level = 5, fineSteps = null), SpeakerApi.parseSpeakerVolumeResponse("""{"volume":5,"percent":50}"""))
        assertEquals(SpeakerVolume(percent = 0, level = 0, fineSteps = null), SpeakerApi.parseSpeakerVolumeResponse("""{"volume":0,"percent":0}"""))
        assertNull(SpeakerApi.parseSpeakerVolumeResponse("""{"percent":-1}"""))
        assertNull(SpeakerApi.parseSpeakerVolumeResponse("bad-json"))
    }

    @Test
    fun convertsVolumePercentAndSteps() {
        // Fine mode (5% steps, 0..20)
        assertEquals(0, RemoteVolumeController.percentToStep(0, fineSteps = true))
        assertEquals(1, RemoteVolumeController.percentToStep(5, fineSteps = true))
        assertEquals(10, RemoteVolumeController.percentToStep(48, fineSteps = true))
        assertEquals(10, RemoteVolumeController.percentToStep(50, fineSteps = true))
        assertEquals(20, RemoteVolumeController.percentToStep(100, fineSteps = true))
        assertEquals(0, RemoteVolumeController.percentToStep(-25, fineSteps = true))
        assertEquals(20, RemoteVolumeController.percentToStep(140, fineSteps = true))

        assertEquals(0, RemoteVolumeController.stepToPercent(0, fineSteps = true))
        assertEquals(50, RemoteVolumeController.stepToPercent(10, fineSteps = true))
        assertEquals(100, RemoteVolumeController.stepToPercent(20, fineSteps = true))
        assertEquals(0, RemoteVolumeController.stepToPercent(-3, fineSteps = true))
        assertEquals(100, RemoteVolumeController.stepToPercent(99, fineSteps = true))

        // Coarse mode (10% steps, 0..10)
        assertEquals(0, RemoteVolumeController.percentToStep(0, fineSteps = false))
        assertEquals(1, RemoteVolumeController.percentToStep(5, fineSteps = false))
        assertEquals(5, RemoteVolumeController.percentToStep(50, fineSteps = false))
        assertEquals(6, RemoteVolumeController.percentToStep(55, fineSteps = false))
        assertEquals(10, RemoteVolumeController.percentToStep(100, fineSteps = false))
        assertEquals(0, RemoteVolumeController.percentToStep(-10, fineSteps = false))
        assertEquals(10, RemoteVolumeController.percentToStep(120, fineSteps = false))

        assertEquals(0, RemoteVolumeController.stepToPercent(0, fineSteps = false))
        assertEquals(50, RemoteVolumeController.stepToPercent(5, fineSteps = false))
        assertEquals(100, RemoteVolumeController.stepToPercent(10, fineSteps = false))
        assertEquals(0, RemoteVolumeController.stepToPercent(-1, fineSteps = false))
        assertEquals(100, RemoteVolumeController.stepToPercent(15, fineSteps = false))
    }

    @Test
    fun parsesLatestGitHubReleaseWithApk() {
        val valid = """
            {
              "tag_name": "v0.1.4",
              "name": "YaJarvis Hub v0.1.4",
              "draft": false,
              "prerelease": false,
              "body": "Remote volume and self-updater",
              "html_url": "https://github.com/Shexovtsoff/yajarvis-hub/releases/tag/v0.1.4",
              "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://example.com/checksums.txt", "size": 100},
                {"name": "yajarvis-hub-v0.1.4.apk", "browser_download_url": "https://example.com/yajarvis-hub-v0.1.4.apk", "size": 6500000}
              ]
            }
        """.trimIndent()
        val release = AppUpdater.parseLatestReleaseJson(valid)!!
        assertEquals("0.1.4", release.version)
        assertEquals("yajarvis-hub-v0.1.4.apk", release.apkName)
        assertEquals(6500000L, release.apkSizeBytes)
        assertTrue(SpeakerApi.isNewerVersion(release.version, "0.1.3"))
        assertFalse(SpeakerApi.isNewerVersion(release.version, "0.1.4"))

        val draft = valid.replace(""""draft": false""", """"draft": true""")
        assertNull(AppUpdater.parseLatestReleaseJson(draft))

        val pre = valid.replace(""""prerelease": false""", """"prerelease": true""")
        assertNull(AppUpdater.parseLatestReleaseJson(pre))

        val noApk = """
            {
              "tag_name": "v0.1.5",
              "draft": false,
              "prerelease": false,
              "assets": [{"name": "source.zip", "browser_download_url": "https://example.com/source.zip"}]
            }
        """.trimIndent()
        assertNull(AppUpdater.parseLatestReleaseJson(noApk))
    }

    @Test
    fun parsesQuickStatusLampAndMusicSnapshot() {
        val status = SpeakerApi.parseQuickStatusJson(
            """
            {
              "music": {"playing": true, "paused": false, "title": "Группа крови", "author": "Кино", "source": "youtube"},
              "timers_count": 2,
              "timers_ringing": true,
              "night_mode": true,
              "talking": false,
              "volume": 6
            }
            """.trimIndent()
        )!!
        assertTrue(status.playing)
        assertFalse(status.paused)
        assertEquals("Группа крови", status.trackTitle)
        assertEquals("Кино", status.trackAuthor)
        assertEquals(2, status.timersCount)
        assertTrue(status.timersRinging)
        assertTrue(status.nightMode)
        assertEquals(6, status.volume)
        assertNull(SpeakerApi.parseQuickStatusJson("bad-json"))

        val lampOn = SpeakerApi.parseLampStateJson("""{"available": true, "lamp": "night"}""")!!
        assertTrue(lampOn.available)
        assertTrue(lampOn.supportsNight)
        assertEquals("night", lampOn.activeLamp)
        val lampOff = SpeakerApi.parseLampStateJson("""{"available": true, "lamp": null}""")!!
        assertTrue(lampOff.available)
        assertTrue(lampOff.supportsNight)
        assertNull(lampOff.activeLamp)
        val lampNone = SpeakerApi.parseLampStateJson("""{"available": false, "lamp": null}""")!!
        assertFalse(lampNone.available)
        assertFalse(lampNone.supportsNight)
        val lampMidi = SpeakerApi.parseLampStateJson("""{"available": true, "lamps": ["night", "lava", "candle"], "lamp": null}""")!!
        assertTrue(lampMidi.available)
        assertTrue(lampMidi.supportsNight)
        assertEquals(listOf("night", "lava", "candle"), lampMidi.lamps)
        val lampLite = SpeakerApi.parseLampStateJson("""{"available": true, "lamps": ["lava"], "lamp": null}""")!!
        assertTrue(lampLite.available)
        assertFalse(lampLite.supportsNight)
        assertEquals(listOf("lava"), lampLite.lamps)
        val lampEmpty = SpeakerApi.parseLampStateJson("""{"available": true, "lamps": [], "lamp": null}""")!!
        assertFalse(lampEmpty.supportsNight)

        val snapLower = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"paused":false,"pos":42.5,"dur":180,"source":"radio","track":{"title":"Jazz","author":"FM","art":"/api/cover.jpg"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("Jazz", snapLower.title)
        assertEquals("FM", snapLower.author)
        assertEquals("http://192.168.1.31:8080/api/cover.jpg", snapLower.artUrl)
        assertEquals(42.5, snapLower.positionSec, 0.01)
        assertEquals(180.0, snapLower.durationSec, 0.01)

        val snapCaps = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":false,"paused":true,"pos":10,"cur":{"Title":"Song","Author":"Band","Thumb":"https://img.example/a.png","Duration":200}}""",
            "http://192.168.1.31:8080",
        )!!
        assertTrue(snapCaps.paused)
        assertEquals("Song", snapCaps.title)
        assertEquals("Band", snapCaps.author)
        assertEquals("https://img.example/a.png", snapCaps.artUrl)
        assertEquals(200.0, snapCaps.durationSec, 0.01)
    }

    @Test
    fun buildsAndParsesPluginUpdateAllPayloads() {
        val updates = listOf(
            PluginUpdate(id = "youtube", name = "YouTube", currentVersion = "1.1.17", latestVersion = "1.1.18", source = "", expectedVersion = "1.1.18"),
            PluginUpdate(id = "radio", name = "Радио", currentVersion = "0.1.2", latestVersion = "0.1.3", source = "Shexovtsoff/yajarvis-plugin-radio", expectedVersion = ""),
        )
        val payload = SpeakerApi.buildPluginUpdateAllPayload(updates)
        assertTrue(payload.contains(""""id":"youtube""""))
        assertTrue(payload.contains(""""expected_version":"1.1.18""""))
        assertTrue(payload.contains(""""repo":"Shexovtsoff/yajarvis-plugin-radio""""))
        assertTrue(payload.contains(""""update":true"""))

        val ok = SpeakerApi.parsePluginUpdateAllResponse(
            """{"ok":true,"updated":[{"id":"youtube"},{"id":"radio"}],"errors":[],"reboot_from":"0.11.4"}""",
            updates,
        )
        assertTrue(ok is ApiActionResult.Ok)
        assertTrue((ok as ApiActionResult.Ok).message.contains("2"))
        assertTrue(ok.message.contains("перезагружается"))

        val partialErr = SpeakerApi.parsePluginUpdateAllResponse(
            """{"ok":true,"updated":[{"id":"youtube"}],"errors":[{"id":"radio","error":"timeout"}],"reboot_from":null}""",
            updates,
        )
        assertTrue(partialErr is ApiActionResult.Error)
        assertTrue((partialErr as ApiActionResult.Error).message.contains("Радио: timeout"))
    }

    @Test
    fun formatsSpeakerLiveStatusLines() {
        val base = SpeakerItem(id = "1", ip = "192.168.1.31", port = 8080)
        assertNull(base.liveStatusLine)
        assertEquals("Таймеров: 2", base.copy(timersCount = 2).liveStatusLine)
        assertEquals("Идёт разговор", base.copy(talking = true, timersCount = 1).liveStatusLine)
        assertEquals("⏸ Track — Artist", base.copy(musicPaused = true, trackTitle = "Track", trackAuthor = "Artist").liveStatusLine)
        assertEquals("♪ Track", base.copy(musicPlaying = true, trackTitle = "Track").liveStatusLine)
        assertEquals("♪ Track — Artist", base.copy(musicPlaying = true, trackTitle = "Track", trackAuthor = "Artist").liveStatusLine)
        assertEquals("♪ Играет музыка", base.copy(musicPlaying = true).liveStatusLine)
        assertEquals("Звенит будильник / таймер", base.copy(musicPlaying = true, timersRinging = true).liveStatusLine)
    }

    @Test
    fun normalizesAndDecodesCoverArtFormats() {
        val dataUri = "data:image/png;base64,SGVsbG8="
        assertEquals(dataUri, CoverArtLoader.normalizeArtUrl(dataUri, "http://192.168.1.31:8080"))
        assertEquals("Hello", String(CoverArtLoader.decodeDataImageBytes(dataUri)!!, Charsets.UTF_8))
        assertNull(CoverArtLoader.decodeDataImageBytes("data:image/png;notbase64,abc"))

        assertEquals(
            "https://avatars.yandex.net/get-music/1/400x400",
            CoverArtLoader.normalizeArtUrl("//avatars.yandex.net/get-music/1/%%", "http://192.168.1.31:8080"),
        )
        assertEquals(
            "http://192.168.1.31:8080/api/cover.jpg",
            CoverArtLoader.normalizeArtUrl("/api/cover.jpg", "http://192.168.1.31:8080/"),
        )
        assertEquals(
            "https://cdn.example/art.jpg",
            CoverArtLoader.normalizeArtUrl("https://cdn.example/art.jpg", "http://192.168.1.31:8080"),
        )
        assertEquals("", CoverArtLoader.normalizeArtUrl("relative/path.jpg", "http://192.168.1.31:8080"))

        val snapDataUri = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"track":{"Title":"Book","Author":"Reader","Art":"$dataUri"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals(dataUri, snapDataUri.artUrl)

        val snapYandex = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"cur":{"title":"Track","coverUri":"//avatars.yandex.net/get-music/2/%%"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("https://avatars.yandex.net/get-music/2/400x400", snapYandex.artUrl)

        val snapTopLevel = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"cover":"https://img.example/top.png","track":{"title":"Radio"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("https://img.example/top.png", snapTopLevel.artUrl)

        assertEquals(
            "https://avatars.yandex.net/get-music/3/400x400",
            CoverArtLoader.normalizeArtUrl("avatars.yandex.net/get-music/3/%%", "http://192.168.1.31:8080"),
        )
        assertTrue(CoverArtLoader.isPlaceholderDimensions(120, 90))
        assertFalse(CoverArtLoader.isPlaceholderDimensions(480, 360))

        val ytExplicit = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"source":"youtube","track":{"ID":"dQw4w9WgXcQ","Title":"Video"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg", ytExplicit.artUrl)
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg", ytExplicit.fallbackArtUrl)

        val ytImplicit = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"track":{"ID":"dQw4w9WgXcQ","Title":"Video"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg", ytImplicit.artUrl)
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg", ytImplicit.fallbackArtUrl)

        val radioNoArt = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"source":"radio","track":{"ID":"marusya","Title":"Маруся FM"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("", radioNoArt.artUrl)
        assertEquals("", radioNoArt.fallbackArtUrl)

        val artAndThumb = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"track":{"ID":"x1","Art":"https://img.example/full.jpg","Thumb":"https://img.example/sm.jpg"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertEquals("https://img.example/full.jpg", artAndThumb.artUrl)
        assertEquals("https://img.example/sm.jpg", artAndThumb.fallbackArtUrl)
    }

    @Test
    fun parsesLikeStateAndEligibility() {
        val ytLikedById = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"source":"youtube","liked_ids":["abc","dQw4w9WgXcQ"],"track":{"ID":"dQw4w9WgXcQ","Title":"Song"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertTrue(ytLikedById.canLike)
        assertTrue(ytLikedById.liked)

        val ytNotLiked = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"source":"youtube","liked":false,"liked_ids":["other"],"track":{"ID":"vid1","Title":"Song"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertTrue(ytNotLiked.canLike)
        assertFalse(ytNotLiked.liked)

        val radioNoLike = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"source":"radio","track":{"ID":"marusya","Title":"Маруся FM"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertFalse(radioNoLike.canLike)
        assertFalse(radioNoLike.liked)

        val pluginWithLike = SpeakerApi.parseMusicSnapshotJson(
            """{"playing":true,"source":"yandex","can_like":true,"liked":true,"track":{"ID":"ya-1","Title":"Track"}}""",
            "http://192.168.1.31:8080",
        )!!
        assertTrue(pluginWithLike.canLike)
        assertTrue(pluginWithLike.liked)
    }

    @Test
    fun parsesSharedMusicLinksAndBuildsPayloads() {
        val ytShare = SpeakerApi.parseShareText(
            "Сплин - Выхода нет\nhttps://youtu.be/dQw4w9WgXcQ?si=abc123",
        )!!
        assertEquals(ShareTargetKind.YOUTUBE_VIDEO, ytShare.kind)
        assertEquals("dQw4w9WgXcQ", ytShare.itemId)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", ytShare.canonicalUrl)
        assertEquals("Сплин - Выхода нет", ytShare.titleHint)
        val ytPlayJson = SpeakerApi.buildShareMusicPayload(ytShare, enqueue = false)
        assertTrue(ytPlayJson.contains(""""action":"id""""))
        assertTrue(ytPlayJson.contains(""""source":"youtube""""))
        assertTrue(ytPlayJson.contains(""""query":"dQw4w9WgXcQ""""))
        val ytQueueJson = SpeakerApi.buildShareMusicPayload(ytShare, enqueue = true)
        assertTrue(ytQueueJson.contains(""""action":"queue""""))
        assertTrue(ytQueueJson.contains(""""id":"dQw4w9WgXcQ""""))

        val ytmPlaylist = SpeakerApi.parseShareText(
            "https://music.youtube.com/playlist?list=PL1234567890",
        )!!
        assertEquals(ShareTargetKind.YOUTUBE_PLAYLIST, ytmPlaylist.kind)
        assertEquals("PL1234567890", ytmPlaylist.itemId)
        val plJson = SpeakerApi.buildShareMusicPayload(ytmPlaylist, enqueue = true)
        assertTrue(plJson.contains(""""action":"playlist""""))
        assertTrue(plJson.contains(""""queue":true"""))

        val ymTrack = SpeakerApi.parseShareText(
            "https://music.yandex.ru/album/12345/track/67890?from=serp",
        )!!
        assertEquals(ShareTargetKind.YANDEX_TRACK, ymTrack.kind)
        assertEquals("67890", ymTrack.itemId)
        val ymPlayJson = SpeakerApi.buildShareMusicPayload(ymTrack, enqueue = false)
        assertTrue(ymPlayJson.contains(""""action":"id""""))
        assertTrue(ymPlayJson.contains(""""source":"yandex-music""""))
        assertTrue(ymPlayJson.contains(""""query":"67890""""))

        val ymAlbum = SpeakerApi.parseShareText("https://music.yandex.ru/album/555444")!!
        assertEquals(ShareTargetKind.YANDEX_ALBUM, ymAlbum.kind)
        assertEquals("555444", ymAlbum.itemId)
        assertTrue(SpeakerApi.buildShareMusicPayload(ymAlbum, enqueue = false).contains(""""action":"album""""))

        val ymPl = SpeakerApi.parseShareText("https://music.yandex.ru/users/yamusic-daily/playlists/1003")!!
        assertEquals(ShareTargetKind.YANDEX_PLAYLIST, ymPl.kind)
        assertTrue(SpeakerApi.buildShareMusicPayload(ymPl, enqueue = false).contains(""""action":"play""""))

        assertNull(SpeakerApi.parseShareText("Просто текст без ссылки"))
    }

    @Test
    fun parsesOutputsSnapshotAndHidesOfflineVirtualNodes() {
        val raw = """
            {
              "available": true,
              "has_virtual": true,
              "has_extra": true,
              "local_name": "Зал",
              "active_ids": ["station", "house:p1"],
              "active_label": "Зал + Спальня · L/R",
              "all_active": false,
              "online_count": 3,
              "stereo_side": "left",
              "stereo_partner_id": "p1",
              "is_follower": false,
              "lead_name": null,
              "sync_volume": true,
              "can_stereo": true,
              "outputs": [
                {"id":"station","kind":"station","group":"physical","label":"Зал","sub":"эта колонка","online":true,"active":true,"channel":"L"},
                {"id":"house:p1","kind":"house","house_id":"p1","group":"physical","label":"Спальня","sub":"колонка в доме","online":true,"active":true,"channel":"R"},
                {"id":"house:p2","kind":"house","house_id":"p2","group":"physical","label":"Кухня","sub":"колонка в доме","online":false,"active":false,"channel":null},
                {"id":"node:off1","kind":"node","node_id":"off1","group":"virtual","label":"ПК","sub":"виртуальная колонка","online":false,"active":false},
                {"id":"node:on1","kind":"node","node_id":"on1","group":"virtual","label":"ESP32","sub":"виртуальная колонка","online":true,"active":false}
              ]
            }
        """.trimIndent()

        val snap = SpeakerApi.parseOutputsSnapshotJson(raw)!!
        assertTrue(snap.canShowPicker)
        assertTrue(snap.hasNonLocalRouting)
        assertTrue(snap.hasVirtual)
        assertTrue(snap.syncVolume)
        assertTrue(snap.canStereo)
        assertFalse(snap.isFollower)
        assertEquals("", snap.leadName)
        assertEquals("left", snap.stereoSide)
        assertEquals("p1", snap.stereoPartnerId)
        assertEquals("Зал + Спальня · L/R", snap.activeLabel)

        // Offline physical peer stays visible, offline virtual node is dropped.
        assertEquals(4, snap.outputs.size)
        assertEquals("station", snap.outputs[0].id)
        assertEquals("L", snap.outputs[0].channel)
        assertEquals("house:p1", snap.outputs[1].id)
        assertEquals("R", snap.outputs[1].channel)
        assertEquals("house:p2", snap.outputs[2].id)
        assertFalse(snap.outputs[2].online)
        assertEquals("", snap.outputs[2].channel)
        assertEquals("node:on1", snap.outputs[3].id)
        assertTrue(snap.outputs[3].online)

        val single = SpeakerApi.parseOutputsSnapshotJson(
            """
            {
              "available": true,
              "local_name": "Зал",
              "active_ids": ["station"],
              "active_label": "Зал",
              "all_active": false,
              "online_count": 1,
              "stereo_side": "off",
              "stereo_partner_id": null,
              "is_follower": false,
              "lead_name": null,
              "outputs": [
                {"id":"station","kind":"station","group":"physical","label":"Зал","online":true,"active":true,"channel":null},
                {"id":"node:off1","kind":"node","node_id":"off1","group":"virtual","label":"ПК","online":false,"active":false}
              ]
            }
            """.trimIndent(),
        )!!
        assertFalse(single.canShowPicker)
        assertFalse(single.hasNonLocalRouting)
        assertFalse(single.hasVirtual)
        assertEquals("", single.stereoPartnerId)
        assertEquals(1, single.outputs.size)

        assertNull(SpeakerApi.parseOutputsSnapshotJson("""{"ok":true}"""))
        assertNull(SpeakerApi.parseOutputsSnapshotJson("not-json"))
    }

    @Test
    fun buildsOutputControlPayloads() {
        assertEquals("""{"toggle":"house:p1"}""", SpeakerApi.buildOutputTogglePayload("house:p1"))
        assertEquals("""{"target":"all"}""", SpeakerApi.buildOutputAllPayload())
        val stereoLeft = SpeakerApi.buildOutputStereoPayload("p1", "left")
        assertTrue(stereoLeft.contains(""""partner_id":"p1""""))
        assertTrue(stereoLeft.contains(""""side":"left""""))
        val stereoOff = SpeakerApi.buildOutputStereoPayload("p1", "off")
        val stereoOffObj = org.json.JSONObject(stereoOff).getJSONObject("stereo")
        assertEquals("", stereoOffObj.getString("partner_id"))
        assertEquals("off", stereoOffObj.getString("side"))
        assertEquals("""{"sync_volume":true}""", SpeakerApi.buildOutputSyncVolumePayload(true))
        assertEquals("""{"leave_follower":true}""", SpeakerApi.buildOutputLeaveFollowerPayload())
    }

    @Test
    fun coordinatesSingleRemoteVolumeSessionPolicy() {
        assertFalse(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = true, playing = true, paused = false, hardwareVolumeEnabled = true))
        assertTrue(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = false, playing = true, paused = false, hardwareVolumeEnabled = true))
        assertFalse(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = false, playing = true, paused = false, hardwareVolumeEnabled = false))
        assertFalse(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = false, playing = false, paused = true, hardwareVolumeEnabled = true))
        assertFalse(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = false, playing = true, paused = true, hardwareVolumeEnabled = true))
        assertFalse(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = false, playing = false, paused = false, hardwareVolumeEnabled = true))
        assertFalse(MediaPlaybackService.shouldAttachServiceRemoteVolume(hasActiveUi = false, playing = null, paused = null, hardwareVolumeEnabled = true))

        val offline = SpeakerItem(id = "1", ip = "192.168.1.30", port = 8080, online = false, musicPlaying = true)
        val paused = SpeakerItem(id = "2", ip = "192.168.1.31", port = 8080, online = true, musicPlaying = false, musicPaused = true)
        val playing = SpeakerItem(id = "3", ip = "192.168.1.32", port = 8080, online = true, musicPlaying = true, musicPaused = false)
        val idle = SpeakerItem(id = "4", ip = "192.168.1.33", port = 8080, online = true, musicPlaying = false, musicPaused = false)

        assertEquals("3", MainActivity.pickPrimaryMediaSpeaker(listOf(offline, paused, playing, idle))?.id)
        assertEquals("2", MainActivity.pickPrimaryMediaSpeaker(listOf(offline, paused, idle))?.id)
        assertNull(MainActivity.pickPrimaryMediaSpeaker(listOf(offline, idle)))
    }

    @Test
    fun handlesFollowerRoutingFilteredOnlineCountAndHealthVersion() {
        val follower = SpeakerApi.parseOutputsSnapshotJson(
            """
            {
              "available": true,
              "local_name": "Спальня",
              "active_ids": ["station"],
              "active_label": "Спальня",
              "all_active": false,
              "online_count": 3,
              "stereo_side": "off",
              "stereo_partner_id": null,
              "is_follower": true,
              "lead_name": "Зал",
              "can_stereo": false,
              "outputs": [
                {"id":"station","kind":"station","group":"physical","label":"Спальня","online":true,"active":true},
                {"id":"house:lead","kind":"house","house_id":"lead","group":"physical","label":"Зал","online":true,"active":false},
                {"id":"node:off1","kind":"node","node_id":"off1","group":"virtual","label":"ПК","online":false,"active":false}
              ]
            }
            """.trimIndent(),
        )!!
        assertTrue(follower.isFollower)
        assertTrue(follower.hasNonLocalRouting)
        assertEquals("Ведомая · Зал", follower.displayRouteLabel)
        assertEquals(2, follower.onlineCount)
        assertFalse(follower.canShowPicker)

        val base = SpeakerItem(id = "1", ip = "192.168.1.31", port = 8080, outputsMultiActive = true, outputsLabel = "Зал + Спальня · L/R")
        assertEquals("Зал + Спальня · L/R", base.liveStatusLine)
        assertEquals("♪ Играет музыка · Зал + Спальня · L/R", base.copy(musicPlaying = true).liveStatusLine)
        assertEquals("♪ Song — Band · Зал + Спальня · L/R", base.copy(musicPlaying = true, trackTitle = "Song", trackAuthor = "Band").liveStatusLine)
        assertEquals("⏸ Song · Зал + Спальня · L/R", base.copy(musicPaused = true, trackTitle = "Song").liveStatusLine)

        assertEquals("0.11.7-ab", SpeakerApi.parseHealthVersionJson("""{"ready":true,"version":"0.11.7-ab","mic":true}"""))
        assertNull(SpeakerApi.parseHealthVersionJson("""{"ready":true,"version":""}"""))
        assertNull(SpeakerApi.parseHealthVersionJson("not-json"))
    }
}
