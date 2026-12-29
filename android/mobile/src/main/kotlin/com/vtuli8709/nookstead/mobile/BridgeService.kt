package com.vtuli8709.nookstead.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vtuli8709.nookstead.core.bridge.StreamBridgeServer
import com.vtuli8709.nookstead.core.merge.MergeEngine
import org.json.JSONObject

/**
 * Keeps the browser-extension bridge (127.0.0.1:47615) alive while the user
 * browses in Firefox. Android requires a foreground service for that, so the
 * ongoing notification is unavoidable.
 */
class BridgeService : Service() {
    private var bridge: StreamBridgeServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
            // Starting a foreground service can be refused by the system
            // (background restriction, missing type). Stop cleanly instead of
            // crashing the app with a ForegroundServiceStartNotAllowedException.
            stopSelf()
            return
        }
        val state = NooksteadState.get(this)
        bridge = StreamBridgeServer(
            appVersion = APP_VERSION,
            handler = object : StreamBridgeServer.Handler {
                override fun savedCount(): Int =
                    MergeEngine.alive(state.library.channels).size

                override fun library(): List<JSONObject> =
                    MergeEngine.alive(state.library.channels).map { channel ->
                        JSONObject()
                            .put("url", channel.url)
                            .put("title", channel.title)
                            .put("category", channel.category)
                            .put("health", channel.health?.state ?: "")
                    }

                override fun focus() {
                    startActivity(
                        Intent(this@BridgeService, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    )
                }

                override fun addStream(stream: JSONObject): Boolean =
                    state.addCapturedStreams(listOf(stream)) > 0

                override fun addStreams(streams: List<JSONObject>): Int =
                    state.addCapturedStreams(streams)
            }
        ).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /**
     * Android 14+: a dataSync foreground service is stopped by the system
     * after its time limit. Without this callback the process is killed with
     * a ForegroundServiceDidNotStopInTimeException (a crash on Android 15).
     */
    override fun onTimeout(startId: Int) {
        stopSelf(startId)
    }

    /** Android 15+ overload that also tells us which foreground type timed out. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onDestroy() {
        bridge?.stop()
        bridge = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Browser bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Receives streams captured by the browser extension"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Nookstead Player bridge")
            .setContentText("Waiting for streams from the browser extension")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "nookstead-bridge"
        private const val NOTIFICATION_ID = 47615

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}

/** Remembers whether the browser bridge should be running. */
object BridgePrefs {
    private const val NAME = "nookstead-bridge"
    private const val KEY_ON = "on"

    fun isOn(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    fun setOn(context: Context, on: Boolean) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
    }
}
