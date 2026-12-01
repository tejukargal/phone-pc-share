package com.pcshare.app

import android.content.Context
import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One WebRTC connection to the PC page, found through the public PeerJS server.
 * Speaks the same protocol as web/link.js (see the comment at the top of that file).
 * Blocking calls (connect, sendFile, sendText) must run off the main thread.
 */
class PeerLink(
    private val ctx: Context,
    private val pcId: String,
    private val listener: Listener? = null,
) : AutoCloseable {

    interface Listener {
        fun onConnected(pcName: String) {}
        fun onClosed(reason: String) {}
        fun onText(text: String) {}
        /** Where to save a file the PC sends. Return null to refuse it. */
        fun openSink(name: String, size: Long, mime: String): Sink? = null
        fun onRecvStart(name: String, size: Long) {}
        fun onRecvProgress(name: String, got: Long, size: Long) {}
        fun onRecvDone(name: String, ok: Boolean, uri: Uri?) {}
    }

    interface Sink {
        fun write(b: ByteArray)
        fun close(): Uri?
        fun abort()
    }

    companion object {
        private const val CHUNK = 64 * 1024
        private const val HIGH = 8L * 1024 * 1024
        private const val LOW = 1L * 1024 * 1024

        // Same servers the PeerJS JavaScript client uses by default.
        private val ICE = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder(listOf("turn:eu-0.turn.peerjs.com:3478", "turn:us-0.turn.peerjs.com:3478"))
                .setUsername("peerjs").setPassword("peerjsp").createIceServer(),
        )

        private var factory: PeerConnectionFactory? = null
        private val http by lazy { OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build() }
        private val rnd = SecureRandom()

        @Synchronized
        private fun factory(ctx: Context): PeerConnectionFactory {
            factory?.let { return it }
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions()
            )
            return PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory = it }
        }

        fun randomId(n: Int): String {
            val a = "abcdefghijkmnpqrstuvwxyz23456789"
            return (1..n).map { a[rnd.nextInt(a.length)] }.joinToString("")
        }
    }

    @Volatile var pcName = ""; private set
    @Volatile var closed = false; private set
    @Volatile private var closeReason = ""
    @Volatile private var connected = false

    private val myId = "pcsa-" + randomId(16)
    private val connId = "dc_" + randomId(12)
    private var ws: WebSocket? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private val hello = CountDownLatch(1)
    private val bufLock = Object()
    private val pendingCandidates = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private val timers = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var goneTimer: java.util.concurrent.ScheduledFuture<*>? = null
    private val inbox = Executors.newSingleThreadExecutor()    // keeps received messages in order
    private val nextId = AtomicInteger(1)
    private val ackLatches = ConcurrentHashMap<Int, CountDownLatch>()
    private val ackResults = ConcurrentHashMap<Int, Boolean>()

    private class Rx(val id: Int, val name: String, val size: Long, val sink: Sink?) {
        var got = 0L; var failed = sink == null; var lastReport = 0L
    }
    private var rx: Rx? = null

    // ---------- connecting ----------

    /** Connects and waits until the PC answers. Returns the PC's name. */
    fun connect(timeoutMs: Long = 25_000): String {
        startSignaling()
        if (!hello.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            close("Can't reach the PC. Is Phone PC Share open on it?")
        }
        if (closed) throw IOException(closeReason)
        return pcName
    }

    private fun startSignaling() {
        val url = "wss://0.peerjs.com:443/peerjs?key=peerjs&id=$myId&token=${randomId(10)}&version=1.5.4"
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try { onSignal(JSONObject(text)) } catch (e: Exception) { close("Connection error: ${e.message}") }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // After the direct link is up the pairing server isn't needed any more.
                if (!connected) close("No internet, or the pairing server can't be reached.")
            }
        })
        timers.scheduleWithFixedDelay({ signal(JSONObject().put("type", "HEARTBEAT")) }, 5, 5, TimeUnit.SECONDS)
    }

    private fun signal(o: JSONObject) { ws?.send(o.toString()) }

    private fun onSignal(m: JSONObject) {
        val payload = m.optJSONObject("payload")
        when (m.optString("type")) {
            "OPEN" -> startPeer()
            "ANSWER" -> {
                if (payload?.optString("connectionId") != connId) return
                val sdp = payload.getJSONObject("sdp").getString("sdp")
                pc?.setRemoteDescription(object : Sdp() {
                    override fun onSetSuccess() {
                        synchronized(pendingCandidates) {
                            remoteSet = true
                            pendingCandidates.forEach { pc?.addIceCandidate(it) }
                            pendingCandidates.clear()
                        }
                    }
                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            "CANDIDATE" -> {
                if (payload?.optString("connectionId") != connId) return
                val c = payload.getJSONObject("candidate")
                val ice = IceCandidate(c.optString("sdpMid", "0"), c.optInt("sdpMLineIndex", 0), c.getString("candidate"))
                synchronized(pendingCandidates) { if (remoteSet) pc?.addIceCandidate(ice) else pendingCandidates += ice }
            }
            "EXPIRE" -> close("Your PC is offline. Open Phone PC Share on the PC, then try again.")
            "LEAVE" -> if (m.optString("src") == pcId) close("Phone PC Share was closed on the PC.")
            "ID-TAKEN", "INVALID-KEY", "ERROR" ->
                close("Pairing server error: ${payload?.optString("msg") ?: m.optString("type")}")
        }
    }

    private fun startPeer() {
        val cfg = PeerConnection.RTCConfiguration(ICE).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val conn = factory(ctx).createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                signal(JSONObject().put("type", "CANDIDATE").put("dst", pcId).put("payload", JSONObject()
                    .put("type", "data").put("connectionId", connId)
                    .put("candidate", JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid)
                        .put("sdpMLineIndex", c.sdpMLineIndex))))
            }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                goneTimer?.cancel(false)
                when (s) {
                    PeerConnection.IceConnectionState.FAILED -> close(
                        if (connected) "Lost the connection to the PC."
                        else "Couldn't connect to the PC. The network may be blocking direct connections.")
                    // The PC tab closed or Wi-Fi dropped: give it a few seconds to come back.
                    PeerConnection.IceConnectionState.DISCONNECTED -> try {
                        goneTimer = timers.schedule({ close("Lost the connection to the PC.") }, 8, TimeUnit.SECONDS)
                    } catch (_: java.util.concurrent.RejectedExecutionException) { /* already closed */ }
                    else -> {}
                }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(d: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
        }) ?: return close("WebRTC isn't available on this phone.")
        pc = conn

        val channel = conn.createDataChannel(connId, DataChannel.Init().apply { ordered = true })
        dc = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) { synchronized(bufLock) { bufLock.notifyAll() } }
            override fun onStateChange() {
                when (channel.state()) {
                    DataChannel.State.OPEN -> sendJson(JSONObject().put("t", "hello").put("v", 1)
                        .put("name", android.os.Build.MODEL ?: "Android phone").put("kind", "app"))
                    DataChannel.State.CLOSED -> close(if (connected) "Disconnected from the PC." else "Couldn't connect to the PC.")
                    else -> {}
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                val binary = buffer.binary
                inbox.execute { if (binary) onChunk(bytes) else onControl(String(bytes)) }
            }
        })

        conn.createOffer(object : Sdp() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                conn.setLocalDescription(object : Sdp() {
                    override fun onSetSuccess() {
                        signal(JSONObject().put("type", "OFFER").put("dst", pcId).put("payload", JSONObject()
                            .put("sdp", JSONObject().put("type", "offer").put("sdp", sdp.description))
                            .put("type", "data").put("connectionId", connId).put("label", connId)
                            .put("reliable", true).put("serialization", "raw").put("browser", "android")))
                    }
                }, sdp)
            }
        }, MediaConstraints())
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }

    // ---------- protocol ----------

    private fun sendJson(o: JSONObject) {
        val d = dc ?: return
        d.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray()), false))
    }

    private fun onControl(text: String) {
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        when (m.optString("t")) {
            "hello" -> {
                pcName = m.optString("name", "PC")
                connected = true
                hello.countDown()
                listener?.onConnected(pcName)
            }
            "text" -> listener?.onText(m.optString("value"))
            "ack" -> {
                val id = m.optInt("id")
                ackResults[id] = m.optBoolean("ok")
                ackLatches[id]?.countDown()
            }
            "cancel" -> rx?.takeIf { it.id == m.optInt("id") }?.let { abortRx(it) }
            "file" -> {
                rx?.let { abortRx(it) }
                val name = m.optString("name", "file").replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
                val size = m.optLong("size")
                val sink = try { listener?.openSink(name, size, m.optString("mime")) } catch (e: Exception) { null }
                rx = Rx(m.optInt("id"), name, size, sink)
                listener?.onRecvStart(name, size)
            }
            "end" -> {
                val r = rx?.takeIf { it.id == m.optInt("id") } ?: return
                rx = null
                var ok = !r.failed && r.got == r.size
                var uri: Uri? = null
                try { if (ok) uri = r.sink?.close() else r.sink?.abort() } catch (e: Exception) { ok = false }
                sendJson(JSONObject().put("t", "ack").put("id", r.id).put("ok", ok))
                listener?.onRecvDone(r.name, ok, uri)
            }
        }
    }

    private fun onChunk(b: ByteArray) {
        val r = rx ?: return
        r.got += b.size
        if (!r.failed) {
            try { r.sink?.write(b) } catch (e: Exception) { r.failed = true }
        }
        val now = System.currentTimeMillis()
        if (now - r.lastReport > 300) { r.lastReport = now; listener?.onRecvProgress(r.name, r.got, r.size) }
    }

    private fun abortRx(r: Rx) {
        rx = null
        try { r.sink?.abort() } catch (_: Exception) {}
        listener?.onRecvDone(r.name, false, null)
    }

    fun sendText(text: String) {
        if (closed) throw IOException(closeReason)
        sendJson(JSONObject().put("t", "text").put("value", text))
        waitFlushed()
    }

    /**
     * Sends one file and waits until the PC confirms it saved it.
     * [onProgress] gets the bytes the PC has received so far.
     */
    fun sendFile(input: InputStream, name: String, size: Long, mime: String, onProgress: (Long) -> Unit): Boolean {
        if (closed) throw IOException(closeReason)
        val d = dc ?: throw IOException("Not connected")
        val id = nextId.getAndIncrement()
        val latch = CountDownLatch(1).also { ackLatches[id] = it }
        try {
            sendJson(JSONObject().put("t", "file").put("id", id).put("name", name).put("size", size).put("mime", mime))
            val buf = ByteArray(CHUNK)
            var sent = 0L
            input.use { src ->
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    waitForRoom(d)
                    if (closed) throw IOException(closeReason)
                    d.send(DataChannel.Buffer(ByteBuffer.wrap(buf, 0, n), true))
                    sent += n
                    onProgress(maxOf(0L, sent - d.bufferedAmount()))
                }
            }
            if (sent != size) {
                sendJson(JSONObject().put("t", "cancel").put("id", id))
                throw IOException("$name changed while sending")
            }
            sendJson(JSONObject().put("t", "end").put("id", id))
            while (!closed && d.bufferedAmount() > 0) {
                Thread.sleep(150)
                onProgress(size - d.bufferedAmount())
            }
            while (!closed && !latch.await(500, TimeUnit.MILLISECONDS)) { /* wait for the PC's ack */ }
            if (latch.count > 0) throw IOException(closeReason.ifEmpty { "Connection lost" })
            return ackResults[id] == true
        } finally {
            ackLatches.remove(id); ackResults.remove(id)
        }
    }

    private fun waitForRoom(d: DataChannel) {
        if (d.bufferedAmount() <= HIGH) return
        synchronized(bufLock) {
            while (!closed && d.bufferedAmount() > LOW) bufLock.wait(250)
        }
    }

    private fun waitFlushed() {
        val d = dc ?: return
        val until = System.currentTimeMillis() + 10_000
        while (!closed && d.bufferedAmount() > 0 && System.currentTimeMillis() < until) Thread.sleep(50)
        Thread.sleep(300) // let the last packets reach the PC before a caller closes
    }

    // ---------- closing ----------

    override fun close() = close("Closed")

    fun close(reason: String) {
        synchronized(this) {
            if (closed) return
            closed = true
            closeReason = reason
        }
        hello.countDown()
        ackLatches.values.forEach { it.countDown() }
        synchronized(bufLock) { bufLock.notifyAll() }
        timers.shutdownNow()
        inbox.execute { rx?.let { abortRx(it) } }
        inbox.shutdown()
        // Never dispose WebRTC objects on a WebRTC callback thread: it deadlocks.
        Thread {
            try { ws?.close(1000, null) } catch (_: Exception) {}
            try { dc?.unregisterObserver(); dc?.close(); dc?.dispose() } catch (_: Exception) {}
            try { pc?.dispose() } catch (_: Exception) {}
        }.start()
        listener?.onClosed(reason)
    }
}
