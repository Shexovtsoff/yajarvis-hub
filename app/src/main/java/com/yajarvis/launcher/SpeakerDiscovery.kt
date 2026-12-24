package com.yajarvis.launcher

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

class SpeakerDiscovery(
    private val context: Context,
    private val store: SecretStore,
    private val scope: CoroutineScope,
    private val onUpdate: (List<SpeakerItem>, Boolean, String?) -> Unit,
) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listener: NsdManager.DiscoveryListener? = null
    private var resolveQueue = java.util.ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var scanJob: Job? = null

    private val found = ConcurrentHashMap<String, SpeakerItem>()

    fun start(subnet: LocalSubnet?, doSubnetScan: Boolean) {
        stop()
        found.clear()
        onUpdate(emptyList(), true, "Поиск по mDNS (_http._tcp.local)…")
        acquireMulticastLock()

        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                if (!doSubnetScan) onUpdate(sortedList(), false, null)
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                val name = info.serviceName.orEmpty()
                if (!isYaJarvisName(name)) return
                enqueueResolve(info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val name = info.serviceName.orEmpty()
                val removed = found.entries.removeIf { it.value.mdnsName == name }
                if (removed) onUpdate(sortedList(), scanJob?.isActive == true, null)
            }
        }
        listener = l
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }

        scanJob = scope.launch(Dispatchers.IO) {
            if (doSubnetScan && subnet != null) {
                onUpdate(sortedList(), true, "Сканирую ${subnet.ip}/${subnet.prefixLength} (:8080)…")
                val hosts = subnet.prefix24Hosts()
                val sem = Semaphore(32)
                coroutineScope {
                    hosts.map { ip ->
                        async {
                            sem.withPermit {
                                val key = "$ip:$DEFAULT_PORT"
                                if (!found.containsKey(key) && SpeakerApi.probePanel(ip, DEFAULT_PORT)) {
                                    addSpeaker(
                                        SpeakerItem(
                                            id = key,
                                            ip = ip,
                                            port = DEFAULT_PORT,
                                            houseName = store.getCachedHouseName(key),
                                            alias = store.getAlias(key),
                                        )
                                    )
                                }
                            }
                        }
                    }.awaitAll()
                }
            } else {
                kotlinx.coroutines.delay(4000)
            }
            enrichHouseNames()
            onUpdate(sortedList(), false, null)
        }
    }

    fun stop() {
        scanJob?.cancel()
        scanJob = null
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        synchronized(resolveQueue) {
            resolveQueue.clear()
            resolving = false
        }
        releaseMulticastLock()
    }

    private fun isYaJarvisName(name: String): Boolean {
        return name.equals("YaJarvis", ignoreCase = true) ||
            name.startsWith("YaJarvis-", ignoreCase = true) ||
            name.startsWith("YaJarvis ", ignoreCase = true)
    }

    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(resolveQueue) {
            resolveQueue.addLast(info)
            if (!resolving) drainResolveQueue()
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue() {
        val next = synchronized(resolveQueue) {
            val item = resolveQueue.pollFirst()
            resolving = item != null
            item
        } ?: return

        runCatching {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    drainResolveQueue()
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val hostIp = resolved.host?.hostAddress.orEmpty()
                    val port = if (resolved.port > 0) resolved.port else DEFAULT_PORT
                    if (hostIp.isNotEmpty() && !hostIp.contains(':')) {
                        val attrs = readTxt(resolved)
                        val key = "$hostIp:$port"
                        val name = resolved.serviceName.orEmpty()
                        val label = name.removePrefix("YaJarvis-").takeIf { it != name }.orEmpty()
                        addSpeaker(
                            SpeakerItem(
                                id = key,
                                ip = hostIp,
                                port = port,
                                mdnsName = name,
                                hostLabel = label,
                                model = attrs["model"].orEmpty(),
                                version = attrs["version"].orEmpty(),
                                houseName = store.getCachedHouseName(key),
                                alias = store.getAlias(key),
                            )
                        )
                    }
                    drainResolveQueue()
                }
            })
        }.onFailure { drainResolveQueue() }
    }

    private fun readTxt(info: NsdServiceInfo): Map<String, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return emptyMap()
        val raw = info.attributes ?: return emptyMap()
        return raw.mapNotNull { (k, v) ->
            val value = v?.let { String(it, Charsets.UTF_8) }.orEmpty()
            k?.let { it to value }
        }.toMap()
    }

    private fun addSpeaker(item: SpeakerItem) {
        val prev = found[item.id]
        val merged = if (prev == null) item else item.copy(
            mdnsName = item.mdnsName.ifBlank { prev.mdnsName },
            hostLabel = item.hostLabel.ifBlank { prev.hostLabel },
            model = item.model.ifBlank { prev.model },
            version = item.version.ifBlank { prev.version },
            houseName = item.houseName.ifBlank { prev.houseName },
            alias = item.alias.ifBlank { prev.alias },
        )
        found[item.id] = merged
        onUpdate(sortedList(), scanJob?.isActive == true, null)
        scope.launch(Dispatchers.IO) {
            val pwd = store.loadPanelPassword()
            val houseName = SpeakerApi.fetchHouseName(merged.baseUrl, pwd) ?: return@launch
            store.setCachedHouseName(merged.id, houseName)
            found.computeIfPresent(merged.id) { _, cur -> cur.copy(houseName = houseName) }
            onUpdate(sortedList(), scanJob?.isActive == true, null)
        }
    }

    private fun enrichHouseNames() {
        val pwd = store.loadPanelPassword()
        for (item in found.values.toList()) {
            val houseName = SpeakerApi.fetchHouseName(item.baseUrl, pwd) ?: continue
            store.setCachedHouseName(item.id, houseName)
            found.computeIfPresent(item.id) { _, cur -> cur.copy(houseName = houseName) }
        }
    }

    fun refreshLocalLabels() {
        found.replaceAll { id, item ->
            item.copy(alias = store.getAlias(id), houseName = store.getCachedHouseName(id))
        }
        onUpdate(sortedList(), scanJob?.isActive == true, null)
    }

    private fun sortedList(): List<SpeakerItem> =
        found.values.sortedWith(compareBy({ it.displayName.lowercase() }, { it.ip }))

    private fun acquireMulticastLock() {
        runCatching {
            val lock = multicastLock ?: wifi?.createMulticastLock("yajarvis-mdns")?.apply {
                setReferenceCounted(false)
            }
            multicastLock = lock
            if (lock?.isHeld == false) lock.acquire()
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
    }

    companion object {
        const val SERVICE_TYPE = "_http._tcp."
        const val DEFAULT_PORT = 8080
    }
}
