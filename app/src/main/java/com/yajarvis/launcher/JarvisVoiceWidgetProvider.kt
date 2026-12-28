package com.yajarvis.launcher

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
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
        for (id in appWidgetIds) {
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
            appWidgetManager.updateAppWidget(id, views)
        }
    }
}
