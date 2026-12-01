package com.pcshare.app

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/** Opened from Android's Share menu ("Send to PC"). Shows what will be sent; sends after you tap Send. */
class ShareActivity : Activity() {
    data class Item(val uri: Uri, val name: String, val size: Long)

    private lateinit var ui: Ui
    private var items = listOf<Item>()
    private var text: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        items = readItems(intent)
        if (items.isEmpty()) {
            text = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))?.toString()?.takeIf { it.isNotBlank() }
        }
        if (items.isEmpty() && text == null) {
            Toast.makeText(this, "Nothing to send", Toast.LENGTH_SHORT).show()
            finish(); return
        }
        if (Pairing.id(this) == null) showNotPaired() else showConfirm()
    }

    /** A second share while this sheet is open: show the new items instead. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    private fun sheet() = ui.column(22, 20).apply { background = ui.shape(ui.card, 24) }

    private fun buttons(vararg b: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.END
        setPadding(0, ui.dp(18), 0, 0)
        b.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { if (i > 0) marginStart = ui.dp(10) })
        }
    }

    private fun showNotPaired() {
        val s = sheet()
        s.addView(ui.title("Send to PC"))
        s.addView(ui.body("This phone isn't paired with a PC yet. Open the app and scan the QR code shown on the PC.", ui.muted)
            .apply { setPadding(0, ui.dp(8), 0, 0) })
        s.addView(buttons(
            ui.secondary("Cancel") { finish() },
            ui.primary("Set up") { startActivity(Intent(this, MainActivity::class.java)); finish() }))
        setContentView(s)
    }

    private fun showConfirm() {
        val s = sheet()
        val title = when {
            items.isEmpty() -> "Send text to PC?"
            items.size == 1 -> "Send 1 file to PC?"
            else -> "Send ${items.size} files to PC?"
        }
        s.addView(ui.title(title))
        val sub = buildString {
            append("To ").append(Pairing.name(this@ShareActivity))
            if (items.size > 1 && items.all { it.size >= 0 }) append(" · ").append(fmtSize(items.sumOf { it.size }))
        }
        s.addView(ui.body(sub, ui.muted, 14f).apply { setPadding(0, ui.dp(4), 0, ui.dp(12)) })

        val body = ui.column()
        if (items.isNotEmpty()) {
            for (it in items) {
                val info = ui.column().apply {
                    addView(ui.oneLine(it.name))
                    addView(ui.body(fmtSize(it.size), ui.muted, 12f))
                }
                body.addView(ui.row(12, ui.fileIcon(it.name), info).apply {
                    setPadding(0, ui.dp(6), 0, ui.dp(6))
                    (info.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
                })
            }
        } else {
            body.addView(TextView(this).apply {
                text = this@ShareActivity.text; textSize = 15f; setTextColor(ui.text); maxLines = 12
                ellipsize = TextUtils.TruncateAt.END
                background = ui.shape(ui.bg, 12); setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            })
            body.addView(ui.body("This replaces the text in the PC's Shared text box.", ui.muted, 13f)
                .apply { setPadding(0, ui.dp(8), 0, 0) })
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.45).toInt()
        s.addView(object : ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }.apply { addView(body) })

        val status = ui.body("", ui.muted, 14f).apply { visibility = View.GONE; setPadding(0, ui.dp(10), 0, 0) }
        s.addView(status)
        lateinit var cancel: Button
        lateinit var send: Button
        cancel = ui.secondary("Cancel") { finish() }
        send = ui.primary("Send") {
            if (items.isNotEmpty()) sendFiles()
            else {
                send.isEnabled = false; cancel.isEnabled = false
                status.visibility = View.VISIBLE; status.setTextColor(ui.muted); status.text = "Connecting to your PC…"
                sendText(status, send, cancel)
            }
        }
        s.addView(buttons(cancel, send))
        setContentView(s)
    }

    private fun sendFiles() {
        val svc = Intent(this, UploadService::class.java).apply {
            putParcelableArrayListExtra(UploadService.EXTRA_URIS, ArrayList(items.map { it.uri }))
            putExtra(UploadService.EXTRA_NAMES, items.map { it.name }.toTypedArray())
            putExtra(UploadService.EXTRA_SIZES, items.map { it.size }.toLongArray())
            // Hand our read access to the shared files over to the upload service.
            clipData = ClipData.newRawUri("", items[0].uri).also { c -> items.drop(1).forEach { c.addItem(ClipData.Item(it.uri)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startForegroundService(svc)
        Toast.makeText(this, "Sending… progress is in the notification", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun sendText(status: TextView, send: Button, cancel: Button) {
        val value = text ?: return
        val id = Pairing.id(this) ?: return
        thread {
            val err = try {
                PeerLink(this, id).use { link ->
                    val name = link.connect()
                    Pairing.saveName(this, name)
                    link.sendText(value)
                }
                null
            } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            runOnUiThread {
                if (err == null) {
                    Toast.makeText(this, "Sent to PC ✓", Toast.LENGTH_SHORT).show(); finish()
                } else {
                    status.setTextColor(ui.danger); status.text = err
                    send.isEnabled = true; cancel.isEnabled = true; send.text = "Try again"
                }
            }
        }
    }

    // ---------- reading the share intent ----------

    private fun readItems(intent: Intent): List<Item> {
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> streamExtra(intent)?.let { uris += it }
            Intent.ACTION_SEND_MULTIPLE -> uris += streamListExtra(intent)
        }
        if (uris.isEmpty()) intent.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { uris += it } }
        return uris.distinct().map { describe(it) }
    }

    private fun streamExtra(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)

    private fun streamListExtra(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()

    private fun describe(uri: Uri): Item {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) {}
        if (uri.scheme == "file") uri.path?.let { File(it) }?.let { f ->
            if (name == null) name = f.name
            if (size < 0 && f.isFile) size = f.length()
        }
        var n = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        if (!n.contains('.')) {
            contentResolver.getType(uri)?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }?.let { n = "$n.$it" }
        }
        // Size 0 from a provider usually means "unknown"; the service measures it before sending.
        return Item(uri, n, if (size == 0L) -1L else size)
    }
}
