package app.ytprojector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import app.ytprojector.core.LanAddress
import app.ytprojector.core.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Keeps the web server alive while the phone is locked or another app is in front. */
class ServerService : Service() {
    private val app get() = application as App
    private val scope = CoroutineScope(Job() + Dispatchers.Default)
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytprojector:stream").apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ytprojector:stream").apply { setReferenceCounted(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Web server", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, NOTIFICATION, notification(app.controller.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        when (intent?.action) {
            ACTION_TOGGLE -> app.player.toggle()
            ACTION_NEXT -> app.player.next()
            ACTION_QUIT -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (!started) {
            started = true
            startServer()
        }
        return START_STICKY
    }

    private fun startServer() {
        val port = try {
            app.webApp.start(8080..8089)
        } catch (e: Exception) {
            app.serverStatus.value = ServerStatus.Failed(e.message ?: "unknown error")
            stopSelf()
            return
        }
        scope.launch {
            while (true) {
                app.serverStatus.value = ServerStatus.Running(port, LanAddress.find())
                app.controller.checkTvTimeout()
                delay(2_000)
            }
        }
        // Refresh the notification and locks only when something they depend on changes.
        scope.launch {
            combine(app.controller.state, app.player.state) { p, list ->
                listOf(p.media?.id, p.pending, p.playing, p.error, list.hasNext)
            }.distinctUntilChanged().collect {
                val state = app.controller.state.value
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
                if (state.playing) { // also while the next video is being looked up
                    wakeLock.acquire(12 * 60 * 60 * 1000L)
                    wifiLock.acquire()
                } else {
                    wakeLock.release()
                    wifiLock.release()
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        app.controller.stop()
        app.webApp.stop()
        if (app.serverStatus.value !is ServerStatus.Failed) app.serverStatus.value = ServerStatus.Starting
        wakeLock.release()
        wifiLock.release()
        super.onDestroy()
    }

    private fun notification(state: PlayerState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tv)
            .setContentTitle(state.media?.request?.title ?: state.pending?.title ?: "Ready to play")
            .setContentText(when {
                state.error != null -> state.error
                state.pending != null -> "Loading…"
                state.media == null -> "The TV page is available"
                state.playing -> "Playing on TV"
                else -> "Paused"
            })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (state.media != null) {
            builder.addAction(if (state.playing) action(R.drawable.ic_pause, "Pause", ACTION_TOGGLE) else action(R.drawable.ic_play, "Play", ACTION_TOGGLE))
        }
        if (state.media != null || state.pending != null) {
            if (app.player.state.value.hasNext) builder.addAction(action(R.drawable.ic_next, "Next", ACTION_NEXT))
        }
        return builder.addAction(action(R.drawable.ic_stop, "Turn off", ACTION_QUIT)).build()
    }

    private fun action(icon: Int, title: String, action: String): Notification.Action {
        val intent = PendingIntent.getService(
            this, 0, Intent(this, ServerService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), title, intent).build()
    }

    companion object {
        private const val CHANNEL = "server"
        private const val NOTIFICATION = 1
        private const val ACTION_TOGGLE = "toggle"
        private const val ACTION_NEXT = "next"
        private const val ACTION_QUIT = "quit"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ServerService::class.java))
        }
    }
}
