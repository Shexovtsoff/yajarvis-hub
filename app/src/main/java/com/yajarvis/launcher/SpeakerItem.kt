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
) {
    val baseUrl: String get() = "http://$ip:$port"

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
