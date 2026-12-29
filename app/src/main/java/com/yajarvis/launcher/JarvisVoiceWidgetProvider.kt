package com.yajarvis.launcher

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Компактный виджет быстрого вызова Джарвиса с рабочего стола телефона:
 * открывает всплывающее окно голосового диалога поверх лаунчера.
 */
class JarvisVoiceWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val available = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AVAILABLE, true)
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context, id, available))
        }
    }

    companion object {
        private const val PREFS = "yajarvis_voice_widget"
        private const val KEY_AVAILABLE = "bridge_available"

        private fun buildViews(context: Context, id: Int, available: Boolean): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_jarvis)
            val intent = Intent(context, JarvisDialogActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(JarvisDialogActivity.EXTRA_AUTO_TRIGGER, true)
            }
            val pi = PendingIntent.getActivity(
                context,
                id,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.jarvisWidgetRoot, pi)
            views.setTextViewText(
                R.id.tvJarvisWidgetTitle,
                if (available) "Джарвис" else "Нет моста",
            )
            views.setFloat(R.id.jarvisWidgetRoot, "setAlpha", if (available) 1f else 0.55f)
            return views
        }

        fun refreshAll(context: Context, available: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AVAILABLE, available)
                .apply()
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, JarvisVoiceWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                mgr.updateAppWidget(id, buildViews(context, id, available))
            }
        }
    }
}
