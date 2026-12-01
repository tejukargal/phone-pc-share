package com.pcshare.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap

/** The PC this phone is paired with: its PeerJS id (from the QR code) and last known name. */
object Pairing {
    private const val PREFS = "pairing2"

    fun id(ctx: Context): String? = prefs(ctx).getString("id", null)
    fun name(ctx: Context): String = prefs(ctx).getString("name", null) ?: "your PC"

    fun save(ctx: Context, id: String, name: String? = null) {
        prefs(ctx).edit().putString("id", id).apply { if (name != null) putString("name", name) }.apply()
    }

    fun saveName(ctx: Context, name: String) { prefs(ctx).edit().putString("name", name).apply() }

    fun clear(ctx: Context) { prefs(ctx).edit().clear().apply() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Accepts the QR link (https://…/?pc=pcs-xxxx) or the bare pairing code (pcs-xxxx). */
    fun parse(text: String): String? {
        val t = text.trim()
        val fromUrl = try { Uri.parse(t).getQueryParameter("pc") } catch (e: Exception) { null }
        val id = fromUrl ?: Regex("""\bpcs-[a-z0-9]{8,40}\b""").find(t)?.value
        return id?.takeIf { Regex("""^[A-Za-z0-9][A-Za-z0-9_-]{3,60}$""").matches(it) }
    }
}

/** Saves files the PC sends into Downloads/Phone PC Share. */
object DownloadSink {
    const val FOLDER = "Phone PC Share"

    fun open(ctx: Context, name: String, mime: String): PeerLink.Sink {
        val type = mime.ifEmpty {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, type)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Can't create $name")
        val out = (cr.openOutputStream(uri) ?: error("Can't write $name")).buffered(256 * 1024)
        return object : PeerLink.Sink {
            override fun write(b: ByteArray) = out.write(b)
            override fun close(): Uri {
                out.close()
                cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                return uri
            }
            override fun abort() {
                try { out.close() } catch (_: Exception) {}
                try { cr.delete(uri, null, null) } catch (_: Exception) {}
            }
        }
    }
}

fun fmtSize(bytes: Long): String {
    if (bytes < 0) return "?"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var n = bytes.toDouble()
    var i = 0
    while (n >= 1024 && i < units.size - 1) { n /= 1024; i++ }
    return if (i == 0) "$bytes B" else String.format(java.util.Locale.US, "%.1f %s", n, units[i])
}
