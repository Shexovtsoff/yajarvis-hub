package com.yajarvis.launcher

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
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
    private val outputsUnsupportedUntilMs = ConcurrentHashMap<String, Long>()

    init {
        for (saved in store.loadSavedSpeakers()) {
            found[saved.id] = saved.copy(online = false)
        }
    }

    fun currentItems(): List<SpeakerItem> = sortedList()

    fun hasSaved(): Boolean = found.isNotEmpty()

    fun remove(id: String) {
        found.remove(id)
        store.removeSpeaker(id)
        onUpdate(sortedList(), scanJob?.isActive == true, null)
    }

    fun clearUpdateFlags(speakerId: String, clearCore: Boolean, clearPlugins: Boolean) {
        if (clearCore) {
            outputsUnsupportedUntilMs.remove(speakerId)
        }
        var changed = false
        found.computeIfPresent(speakerId) { _, cur ->
            val nextCore = if (clearCore) "" else cur.coreUpdateVersion
            val nextPlugins = if (clearPlugins) 0 else cur.pluginUpdateCount
            if (nextCore != cur.coreUpdateVersion || nextPlugins != cur.pluginUpdateCount) {
                changed = true
            }
            cur.copy(coreUpdateVersion = nextCore, pluginUpdateCount = nextPlugins)
        }
        if (changed) {
            val list = sortedList()
            store.saveSpeakers(list)
            onUpdate(list, scanJob?.isActive == true, null)
        }
    }

    /** Checks online/offline status for saved speakers only (never adds deleted or new ones). */
    fun checkSavedStatus(silent: Boolean = false, checkUpdates: Boolean = false) {
        val saved = found.values.toList()
        if (saved.isEmpty()) {
            if (!silent) onUpdate(emptyList(), false, null)
            return
        }
        scope.launch(Dispatchers.IO) {
            var changed = false
            val sem = Semaphore(8)
            coroutineScope {
                saved.map { item ->
                    async {
                        sem.withPermit {
                            val isUp = SpeakerApi.probePanel(item.ip, item.port)
                            val houseName = if (isUp && item.houseName.isBlank()) {
                                SpeakerApi.fetchHouseName(item.baseUrl)
                            } else null
                            if (houseName != null) store.setCachedHouseName(item.id, houseName)
                            val upd = if (isUp && checkUpdates) SpeakerApi.fetchUpdates(item.baseUrl) else null
                            val liveVersion = if (isUp && (checkUpdates || item.version.isBlank())) {
                                SpeakerApi.fetchHealthVersion(item.baseUrl)
                            } else null
                            val quick = if (isUp) SpeakerApi.fetchQuickStatus(item.baseUrl) else null
                            val snapFallback = if (isUp && quick != null && (quick.playing || quick.paused) && quick.trackTitle.isBlank()) {
                                SpeakerApi.fetchMusicSnapshot(item.baseUrl)
                            } else null
                            val lamp = if (isUp && quick != null) SpeakerApi.fetchLampState(item.baseUrl) else null
                            val nowMs = SystemClock.elapsedRealtime()
                            val suppressUntil = outputsUnsupportedUntilMs[item.id] ?: 0L
                            val outRes = if (isUp && quick != null && nowMs >= suppressUntil) {
                                SpeakerApi.fetchOutputsSnapshot(item.baseUrl)
                            } else null
                            if (!isUp) {
                                outputsUnsupportedUntilMs.remove(item.id)
                            } else if (outRes is OutputsFetchResult.Supported) {
                                outputsUnsupportedUntilMs.remove(item.id)
                            } else if (outRes === OutputsFetchResult.Unsupported) {
                                outputsUnsupportedUntilMs[item.id] = nowMs + UNSUPPORTED_CACHE_MS
                            }
                            var updatedItem: SpeakerItem? = null
                            found.computeIfPresent(item.id) { _, cur ->
                                val nextHouse = houseName ?: cur.houseName
                                val nextVersion = liveVersion ?: cur.version
                                val nextCore = upd?.coreUpdateVersion ?: cur.coreUpdateVersion
                                val nextPlugins = upd?.pluginUpdates?.size ?: cur.pluginUpdateCount
                                val nextItem = if (!isUp) {
                                    cur.copy(
                                        online = false,
                                        version = nextVersion,
                                        houseName = nextHouse,
                                        coreUpdateVersion = nextCore,
                                        pluginUpdateCount = nextPlugins,
                                        hasSession = false,
                                        musicPlaying = false,
                                        musicPaused = false,
                                        trackTitle = "",
                                        trackAuthor = "",
                                        timersRinging = false,
                                        timersCount = 0,
                                        talking = false,
                                        lampOn = false,
                                        outputsAvailable = false,
                                        outputsMultiActive = false,
                                        outputsLabel = "",
                                    )
                                } else if (quick != null) {
                                    val resolvedTitle = quick.trackTitle.ifBlank { snapFallback?.title.orEmpty() }
                                    val resolvedAuthor = quick.trackAuthor.ifBlank { snapFallback?.author.orEmpty() }
                                    val (outAvail, outMulti, outLabel) = when (outRes) {
                                        is OutputsFetchResult.Supported -> Triple(
                                            outRes.snapshot.canShowPicker,
                                            outRes.snapshot.hasNonLocalRouting,
                                            outRes.snapshot.displayRouteLabel,
                                        )
                                        OutputsFetchResult.Unsupported -> Triple(false, false, "")
                                        else -> Triple(cur.outputsAvailable, cur.outputsMultiActive, cur.outputsLabel)
                                    }
                                    cur.copy(
                                        online = true,
                                        version = nextVersion,
                                        houseName = nextHouse,
                                        coreUpdateVersion = nextCore,
                                        pluginUpdateCount = nextPlugins,
                                        hasSession = true,
                                        musicPlaying = quick.playing,
                                        musicPaused = quick.paused,
                                        trackTitle = resolvedTitle,
                                        trackAuthor = resolvedAuthor,
                                        timersRinging = quick.timersRinging,
                                        timersCount = quick.timersCount,
                                        nightMode = quick.nightMode,
                                        talking = quick.talking,
                                        lampAvailable = lamp?.supportsNight ?: cur.lampAvailable,
                                        lampOn = lamp?.let { it.supportsNight && it.activeLamp != null } ?: cur.lampOn,
                                        outputsAvailable = outAvail,
                                        outputsMultiActive = outMulti,
                                        outputsLabel = outLabel,
                                    )
                                } else {
                                    cur.copy(
                                        online = true,
                                        version = nextVersion,
                                        houseName = nextHouse,
                                        coreUpdateVersion = nextCore,
                                        pluginUpdateCount = nextPlugins,
                                        hasSession = false,
                                        musicPlaying = false,
                                        musicPaused = false,
                                        trackTitle = "",
                                        trackAuthor = "",
                                        timersRinging = false,
                                        timersCount = 0,
                                        talking = false,
                                        outputsAvailable = false,
                                        outputsMultiActive = false,
                                        outputsLabel = "",
                                    )
                                }
                                if (nextItem != cur) changed = true
                                nextItem.also { updatedItem = it }
                            }
                            if (upd != null && updatedItem != null) {
                                UpdateNotifier.handleUpdates(context, store, updatedItem!!, upd)
                            }
                        }
                    }
                }.awaitAll()
            }
            if (changed || !silent) {
                val list = sortedList()
                store.saveSpeakers(list)
                onUpdate(list, false, null)
            }
        }
    }

    fun start(subnet: LocalSubnet?, doSubnetScan: Boolean) {
        stop()
        outputsUnsupportedUntilMs.clear()
        // Keep previously saved speakers visible (gray/offline until confirmed).
        found.replaceAll { _, item -> item.copy(online = false) }
        onUpdate(sortedList(), true, "Поиск по mDNS (_http._tcp.local)…")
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
                var changed = false
                found.replaceAll { _, item ->
                    if (item.mdnsName == name && item.online) {
                        changed = true
                        item.copy(online = false)
                    } else item
                }
                if (changed) onUpdate(sortedList(), scanJob?.isActive == true, null)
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
                                val cur = found[key]
                                if ((cur == null || !cur.online) && SpeakerApi.probePanel(ip, DEFAULT_PORT)) {
                                    addSpeaker(
                                        SpeakerItem(
                                            id = key,
                                            ip = ip,
                                            port = DEFAULT_PORT,
                                            houseName = store.getCachedHouseName(key),
                                            alias = store.getAlias(key),
                                            online = true,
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
            // Direct check for saved speakers that didn't answer mDNS (e.g. multicast drop).
            val stillOffline = found.values.filter { !it.online }
            if (stillOffline.isNotEmpty()) {
                val sem = Semaphore(8)
                coroutineScope {
                    stillOffline.map { item ->
                        async {
                            sem.withPermit {
                                if (SpeakerApi.probePanel(item.ip, item.port)) {
                                    found.computeIfPresent(item.id) { _, cur -> cur.copy(online = true) }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            enrichHouseNames()
            val list = sortedList()
            store.saveSpeakers(list)
            onUpdate(list, false, null)
            checkSavedStatus(silent = true, checkUpdates = false)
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
                                online = true,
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
            online = true,
            coreUpdateVersion = prev.coreUpdateVersion,
            pluginUpdateCount = prev.pluginUpdateCount,
            hasSession = prev.hasSession,
            musicPlaying = prev.musicPlaying,
            musicPaused = prev.musicPaused,
            trackTitle = prev.trackTitle,
            trackAuthor = prev.trackAuthor,
            timersRinging = prev.timersRinging,
            timersCount = prev.timersCount,
            nightMode = prev.nightMode,
            lampAvailable = prev.lampAvailable,
            lampOn = prev.lampOn,
            talking = prev.talking,
            outputsAvailable = prev.outputsAvailable,
            outputsMultiActive = prev.outputsMultiActive,
            outputsLabel = prev.outputsLabel,
        )
        found[item.id] = merged
        val list = sortedList()
        store.saveSpeakers(list)
        onUpdate(list, scanJob?.isActive == true, null)
        scope.launch(Dispatchers.IO) {
            val houseName = SpeakerApi.fetchHouseName(merged.baseUrl) ?: return@launch
            store.setCachedHouseName(merged.id, houseName)
            found.computeIfPresent(merged.id) { _, cur -> cur.copy(houseName = houseName) }
            val updated = sortedList()
            store.saveSpeakers(updated)
            onUpdate(updated, scanJob?.isActive == true, null)
        }
    }

    private fun enrichHouseNames() {
        for (item in found.values.toList()) {
            val houseName = SpeakerApi.fetchHouseName(item.baseUrl) ?: continue
            store.setCachedHouseName(item.id, houseName)
            val upd = SpeakerApi.fetchUpdates(item.baseUrl)
            var merged: SpeakerItem? = null
            found.computeIfPresent(item.id) { _, cur ->
                cur.copy(
                    houseName = houseName,
                    coreUpdateVersion = upd?.coreUpdateVersion ?: cur.coreUpdateVersion,
                    pluginUpdateCount = upd?.pluginUpdates?.size ?: cur.pluginUpdateCount,
                ).also { merged = it }
            }
            if (upd != null && merged != null) {
                UpdateNotifier.handleUpdates(context, store, merged!!, upd)
            }
        }
    }

    fun refreshLocalLabels() {
        found.replaceAll { id, item ->
            item.copy(alias = store.getAlias(id), houseName = store.getCachedHouseName(id))
        }
        onUpdate(sortedList(), scanJob?.isActive == true, null)
    }

    private fun sortedList(): List<SpeakerItem> =
        found.values.sortedWith(compareByDescending<SpeakerItem> { it.online }.thenBy { it.displayName.lowercase() }.thenBy { it.ip })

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
        private const val UNSUPPORTED_CACHE_MS = 300_000L
    }
}
