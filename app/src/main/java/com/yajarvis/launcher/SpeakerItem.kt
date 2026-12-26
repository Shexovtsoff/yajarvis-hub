package com.yajarvis.launcher

data class SpeakerItem(
    val id: String,
    val ip: String,
    val port: Int,
    val mdnsName: String = "",
    val hostLabel: String = "",
    val model: String = "",
    val version: String = "",
    val houseName: String = "",
    val alias: String = "",
    val online: Boolean = true,
    val coreUpdateVersion: String = "",
    val pluginUpdateCount: Int = 0,
    val hasSession: Boolean = false,
    val musicPlaying: Boolean = false,
    val musicPaused: Boolean = false,
    val trackTitle: String = "",
    val trackAuthor: String = "",
    val timersRinging: Boolean = false,
    val timersCount: Int = 0,
    val nightMode: Boolean = false,
    val lampAvailable: Boolean = false,
    val lampOn: Boolean = false,
    val talking: Boolean = false,
    val outputsAvailable: Boolean = false,
    val outputsMultiActive: Boolean = false,
    val outputsLabel: String = "",
) {
    val baseUrl: String get() = "http://$ip:$port"

    val hasCoreUpdate: Boolean get() = coreUpdateVersion.isNotBlank()

    val liveStatusLine: String?
        get() {
            val routeSuffix = if (outputsMultiActive && outputsLabel.isNotBlank()) " · $outputsLabel" else ""
            return when {
                timersRinging -> "Звенит будильник / таймер"
                musicPlaying && trackTitle.isNotBlank() ->
                    (if (trackAuthor.isNotBlank()) "♪ $trackTitle — $trackAuthor" else "♪ $trackTitle") + routeSuffix
                musicPlaying -> "♪ Играет музыка$routeSuffix"
                musicPaused && trackTitle.isNotBlank() ->
                    (if (trackAuthor.isNotBlank()) "⏸ $trackTitle — $trackAuthor" else "⏸ $trackTitle") + routeSuffix
                talking -> "Идёт разговор"
                timersCount > 0 -> "Таймеров: $timersCount"
                outputsMultiActive && outputsLabel.isNotBlank() -> outputsLabel
                else -> null
            }
        }

    val updateBadge: String?
        get() = when {
            hasCoreUpdate && pluginUpdateCount > 0 -> "Ядро + $pluginUpdateCount"
            hasCoreUpdate -> "Ядро ↑"
            pluginUpdateCount == 1 -> "Плагин ↑"
            pluginUpdateCount > 1 -> "Плагины · $pluginUpdateCount"
            else -> null
        }

    val displayName: String
        get() = when {
            alias.isNotBlank() -> alias
            houseName.isNotBlank() -> houseName
            hostLabel.isNotBlank() && hostLabel != "yajarvis" -> hostLabel
            mdnsName.startsWith("YaJarvis-") -> mdnsName.removePrefix("YaJarvis-")
            else -> "YaJarvis"
        }

    val subtitle: String
        get() {
            val details = listOfNotNull(
                model.takeIf { it.isNotBlank() },
                version.takeIf { it.isNotBlank() }?.let { "v$it" },
            ).joinToString(" · ")
            return if (details.isNotEmpty()) "$ip:$port [$details]" else "$ip:$port"
        }
}
