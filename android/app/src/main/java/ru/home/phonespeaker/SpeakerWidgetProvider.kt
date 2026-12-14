package ru.home.phonespeaker

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

/** Виджет на главном экране телефона: статус и кнопка «Включить/Стоп». */
class SpeakerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) update(context, manager, id)
    }

    companion object {
        /** Обновляет все виджеты после смены состояния воспроизведения. */
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, SpeakerWidgetProvider::class.java)
            )
            for (id in ids) update(context, manager, id)
        }

        private fun update(context: Context, manager: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_speaker)
            val playing = PlaybackService.running
            views.setTextViewText(
                R.id.widget_status,
                if (playing) "Звук идёт" else PlaybackService.status,
            )
            views.setTextViewText(R.id.widget_toggle, if (playing) "Стоп" else "Включить")
            val action = if (playing) PlaybackService.ACTION_STOP else PlaybackService.ACTION_START
            views.setOnClickPendingIntent(
                R.id.widget_toggle,
                PendingIntent.getService(
                    context,
                    1,
                    Intent(context, PlaybackService::class.java).setAction(action),
                    flags,
                ),
            )
            views.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(
                    context,
                    2,
                    Intent(context, MainActivity::class.java),
                    flags,
                ),
            )
            manager.updateAppWidget(id, views)
        }

        private val flags: Int
            get() = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else {
                    0
                })
    }
}
