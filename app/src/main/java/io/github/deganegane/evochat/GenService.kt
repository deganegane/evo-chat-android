package io.github.deganegane.evochat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Dok EVO pise odgovor, ova usluga ga prati (i kad je aplikacija zatvorena)
 * i javi obavijest "EVO je odgovorio" kad je gotov.
 */
class GenService : Service() {

    private data class Job(val id: String, val title: String, val base: String, val started: Long = System.currentTimeMillis())

    companion object {
        private const val CH_RUN = "evo_run"
        private const val CH_DONE = "evo_done"
        private const val ID_RUN = 1
        private const val EXTRA_ID = "id"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_BASE = "base"
        private const val ACTION_FINISH = "finish"

        fun start(c: Context, base: String, id: String, title: String) {
            val i = Intent(c, GenService::class.java)
                .putExtra(EXTRA_ID, id).putExtra(EXTRA_TITLE, title).putExtra(EXTRA_BASE, base)
            try { c.startForegroundService(i) } catch (_: Exception) {}
        }

        fun finish(c: Context, id: String) {
            try { c.startService(Intent(c, GenService::class.java).setAction(ACTION_FINISH).putExtra(EXTRA_ID, id)) } catch (_: Exception) {}
        }

        fun clearDoneNotifications(c: Context) {
            c.getSystemService(NotificationManager::class.java).activeNotifications
                .filter { it.notification.channelId == CH_DONE }
                .forEach { c.getSystemService(NotificationManager::class.java).cancel(it.id) }
        }
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val askedApproval = HashSet<String>()
    @Volatile private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RUN, "EVO piše odgovor", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Gotovi odgovori", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_FINISH) {
            intent.getStringExtra(EXTRA_ID)?.let { jobs.remove(it) }
            if (jobs.isEmpty()) stopNow()
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_ID)
        if (id != null) jobs[id] = Job(id, intent.getStringExtra(EXTRA_TITLE) ?: "EVO", intent.getStringExtra(EXTRA_BASE) ?: Prefs.server(this))
        startForeground(ID_RUN, runningNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (jobs.isEmpty()) { stopNow(); return START_NOT_STICKY }
        if (worker?.isAlive != true) worker = Thread({ loop() }, "evo-poll").apply { start() }
        return START_NOT_STICKY
    }

    private fun stopNow() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun runningNotification(): Notification {
        val b = Notification.Builder(this, CH_RUN)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("EVO piše odgovor…")
            .setContentText(jobs.values.firstOrNull()?.title ?: "")
            .setOngoing(true)
            .setContentIntent(openAppIntent())
        if (android.os.Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    private fun loop() {
        while (jobs.isNotEmpty()) {
            for (job in jobs.values.toList()) {
                val st = poll(job)
                val appr = st?.optString("approval") ?: ""
                if (appr.isNotEmpty() && !MainActivity.inForeground && askedApproval.add(job.id)) {
                    getSystemService(NotificationManager::class.java).notify(("a" + job.id).hashCode(),
                        Notification.Builder(this, CH_DONE)
                            .setSmallIcon(R.drawable.ic_notif)
                            .setContentTitle("EVO čeka tvoje odobrenje")
                            .setContentText(appr)
                            .setAutoCancel(true)
                            .setContentIntent(openAppIntent())
                            .build())
                } else if (appr.isEmpty()) askedApproval.remove(job.id)
                val tooOld = System.currentTimeMillis() - job.started > 45 * 60_000
                if (st != null && (st.optBoolean("done") || st.optBoolean("gone")) || tooOld) {
                    jobs.remove(job.id)
                    if (!MainActivity.inForeground && st != null && !st.optBoolean("gone")) notifyDone(job, st)
                }
            }
            if (jobs.isEmpty()) break
            try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
        }
        stopNow()
    }

    private fun poll(job: Job): JSONObject? = try {
        val c = URL("${job.base}/api/gen/${job.id}/status").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        CookieManager.getInstance().getCookie(job.base)?.let { c.setRequestProperty("Cookie", it) }
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "{}"
        c.disconnect()
        when (code) {
            200 -> JSONObject(body)
            404 -> JSONObject().put("gone", true)
            else -> null
        }
    } catch (_: Exception) { null }

    private fun notifyDone(job: Job, st: JSONObject) {
        val err = st.optString("error")
        val text = st.optString("text")
            .replace(Regex("```[\\s\\S]*?```"), "[kod]")
            .replace(Regex("[*#`>_]"), "")
            .replace(Regex("\\[(.*?)]\\(.*?\\)"), "$1")
            .trim()
        val preview = if (err.isNotEmpty()) err else text.take(600)
        val n = Notification.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(if (err.isNotEmpty()) "EVO: greška" else "EVO je odgovorio")
            .setContentText(preview.lineSequence().firstOrNull { it.isNotBlank() } ?: job.title)
            .setStyle(Notification.BigTextStyle().bigText(preview).setSummaryText(job.title))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        getSystemService(NotificationManager::class.java).notify(job.id.hashCode(), n)
    }
}
