package com.pcshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors

/** Sends shared files to the PC one at a time in the background, with progress in a notification. */
class UploadService : Service() {
    companion object {
        const val EXTRA_URIS = "uris"
        const val EXTRA_NAMES = "names"
        const val EXTRA_SIZES = "sizes"
        private const val CH_PROGRESS = "progress"
        private const val CH_RESULT = "result"
        private const val ID_PROGRESS = 1
    }

    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Sending progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_RESULT, "Send results", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID_PROGRESS, progress("Connecting to your PC…", "", 0, true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val uris: List<Uri> = (if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableArrayListExtra(EXTRA_URIS)) ?: emptyList()
        val names = intent?.getStringArrayExtra(EXTRA_NAMES) ?: emptyArray()
        val sizes = intent?.getLongArrayExtra(EXTRA_SIZES) ?: LongArray(0)

        worker.execute {
            try {
                if (uris.isNotEmpty()) runBatch(uris, names, sizes)
            } finally {
                stopSelf(startId) // only stops if no newer batch is queued
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { worker.shutdownNow(); super.onDestroy() }

    private fun connect(pcId: String): PeerLink {
        val link = PeerLink(this, pcId)
        Pairing.saveName(this, link.connect())
        return link
    }

    private fun runBatch(uris: List<Uri>, names: Array<String>, sizes: LongArray) {
        val count = uris.size
        val pcId = Pairing.id(this) ?: return result("Couldn't send ${plural(count)}", "This phone isn't paired with a PC.")
        var link = try { connect(pcId) } catch (e: IOException) {
            return result("Couldn't send ${plural(count)}", e.message ?: "Connection failed")
        }
        val pc = link.pcName
        var sent = 0
        val failed = mutableListOf<String>()
        var lastError = ""

        try {
            for ((i, uri) in uris.withIndex()) {
                val name = names.getOrElse(i) { "file" }
                val label = if (count > 1) "${i + 1}/$count · $name" else name
                var ok = false
                for (attempt in 0..1) {
                    var tmp: File? = null
                    try {
                        if (link.closed) link = connect(pcId)    // the PC page may have reloaded: reconnect once
                        var size = sizes.getOrElse(i) { -1L }
                        val input: InputStream
                        if (size < 0) {
                            // Unknown length: copy first, because the PC needs the size up front.
                            tmp = File.createTempFile("send", ".tmp", cacheDir)
                            (contentResolver.openInputStream(uri) ?: throw FileNotFoundException(name)).use { src ->
                                tmp.outputStream().use { src.copyTo(it, 256 * 1024) }
                            }
                            size = tmp.length(); input = tmp.inputStream()
                        } else {
                            input = contentResolver.openInputStream(uri) ?: throw FileNotFoundException(name)
                        }
                        val t0 = System.currentTimeMillis()
                        var last = 0L
                        nm.notify(ID_PROGRESS, progress("Sending to $pc", label, 0, false))
                        ok = link.sendFile(input, name, size, contentResolver.getType(uri) ?: "") { done ->
                            val now = System.currentTimeMillis()
                            if (now - last > 400) {
                                last = now
                                val pct = if (size > 0) (done * 100 / size).toInt() else 100
                                val speed = done * 1000 / maxOf(now - t0, 100)
                                nm.notify(ID_PROGRESS, progress("Sending to $pc", "$label · $pct% · ${fmtSize(speed)}/s", pct, false))
                            }
                        }
                        if (!ok) lastError = "The PC couldn't save $name"
                        break
                    } catch (e: SecurityException) {
                        lastError = "No permission to read $name. Share it again."; break
                    } catch (e: FileNotFoundException) {
                        lastError = "Couldn't open $name"; break
                    } catch (e: IOException) {
                        lastError = e.message ?: "Connection lost"
                    } finally {
                        tmp?.delete()
                    }
                }
                if (ok) sent++ else failed += name
            }
        } finally {
            link.close()
        }

        if (failed.isEmpty()) result("Sent ${plural(sent)} to $pc ✓", names.take(count).joinToString(", "))
        else result(if (sent == 0) "Couldn't send ${plural(count)}" else "Sent $sent of $count files",
            "Failed: ${failed.joinToString(", ")}\n$lastError")
    }

    private fun plural(n: Int) = if (n == 1) "1 file" else "$n files"

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun progress(title: String, text: String, pct: Int, indeterminate: Boolean): Notification =
        Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text)
            .setProgress(100, pct, indeterminate).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openApp()).build()

    private fun result(title: String, text: String) {
        nm.notify((System.currentTimeMillis() % 100000).toInt() + 10,
            Notification.Builder(this, CH_RESULT)
                .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
                .setContentIntent(openApp()).build())
    }
}
