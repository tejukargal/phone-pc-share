package com.pcshare.app

import android.Manifest
import android.app.Activity
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlin.concurrent.thread

/** Home screen: pairing, sending, and receiving from the PC while it's open. */
class MainActivity : Activity() {
    companion object {
        private const val PICK_FILES = 2
        const val SITE_URL = "https://tejukargal.github.io/phone-pc-share/"
    }

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout
    private lateinit var root: ScrollView
    private var backdrop = 0
    private var backdropAnim: ValueAnimator? = null
    private val version by lazy { try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" } }
    private val main = Handler(Looper.getMainLooper())

    // connection used to receive from the PC while this screen is visible
    private var link: PeerLink? = null
    private var started = false
    private var receiving = false
    private var state = "idle"          // idle | connecting | online | offline
    private var stateMsg = ""

    private data class Received(val name: String, val size: Long, var got: Long = 0, var status: String = "receiving", var uri: Uri? = null)
    private val received = mutableListOf<Received>()
    private var pcText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        content = ui.column(16, 12)
        backdrop = ui.bg
        root = ScrollView(this).apply { addView(content); isFillViewport = true; clipToPadding = false; setBackgroundColor(backdrop) }
        ui.edgeToEdge(root)
        setContentView(root)
        render()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    // Leaving the app (home, another app, screen off) keeps the PC connection open for a while, so coming
    // back shows "Connected" straight away instead of making a fresh connection. If the app stays in the
    // background longer than this, the connection is closed to save battery.
    private val backgroundGrace = 5 * 60_000L
    private val closeInBackground = Runnable {
        if (started) return@Runnable
        if (receiving) { scheduleBackgroundClose(); return@Runnable } // finish the file first
        link?.close(); link = null; state = "idle"
        KeepAliveService.stop(this)
    }

    private fun scheduleBackgroundClose() {
        main.removeCallbacks(closeInBackground)
        main.postDelayed(closeInBackground, backgroundGrace)
    }

    override fun onStart() {
        super.onStart()
        started = true
        main.removeCallbacks(closeInBackground)
        // Still connected from before: keep it (no loader). Otherwise make one fresh attempt.
        if (link?.closed == false) render() else connect()
    }

    // Android freezes a backgrounded app within seconds, which would drop the PC link. While connected, a
    // foreground service (with a quiet notification) keeps the app running during the grace period.
    // Started in onPause because the app is still in the foreground there, so Android allows it.
    override fun onPause() {
        super.onPause()
        if (link?.closed == false) KeepAliveService.start(this, Pairing.name(this))
    }

    override fun onResume() {
        super.onResume()
        KeepAliveService.stop(this)
    }

    override fun onStop() {
        super.onStop()
        started = false
        scheduleBackgroundClose()
    }

    override fun onDestroy() {
        main.removeCallbacks(closeInBackground)
        KeepAliveService.stop(this)
        link?.close(); link = null
        super.onDestroy()
    }

    // ---------- connection ----------

    /** One connection attempt. There are no automatic retries: if it fails, the user taps Connect. */
    private fun connect() {
        val id = Pairing.id(this) ?: return
        if (link?.closed == false) return
        val l = PeerLink(this, id, listener)
        link = l
        setState("connecting", "")
        thread {
            try {
                val name = l.connect()
                Pairing.saveName(this, name)
                main.post { if (link === l) setState("online", "") }
            } catch (_: Exception) { /* onClosed reports it */ }
        }
    }

    private val listener = object : PeerLink.Listener {
        override fun onClosed(reason: String) = main.post {
            android.util.Log.i("PCShare", "link closed (started=$started): $reason")
            receiving = false
            if (link?.closed != true) return@post
            link = null
            if (!started) { KeepAliveService.stop(this@MainActivity); return@post }
            setState("offline", reason)
        }.let { }

        override fun onText(text: String) = main.post { pcText = text; render() }.let { }

        override fun openSink(name: String, size: Long, mime: String) = DownloadSink.open(this@MainActivity, name, mime)

        override fun onRecvStart(name: String, size: Long) = main.post {
            receiving = true; received.add(0, Received(name, size)); render()
        }.let { }

        override fun onRecvProgress(name: String, got: Long, size: Long) = main.post {
            received.firstOrNull { it.name == name && it.status == "receiving" }?.got = got; render()
        }.let { }

        override fun onRecvDone(name: String, ok: Boolean, uri: Uri?) = main.post {
            receiving = false
            received.firstOrNull { it.name == name && it.status == "receiving" }?.apply {
                status = if (ok) "saved" else "failed"; this.uri = uri; got = size
            }
            render()
        }.let { }
    }

    private fun setState(s: String, msg: String) { state = s; stateMsg = msg; render() }

    // ---------- screen ----------

    private fun render() {
        content.removeAllViews()
        val paired = Pairing.id(this) != null
        val tone = ui.tone(if (paired) state else "unpaired")
        setBackdrop(tone.soft)

        // header: logo, name + compact version, and (when paired) the connection status
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40))
        }
        val name = ui.row(8, ui.title("Phone PC Share", 19f))
        if (version.isNotEmpty()) name.addView(ui.badge("v$version", ui.muted, ui.card).apply {
            textSize = 11f; setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(3))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ui.dp(8) })
        content.addView(ui.row(12, logo, name).apply { setPadding(0, ui.dp(8), 0, ui.dp(16)) })

        content.addView(if (paired) pcCard() else pairCard())
        if (paired) {
            content.addView(sendCard())
            content.addView(fromPcCard())
        }
        content.addView(linkCard())
        content.addView(ui.body("Made with ❤️ by Thejaraj R", ui.text, 14f).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, ui.dp(8), 0, ui.dp(16))
        })
    }

    /** The PC app's web address: share it to the PC, or open it here to turn this phone into a receiver. */
    private fun linkCard() = ui.card().apply {
        addView(ui.label("PC app link"))
        addView(ui.body("Open this link in Chrome on your PC (no install needed), or install the Chrome extension. " +
            "It shows the QR code you scan with this app.", ui.text, 14f))
        // The address itself, styled as a link: tap opens it, long-press copies it.
        addView(TextView(this@MainActivity).apply {
            text = SITE_URL.removePrefix("https://").trimEnd('/')
            textSize = 15f; setTextColor(ui.accent); paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = ui.shape(ui.accentSoft, 12); setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
            setOnClickListener { openSite() }
            setOnLongClickListener { copy(SITE_URL); true }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = ui.dp(12) })
        val buttons = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(ui.primary("Share link") { shareSite() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ui.secondary("Open here") { openSite() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ui.dp(10) })
        }
        addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = ui.dp(12) })
        addView(ui.body("Share link: send it to your PC (WhatsApp, email, Nearby Share…) and open it there.\n" +
            "Open here: opens it in this phone's browser. It shows this phone's own QR code, so another phone or PC " +
            "can scan it and send files to this phone. Keep that page open while receiving.", ui.muted, 13f)
            .apply { setPadding(0, ui.dp(12), 0, 0) })
    }

    private fun openSite() {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SITE_URL))) } catch (_: Exception) { toast("No browser found") }
    }

    private fun shareSite() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Phone PC Share")
            .putExtra(Intent.EXTRA_TEXT, "Open Phone PC Share on your PC (in Chrome) to share files with your phone: $SITE_URL")
        startActivity(Intent.createChooser(send, "Send the PC link to…"))
    }

    private fun pairCard() = ui.card().apply {
        addView(ui.label("Pair with your PC"))
        addView(ui.body("1.  On the PC, open Phone PC Share: the Chrome extension, or the website in Chrome.\n" +
            "2.  Scan the QR code it shows.\n\nYou only need to do this once."))
        addView(ui.wide(ui.primary("Scan QR code") { scan() }, 16))
        addView(ui.wide(ui.secondary("Enter pairing code") { enterCode() }))
    }

    private fun statusWord() = when (state) {
        "online" -> "Connected"
        "connecting" -> "Connecting"
        "offline" -> "Disconnected"
        else -> "Not connected"
    }

    /** Fades the screen backdrop to the colour of the current connection state. */
    private fun setBackdrop(color: Int) {
        if (color == backdrop) return
        backdropAnim?.cancel()
        backdropAnim = ValueAnimator.ofArgb(backdrop, color).apply {
            duration = 300
            addUpdateListener { root.setBackgroundColor(it.animatedValue as Int) }
            start()
        }
        backdrop = color
    }

    private fun pcCard() = ui.card().apply {
        val tone = ui.tone(state)
        // The card's border takes the state colour, so the status reads at a glance.
        background = ui.shape(ui.card, 18).apply { setStroke(ui.dp(2), tone.strong) }
        val label = ui.label("Your PC").apply { setPadding(0, 0, 0, 0) }
        val top = ui.row(8, label, ui.statusPill(statusWord(), tone))
        (label.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
        addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = ui.dp(6) })
        addView(ui.title(Pairing.name(this@MainActivity), 22f))
        when (state) {
            "online" -> {
                addView(ui.body("Connected and ready to share", tone.strong, 15f).apply { setPadding(0, ui.dp(4), 0, 0) })
                addView(ui.row(4,
                    ui.flat("Change PC") { scan() },
                    ui.flat("Unpair", ui.danger) { unpair() }).apply { setPadding(0, ui.dp(8), 0, 0) })
            }
            "connecting" -> {
                // No buttons while connecting, so a second attempt can't be started on top of this one.
                val spinner = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleSmall).apply {
                    indeterminateTintList = ColorStateList.valueOf(tone.strong)
                }
                addView(ui.row(10, spinner, ui.body("Connecting to your PC…", tone.strong, 15f)).apply { setPadding(0, ui.dp(8), 0, ui.dp(2)) })
            }
            else -> {
                // Disconnected: no automatic retries. Say what happened and offer Reconnect / Scan QR code.
                addView(ui.body(if (state == "offline") "PC disconnected" else "Not connected", tone.strong, 16f).apply {
                    typeface = android.graphics.Typeface.DEFAULT_BOLD; setPadding(0, ui.dp(6), 0, 0)
                })
                if (state == "offline" && stateMsg.isNotEmpty()) addView(ui.body(stateMsg, ui.muted, 13f))
                addView(ui.body("Open Phone PC Share on your PC (Chrome extension or website), then tap Reconnect.",
                    ui.text, 14f).apply { setPadding(0, ui.dp(8), 0, 0) })
                val buttons = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val reconnect = ui.primary("Reconnect") { link?.close(); link = null; connect() }
                    val rescan = ui.secondary("Scan QR code") { scan() }
                    addView(reconnect, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(rescan, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ui.dp(10) })
                }
                addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = ui.dp(14) })
                addView(ui.row(4, ui.flat("Unpair", ui.danger) { unpair() }).apply { setPadding(0, ui.dp(6), 0, 0) })
            }
        }
    }

    private fun sendCard() = ui.card().apply {
        addView(ui.label("Send to PC"))
        addView(ui.body("Or in any app: tap Share → Send to PC.", ui.muted, 14f))
        addView(ui.wide(ui.primary("Choose files") { pickFiles() }, 14))
        addView(ui.wide(ui.secondary("Send text or a link") { sendTextDialog() }))
    }

    private fun fromPcCard() = ui.card().apply {
        addView(ui.label("From your PC"))
        val text = pcText
        if (text != null) {
            addView(TextView(this@MainActivity).apply {
                this.text = text; textSize = 15f; setTextColor(ui.text); setTextIsSelectable(true)
                background = ui.shape(ui.bg, 12); setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10)); maxLines = 10
            })
            val isUrl = Regex("""^https?://\S+$""").matches(text.trim())
            val r = ui.row(4, ui.flat("Copy") { copy(text) })
            if (isUrl) r.addView(ui.flat("Open link") { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text.trim()))) })
            addView(r)
        }
        if (received.isEmpty() && text == null) {
            addView(ui.body("Files and text you send from the PC show up here while this screen is open. " +
                "Files are saved in Downloads/${DownloadSink.FOLDER}.", ui.muted, 14f))
        }
        for (f in received) addView(fileRow(f))
    }

    private fun fileRow(f: Received): View {
        val info = ui.column().apply {
            addView(ui.oneLine(f.name))
            val meta = when (f.status) {
                "receiving" -> "${fmtSize(f.size)} · ${if (f.size > 0) f.got * 100 / f.size else 0}%"
                "saved" -> "${fmtSize(f.size)} · Saved · tap to open"
                else -> "${fmtSize(f.size)} · Failed"
            }
            addView(ui.body(meta, if (f.status == "failed") ui.danger else ui.muted, 12f))
        }
        return ui.row(12, ui.fileIcon(f.name), info).apply {
            setPadding(0, ui.dp(10), 0, 0)
            (info.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
            if (f.uri != null) setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(f.uri, contentResolver.getType(f.uri!!))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (e: Exception) { toast("No app can open this file") }
            }
        }
    }

    // ---------- actions ----------

    private fun scan() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { code -> pairWith(code.rawValue ?: "") }
            .addOnFailureListener { e -> toast("Scanner unavailable (${e.message}). Use “Enter pairing code”.") }
    }

    private fun enterCode() {
        val input = EditText(this).apply {
            hint = "pcs-… or the pairing link"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = ui.column(20, 8).apply { addView(input) }
        AlertDialog.Builder(this).setTitle("Pairing code")
            .setMessage("On the PC page, tap “Copy link” and paste it here, or type the code shown under the QR code.")
            .setView(box)
            .setPositiveButton("Pair") { _, _ -> pairWith(input.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun pairWith(text: String) {
        val id = Pairing.parse(text) ?: return toast("That isn't a Phone PC Share code.")
        link?.close(); link = null
        received.clear(); pcText = null
        Pairing.save(this, id, "your PC")
        render()
        connect()
    }

    private fun unpair() {
        AlertDialog.Builder(this).setTitle("Unpair this PC?")
            .setMessage("You'll need to scan its QR code again to send files to it.")
            .setPositiveButton("Unpair") { _, _ ->
                link?.close(); link = null; Pairing.clear(this); state = "idle"; received.clear(); pcText = null; render()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun pickFiles() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK_FILES)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FILES || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri }
        if (uris.isEmpty()) data.data?.let { uris += it }
        if (uris.isEmpty()) return
        // Reuse the share screen so picking here looks the same as sharing from another app.
        startActivity(Intent(this, ShareActivity::class.java).apply {
            action = Intent.ACTION_SEND_MULTIPLE
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newRawUri("", uris[0]).also { c -> uris.drop(1).forEach { c.addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun sendTextDialog() {
        val clip = (getSystemService(ClipboardManager::class.java)?.primaryClip?.getItemAt(0)?.coerceToText(this))?.toString()
        val input = EditText(this).apply {
            hint = "Text or link"; minLines = 3; gravity = android.view.Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            if (!clip.isNullOrBlank()) setText(clip)
        }
        val box = ui.column(20, 8).apply { addView(input, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        AlertDialog.Builder(this).setTitle("Send text to PC").setView(box)
            .setPositiveButton("Send") { _, _ ->
                val value = input.text.toString()
                if (value.isNotBlank()) sendText(value)
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun sendText(value: String) {
        val id = Pairing.id(this) ?: return
        val current = link
        thread {
            val err = try {
                if (current != null && !current.closed && state == "online") current.sendText(value)
                else PeerLink(this, id).use { it.connect(); it.sendText(value) }
                null
            } catch (e: Exception) { e.message }
            main.post { toast(err ?: "Sent to PC ✓") }
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("text", text))
        toast("Copied")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
