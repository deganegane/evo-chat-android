package io.github.deganegane.evochat

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Widget "Pitaj EVO" s tipkom za glasovni upit. */
class AskWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, mgr: AppWidgetManager, ids: IntArray) {
        fun pi(action: String, code: Int) = PendingIntent.getActivity(
            c, code, Intent(c, MainActivity::class.java).setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val v = RemoteViews(c.packageName, R.layout.widget_ask).apply {
            setOnClickPendingIntent(R.id.bar, pi(MainActivity.ACTION_ASK, 1))
            setOnClickPendingIntent(R.id.mic, pi(MainActivity.ACTION_VOICE, 2))
        }
        ids.forEach { mgr.updateAppWidget(it, v) }
    }
}
