package app.fastgrab.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.fastgrab.MainActivity
import app.fastgrab.PlayerActivity
import app.fastgrab.R
import app.fastgrab.engine.Stage
import app.fastgrab.ui.Tab
import app.fastgrab.ui.formatBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Keeps downloads alive while the app is in the background. The queue itself is in [Downloads]. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private var lastStartId = 0
    private var lastText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fastgrab:download")
            .apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "fastgrab:download")
            .apply { setReferenceCounted(false) }
        scope.launch {
            combine(Downloads.items, Downloads.live) { items, live -> items to live }.collect { (items, live) ->
                val running = items.count { it.state == State.RUNNING }
                val waiting = items.count { it.state == State.QUEUED }
                keepAwake(running > 0)
                if (lastStartId == 0) return@collect // Not in the foreground yet.
                if (running + waiting == 0) {
                    ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelfResult(lastStartId)
                } else {
                    show(running, waiting, live)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        ServiceCompat.startForeground(
            this, Notifications.ONGOING_ID,
            Notifications.ongoing(this, "Starting…", "", -1),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        lastText = ""
        if (intent?.action == ACTION_PAUSE_ALL) Downloads.pauseAll()
        val items = Downloads.items.value
        val running = items.count { it.state == State.RUNNING }
        val waiting = items.count { it.state == State.QUEUED }
        if (running + waiting == 0) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
        } else {
            show(running, waiting, Downloads.live.value)
        }
        // If Android has to close the app for memory, it starts this again and the queue continues.
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        keepAwake(false)
        super.onDestroy()
    }

    private fun show(running: Int, waiting: Int, live: Map<Long, Live>) {
        val speed = live.values.sumOf { it.speed }
        val done = live.values.sumOf { it.progress.downloaded }
        val total = live.values.sumOf { maxOf(it.progress.total, 0) }
        val known = live.isNotEmpty() && live.values.all { it.progress.total > 0 }
        val finishing = live.isNotEmpty() && live.values.all { it.progress.stage == Stage.FINISHING }
        val percent = when {
            finishing -> live.values.minOf { (it.progress.step * 100).toInt() }
            known -> (done * 100 / total).toInt().coerceIn(0, 100)
            else -> -1
        }
        val title = when {
            finishing -> if (running == 1) "Finishing 1 file" else "Finishing $running files"
            running == 0 -> "Waiting for a connection"
            running == 1 -> "Downloading 1 file"
            else -> "Downloading $running files"
        }
        val text = listOfNotNull(
            if (percent >= 0) "$percent%" else null,
            if (speed > 0) "${formatBytes(speed)}/s" else null,
            if (waiting > 0 && running > 0) "$waiting waiting" else null,
        ).joinToString(" · ")
        if (title + text == lastText) return
        lastText = title + text
        getSystemService(NotificationManager::class.java)
            .notify(Notifications.ONGOING_ID, Notifications.ongoing(this, title, text, percent))
    }

    /** Held only while bytes are moving. Waiting for Wi-Fi costs almost nothing. */
    private fun keepAwake(on: Boolean) {
        if (on) {
            if (!wakeLock.isHeld) wakeLock.acquire(12 * 60 * 60 * 1000L)
            if (!wifiLock.isHeld) wifiLock.acquire()
        } else {
            if (wakeLock.isHeld) wakeLock.release()
            if (wifiLock.isHeld) wifiLock.release()
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "app.fastgrab.PAUSE_ALL"
    }
}

object Notifications {
    const val ONGOING_ID = 1
    private const val ONGOING = "ongoing"
    private const val FINISHED = "finished"

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java).also {
            it.createNotificationChannels(
                listOf(
                    NotificationChannel(ONGOING, "Active downloads", NotificationManager.IMPORTANCE_LOW),
                    NotificationChannel(FINISHED, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT),
                ),
            )
        }

    private fun openApp(context: Context, tab: Tab): PendingIntent = PendingIntent.getActivity(
        context, 10 + tab.ordinal, MainActivity.intent(context, tab),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun ongoing(context: Context, title: String, text: String, percent: Int): Notification {
        manager(context)
        val pause = PendingIntent.getService(
            context, 1,
            Intent(context, DownloadService::class.java).setAction(DownloadService.ACTION_PAUSE_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, ONGOING)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, maxOf(percent, 0), percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context, Tab.DOWNLOADING))
            .addAction(R.drawable.ic_pause, "Pause all", pause)
            .build()
    }

    fun finished(context: Context, item: DownloadItem) {
        val notification = NotificationCompat.Builder(context, FINISHED)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(item.title)
            .setContentText(if (item.content == Content.OTHER) "Saved in Download/FastGrab" else "Tap to play")
            .setAutoCancel(true)
            .setContentIntent(
                if (item.content == Content.OTHER) openApp(context, Tab.FILES)
                else PendingIntent.getActivity(
                    context, item.id.hashCode(), PlayerActivity.intent(context, item.id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
        // Does nothing when the person has not allowed notifications.
        manager(context).notify(item.id.toString(), 2, notification)
    }
}
