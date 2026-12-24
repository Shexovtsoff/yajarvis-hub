package com.yajarvis.launcher

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object UpdateNotifier {
    private const val CHANNEL_ID = "yajarvis_updates"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Обновления колонок",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Уведомления, когда на колонке YaJarvis можно обновить ядро или плагин."
        }
        mgr.createNotificationChannel(ch)
    }

    fun handleUpdates(
        context: Context,
        store: SecretStore,
        speaker: SpeakerItem,
        info: SpeakerUpdateInfo,
    ) {
        val coreSig = info.coreUpdateVersion
        if (coreSig.isEmpty()) {
            store.setLastNotified("core", speaker.id, "")
        } else if (store.notifyCoreUpdates && store.getLastNotified("core", speaker.id) != coreSig) {
            store.setLastNotified("core", speaker.id, coreSig)
            val label = if (coreSig == "новая") "доступна новая версия ядра" else "можно обновить ядро до $coreSig"
            notifySpeaker(
                context = context,
                speaker = speaker,
                notifId = (speaker.id + ":core").hashCode(),
                title = "${speaker.displayName}: обновление ядра",
                text = "На колонке $label. Нажмите, чтобы открыть панель.",
            )
        }

        val sortedPlugins = info.pluginUpdates.sortedBy { it.id }
        val pluginsSig = sortedPlugins.joinToString(",") { "${it.id}@${it.latestVersion}" }
        if (pluginsSig.isEmpty()) {
            store.setLastNotified("plugins", speaker.id, "")
        } else if (store.notifyPluginUpdates && store.getLastNotified("plugins", speaker.id) != pluginsSig) {
            store.setLastNotified("plugins", speaker.id, pluginsSig)
            val summary = sortedPlugins.take(3).joinToString(", ") { "${it.name} (${it.latestVersion})" }
            val more = if (sortedPlugins.size > 3) " и ещё ${sortedPlugins.size - 3}" else ""
            val title = if (sortedPlugins.size == 1) {
                "${speaker.displayName}: можно обновить плагин"
            } else {
                "${speaker.displayName}: можно обновить плагины (${sortedPlugins.size})"
            }
            notifySpeaker(
                context = context,
                speaker = speaker,
                notifId = (speaker.id + ":plugins").hashCode(),
                title = title,
                text = "$summary$more. Нажмите, чтобы открыть панель.",
            )
        }
    }

    private fun notifySpeaker(
        context: Context,
        speaker: SpeakerItem,
        notifId: Int,
        title: String,
        text: String,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val openIntent = Intent(context, SpeakerWebActivity::class.java)
            .putExtra(SpeakerWebActivity.EXTRA_ID, speaker.id)
            .putExtra(SpeakerWebActivity.EXTRA_URL, speaker.baseUrl)
            .putExtra(SpeakerWebActivity.EXTRA_TITLE, speaker.displayName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ring)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setColor(ContextCompat.getColor(context, R.color.yj_acc))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }
}
