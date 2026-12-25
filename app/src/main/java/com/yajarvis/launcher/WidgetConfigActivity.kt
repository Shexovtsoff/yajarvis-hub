package com.yajarvis.launcher

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class WidgetConfigActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        val store = SecretStore(this)
        val saved = store.loadSavedSpeakers()
        if (saved.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Нет сохранённых колонок")
                .setMessage("Сначала откройте YaJarvis Hub и найдите колонку в сети.")
                .setPositiveButton("Закрыть") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }

        val labels = saved.map { "${it.displayName} (${it.ip}:${it.port})" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Выберите колонку для виджета")
            .setItems(labels) { _, which ->
                val chosen = saved[which]
                store.setWidgetSpeakerId(appWidgetId, chosen.id)
                val resultValue = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                setResult(RESULT_OK, resultValue)
                val appCtx = applicationContext
                val widgetId = appWidgetId
                scope.launch {
                    YaJarvisWidgetProvider.refreshWidget(
                        appCtx,
                        AppWidgetManager.getInstance(appCtx),
                        widgetId,
                    )
                    finish()
                }
            }
            .setNegativeButton("Отмена") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
