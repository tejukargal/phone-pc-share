package com.pcshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Keeps the app's process running while the home screen is in the background and still connected to the PC.
 *
 * Without it, Android freezes the backgrounded app within seconds. The frozen app stops answering WebRTC
 * keep-alives, the PC drops the link, and coming back to the app means reconnecting ("Connecting…").
 * MainActivity starts this when it leaves the screen while connected, and stops it when the user comes back,
 * when the link closes, or after the background grace period.
 */
class KeepAliveService : Service() {
    companion object {
        private const val CH = "connection"
        private const val ID = 2
        private const val EXTRA_PC = "pc"
        private const val ACTION_STOP = "stop"
        @Volatile private var requested = false

        fun start(c: Context, pcName: String) {
            try {
                c.startForegroundService(Intent(c, KeepAliveService::class.java).putExtra(EXTRA_PC, pcName))
                requested = true
            } catch (_: Exception) { /* not allowed right now: the app just reconnects when reopened */ }
        }

        /**
         * Stopping a service with stopService() before it has called startForeground() crashes the app, and a
         * quick leave-and-return can do exactly that. So stop by sending it a STOP command instead: it always
         * calls startForeground() first, then removes itself (the notification never gets a chance to show).
         */
        fun stop(c: Context) {
            if (!requested) return
            requested = false
            val i = Intent(c, KeepAliveService::class.java).setAction(ACTION_STOP)
            try { c.startService(i) } catch (_: Exception) { c.stopService(i) } // in the background it's long started
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Connection to PC", NotificationManager.IMPORTANCE_LOW))
        val pc = intent?.getStringExtra(EXTRA_PC) ?: "your PC"
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Connected to $pc")
            .setContentText("Stays connected for a few minutes so you can switch back instantly.")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .build()
        startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent?.action == ACTION_STOP) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        return START_NOT_STICKY
    }
}
