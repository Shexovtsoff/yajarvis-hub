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
}
