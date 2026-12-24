package com.yajarvis.launcher

import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalSubnet(
    val ifaceName: String,
    val ip: String,
    val prefixLength: Int,
) {
    val mask: String
        get() {
            val p = prefixLength.coerceIn(0, 32)
            val m = if (p == 0) 0 else (-1 shl (32 - p))
            return "${(m ushr 24) and 0xFF}.${(m ushr 16) and 0xFF}.${(m ushr 8) and 0xFF}.${m and 0xFF}"
        }

    fun prefix24Hosts(): List<String> {
        val parts = ip.split(".")
        if (parts.size != 4) return emptyList()
        val base = "${parts[0]}.${parts[1]}.${parts[2]}"
        return (1..254).map { "$base.$it" }.filter { it != ip }
    }
}

object NetworkInterfaces {
    fun listIpv4(): List<LocalSubnet> {
        val out = mutableListOf<LocalSubnet>()
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return out
        while (ifaces.hasMoreElements()) {
            val ni = ifaces.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            for (ia in ni.interfaceAddresses) {
                val addr = ia.address
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    out += LocalSubnet(
                        ifaceName = ni.name,
                        ip = addr.hostAddress.orEmpty(),
                        prefixLength = ia.networkPrefixLength.toInt(),
                    )
                }
            }
        }
        return out.sortedByDescending { it.ifaceName.startsWith("wlan") }
    }
}
