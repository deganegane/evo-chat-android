package io.github.deganegane.evochat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Svakih ~15 min provjeri ima li EVO novih rezultata zakazanih zadataka i javi obavijest. */
class InboxJob : JobService() {
    companion object {
        private const val CH = "evo_inbox"
        fun schedule(c: Context) {
            val sp = c.getSharedPreferences("evo", Context.MODE_PRIVATE)
            if (sp.getLong("inboxSince", 0L) == 0L) sp.edit().putLong("inboxSince", System.currentTimeMillis()).apply()
            try {
                val js = c.getSystemService(JobScheduler::class.java)
                if (js.getPendingJob(77) != null) return
                js.schedule(JobInfo.Builder(77, ComponentName(c, InboxJob::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build())
            } catch (_: Exception) {
                // obavijesti o zadacima nisu kriticne: aplikacija mora raditi i bez njih
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try { check() } catch (_: Exception) {}
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = false

    private fun check() {
        val sp = getSharedPreferences("evo", Context.MODE_PRIVATE)
        val base = Prefs.server(this)
        val since = sp.getLong("inboxSince", System.currentTimeMillis())
        val c = URL("$base/api/inbox?since=$since").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        CookieManager.getInstance().getCookie(base)?.let { c.setRequestProperty("Cookie", it) }
        if (c.responseCode != 200) { c.disconnect(); return }
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        c.disconnect()
        val items = j.getJSONArray("items")
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Zakazani zadaci", NotificationManager.IMPORTANCE_DEFAULT))
        var last = since
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            last = maxOf(last, it.optLong("ts"))
            val open = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val text = it.optString("text")
            nm.notify(it.optString("id").hashCode(), Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("EVO: " + it.optString("title"))
                .setContentText(text.lineSequence().firstOrNull { l -> l.isNotBlank() } ?: "")
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
        }
        sp.edit().putLong("inboxSince", last).apply()
    }
}
