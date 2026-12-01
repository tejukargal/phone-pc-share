/*
 * Phone PC Share transfer protocol, over one reliable + ordered WebRTC data channel
 * (a PeerJS DataConnection with serialization "raw").
 *
 *   text frames   = JSON control messages
 *   binary frames = chunks of the file currently being sent (one file at a time)
 *
 *   {t:"hello", v:1, name, kind:"pc"|"phone"}     both sides, once the channel opens
 *   {t:"file", id, name, size, mime}               a file starts; binary chunks follow
 *   {t:"end", id}                                  all chunks sent
 *   {t:"ack", id, ok, name?}                       receiver saved it (or failed)
 *   {t:"cancel", id}                               either side gives up on a file
 *   {t:"text", value}                              replaces the shared text box
 *
 * The Android app (android/.../PeerLink.kt) speaks exactly the same protocol.
 */
(function () {
  const CHUNK = 64 * 1024;            // per data-channel message
  const READ = 1024 * 1024;           // per file read
  const HIGH = 8 * 1024 * 1024;       // pause sending above this many buffered bytes
  const LOW = 1024 * 1024;            // resume below this

  class Link {
    /**
     * @param conn   PeerJS DataConnection (serialization "raw")
     * @param me     {name, kind}
     * @param h      handlers: hello(info), openSink(meta) -> {write(ab), close() -> name?, abort()},
     *               recvProgress(meta, bytes), recvDone(meta, ok, savedName), text(value), close(),
     *               sendProgress(job, bytes), sendDone(job, ok, err)
     */
    constructor(conn, me, h) {
      this.conn = conn; this.me = me; this.h = h;
      this.peerName = ""; this.peerKind = ""; this.closed = false;
      this.queue = []; this.sending = null; this.nextId = 1;
      this.acks = new Map();
      this.rx = null; // file being received
      conn.on("data", d => this._onData(d));
      conn.on("close", () => this._onClose());
      conn.on("error", () => this._onClose());
      const ready = () => {
        this.dc = conn.dataChannel;
        this.dc.bufferedAmountLowThreshold = LOW;
        this.dc.addEventListener("close", () => this._onClose());
        // A device that vanishes (tab closed, Wi-Fi lost) only shows up as ICE "disconnected";
        // treat it as gone if it doesn't come back within a few seconds.
        const pc = conn.peerConnection;
        let gone = null;
        pc.addEventListener("iceconnectionstatechange", () => {
          const s = pc.iceConnectionState;
          clearTimeout(gone);
          if (s === "failed" || s === "closed") this.close();
          else if (s === "disconnected") gone = setTimeout(() => this.close(), 8000);
        });
        this._send({ t: "hello", v: 1, name: me.name, kind: me.kind });
      };
      if (conn.open) ready(); else conn.on("open", ready);
    }

    get open() { return !this.closed && this.conn.open; }

    _send(obj) { if (this.open) this.dc.send(JSON.stringify(obj)); }

    sendText(value) { this._send({ t: "text", value: String(value) }); }

    close() { try { this.conn.close(); } catch (e) {} this._onClose(); }

    // ---------- sending ----------
    /** Queue a File/Blob. Returns the job object (job.sent, job.state updated as it goes). */
    sendFile(file, name) {
      const job = { id: this.nextId++, file, name: name || file.name || "file", size: file.size,
                    sent: 0, state: "waiting", cancelled: false };
      this.queue.push(job);
      this._pump();
      return job;
    }

    cancel(job) {
      job.cancelled = true;
      if (job.state === "waiting") {
        this.queue = this.queue.filter(j => j !== job);
        job.state = "cancelled";
        this.h.sendDone && this.h.sendDone(job, false, "Cancelled");
      }
    }

    async _pump() {
      if (this.sending || !this.queue.length || !this.open) return;
      const job = this.sending = this.queue.shift();
      job.state = "sending";
      let ok = false, err = "";
      try {
        this._send({ t: "file", id: job.id, name: job.name, size: job.size, mime: job.file.type || "" });
        const ackP = new Promise(res => this.acks.set(job.id, res));
        let off = 0;
        while (off < job.size) {
          if (job.cancelled) throw new Error("Cancelled");
          if (!this.open) throw new Error("Connection lost");
          const buf = await job.file.slice(off, Math.min(off + READ, job.size)).arrayBuffer();
          for (let p = 0; p < buf.byteLength; p += CHUNK) {
            if (this.dc.bufferedAmount > HIGH) await this._drain();
            if (!this.open) throw new Error("Connection lost");
            this.dc.send(buf.slice(p, p + CHUNK));
          }
          off += buf.byteLength;
          job.sent = Math.max(0, off - this.dc.bufferedAmount);
          this.h.sendProgress && this.h.sendProgress(job, job.sent);
        }
        this._send({ t: "end", id: job.id });
        // Report progress while the buffer empties, then wait for the receiver to confirm.
        while (this.open && this.dc.bufferedAmount > 0) {
          await new Promise(r => setTimeout(r, 150));
          job.sent = job.size - this.dc.bufferedAmount;
          this.h.sendProgress && this.h.sendProgress(job, job.sent);
        }
        const ack = await Promise.race([ackP, this._closedP()]);
        if (!ack) throw new Error("Connection lost");
        ok = !!ack.ok; err = ok ? "" : "The other device couldn't save it";
      } catch (e) {
        err = e.message || String(e);
        if (job.cancelled) this._send({ t: "cancel", id: job.id });
      }
      this.acks.delete(job.id);
      job.state = ok ? "done" : (job.cancelled ? "cancelled" : "failed");
      job.sent = ok ? job.size : job.sent;
      this.sending = null;
      this.h.sendDone && this.h.sendDone(job, ok, err);
      this._pump();
    }

    _drain() {
      return new Promise(res => {
        const done = () => { this.dc.removeEventListener("bufferedamountlow", done); clearInterval(t); res(); };
        const t = setInterval(() => { if (!this.open || this.dc.bufferedAmount <= LOW) done(); }, 250);
        this.dc.addEventListener("bufferedamountlow", done);
      });
    }

    _closedP() {
      return new Promise(res => { const t = setInterval(() => { if (!this.open) { clearInterval(t); res(null); } }, 300); });
    }

    // ---------- receiving ----------
    _onData(d) {
      if (typeof d === "string") {
        let m; try { m = JSON.parse(d); } catch (e) { return; }
        return this._onControl(m);
      }
      if (d instanceof Blob) { d.arrayBuffer().then(ab => this._onChunk(ab)); return; }
      this._onChunk(d instanceof ArrayBuffer ? d : d.buffer);
    }

    _onChunk(ab) {
      const rx = this.rx;
      if (!rx || rx.failed) return;
      rx.got += ab.byteLength;
      rx.chain = rx.chain.then(() => rx.sink.write(ab)).catch(e => { rx.failed = e; });
      const now = Date.now();
      if (now - rx.last > 200) { rx.last = now; this.h.recvProgress && this.h.recvProgress(rx.meta, rx.got); }
    }

    async _onControl(m) {
      switch (m.t) {
        case "hello":
          this.peerName = String(m.name || "Device"); this.peerKind = String(m.kind || "");
          this.h.hello && this.h.hello(this);
          break;
        case "text":
          this.h.text && this.h.text(String(m.value || ""), this);
          break;
        case "ack": {
          const r = this.acks.get(m.id); if (r) r(m);
          break;
        }
        case "cancel":
          if (this.sending && this.sending.id === m.id) this.sending.cancelled = true;
          if (this.rx && this.rx.meta.id === m.id) this._abortRx("Cancelled by sender");
          break;
        case "file": {
          if (this.rx) this._abortRx("Interrupted");
          // rx must exist right away: chunks that arrive while the sink opens queue behind `gate`.
          let ready;
          const gate = new Promise(r => (ready = r));
          const meta = { id: m.id, name: String(m.name || "file"), size: Number(m.size) || 0, mime: m.mime || "", from: this };
          const rx = this.rx = { meta, got: 0, last: 0, chain: gate, sink: null, failed: null };
          Promise.resolve().then(() => this.h.openSink(meta)).then(sink => { rx.sink = sink; ready(); }, e => {
            rx.failed = e || new Error("Can't save");
            rx.sink = { write() {}, close() {}, abort() {} };
            ready();
          });
          break;
        }
        case "end": {
          const rx = this.rx;
          if (!rx || rx.meta.id !== m.id) break;
          this.rx = null;
          await rx.chain;
          let ok = !rx.failed && rx.got === rx.meta.size, saved;
          try { if (ok) saved = await rx.sink.close(); else await rx.sink.abort(); }
          catch (e) { ok = false; }
          this._send({ t: "ack", id: m.id, ok, name: saved || rx.meta.name });
          this.h.recvDone && this.h.recvDone(rx.meta, ok, saved);
          break;
        }
      }
    }

    _abortRx(reason) {
      const rx = this.rx; if (!rx) return;
      this.rx = null;
      rx.chain.then(() => rx.sink && rx.sink.abort()).catch(() => {});
      this.h.recvDone && this.h.recvDone(rx.meta, false, null, reason);
    }

    _onClose() {
      if (this.closed) return;
      this.closed = true;
      this._abortRx("Connection lost");
      for (const r of this.acks.values()) r(null);
      for (const j of this.queue) { j.state = "failed"; this.h.sendDone && this.h.sendDone(j, false, "Connection lost"); }
      this.queue = [];
      this.h.close && this.h.close(this);
    }
  }

  window.PcsLink = Link;
})();
