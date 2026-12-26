package com.yajarvis.launcher

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Quick Settings Tile ("Колонки YaJarvis") for Android / Xiaomi HyperOS Control Center.
 * Uses the official TileService.startActivityAndCollapse() API so tapping the tile immediately
 * collapses the shade and opens OutputPickerActivity with zero special permissions.
 */
class OutputTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var refreshJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        applyTileUiFromCache()
        refreshInBackground()
    }

    override fun onStopListening() {
        refreshJob?.cancel()
        refreshJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val target = resolveImmediateTarget()
        val intent = if (target != null) {
            OutputPickerActivity.createIntent(this, target.id, target.baseUrl, target.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } else {
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        launchAndCollapse(intent)
    }

    private fun launchAndCollapse(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                201,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startActivityAndCollapse(intent) }
        }
    }

    private fun resolveImmediateTarget(): TargetSpeaker? {
        MediaPlaybackService.currentSpeaker()?.let { cur ->
            return TargetSpeaker(cur.id, cur.baseUrl, cur.name, cur.activeLabel, cur.hasNonLocalRouting)
        }
        lastResolved?.let { return it }
        val first = SecretStore(this).loadSavedSpeakers().firstOrNull() ?: return null
        return TargetSpeaker(first.id, first.baseUrl, first.displayName, first.displayName, false)
    }

    private fun applyTileUiFromCache() {
        val tile = qsTile ?: return
        val target = resolveImmediateTarget()
        tile.label = "Колонки"
        if (target == null) {
            tile.state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Нет колонок"
            }
        } else {
            tile.state = if (target.hasNonLocalRouting) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = target.routeLabel.ifBlank { target.name }
            }
        }
        tile.updateTile()
    }

    private fun refreshInBackground() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val active = MediaPlaybackService.currentSpeaker()
                if (active != null) {
                    val out = SpeakerApi.fetchOutputsSnapshot(active.baseUrl)
                    if (out is OutputsFetchResult.Supported && !out.snapshot.isFollower) {
                        return@withContext TargetSpeaker(
                            id = active.id,
                            baseUrl = active.baseUrl,
                            name = active.name,
                            routeLabel = out.snapshot.displayRouteLabel,
                            hasNonLocalRouting = out.snapshot.hasNonLocalRouting,
                        )
                    }
                }
                val saved = SecretStore(this@OutputTileService).loadSavedSpeakers()
                var fallbackOnline: TargetSpeaker? = null
                for (sp in saved) {
                    if (!SpeakerApi.probePanel(sp.ip, sp.port)) continue
                    val out = SpeakerApi.fetchOutputsSnapshot(sp.baseUrl)
                    if (out is OutputsFetchResult.Supported) {
                        val candidate = TargetSpeaker(
                            id = sp.id,
                            baseUrl = sp.baseUrl,
                            name = sp.displayName,
                            routeLabel = out.snapshot.displayRouteLabel,
                            hasNonLocalRouting = out.snapshot.hasNonLocalRouting,
                        )
                        if (!out.snapshot.isFollower) {
                            return@withContext candidate
                        }
                        if (fallbackOnline == null) fallbackOnline = candidate
                    } else if (fallbackOnline == null) {
                        fallbackOnline = TargetSpeaker(sp.id, sp.baseUrl, sp.displayName, sp.displayName, false)
                    }
                }
                fallbackOnline
            }
            if (resolved != null) {
                lastResolved = resolved
                val tile = qsTile ?: return@launch
                tile.label = "Колонки"
                tile.state = if (resolved.hasNonLocalRouting) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = resolved.routeLabel.ifBlank { resolved.name }
                }
                tile.updateTile()
            }
        }
    }

    override fun onDestroy() {
        refreshJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private data class TargetSpeaker(
        val id: String,
        val baseUrl: String,
        val name: String,
        val routeLabel: String,
        val hasNonLocalRouting: Boolean,
    )

    companion object {
        @Volatile
        private var lastResolved: TargetSpeaker? = null

        fun requestRefresh(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                requestListeningState(appCtx, ComponentName(appCtx, OutputTileService::class.java))
            }
        }
    }
}
