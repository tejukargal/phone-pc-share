/* Phone PC Share web app.
 * PC role (no ?pc= in the URL): waits for phones, shows the pairing QR code.
 * Phone role (?pc=<id>): a phone without the Android app connects to that PC from its browser.
 * Runs on GitHub Pages and as the Chrome extension page (same files).
 */
(() => {
  const C = window.PCS_CONFIG;
  const $ = s => document.querySelector(s);
  const params = new URLSearchParams(location.search);
  const TARGET = params.get("pc");
  const ROLE = TARGET ? "phone" : "pc";
  const IS_EXT = location.protocol === "chrome-extension:";
  const PEER_OPTS = { host: "0.peerjs.com", port: 443, path: "/", secure: true, key: "peerjs",
                      debug: params.has("debug") ? 2 : 0 };

  // ---------- small helpers ----------
  const store = {
    get(k, d = null) { try { const v = localStorage.getItem(k); return v === null ? d : v; } catch (e) { return d; } },
    set(k, v) { try { localStorage.setItem(k, v); } catch (e) {} },
  };
  function fmtSize(n) {
    const u = ["B", "KB", "MB", "GB", "TB"]; let i = 0;
    while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
    return (i ? n.toFixed(1) : Math.round(n)) + " " + u[i];
  }
  function esc(s) { return String(s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c])); }
  function extOf(name) { return (name.includes(".") ? name.split(".").pop() : "file").slice(0, 4).toUpperCase(); }
  function randomId(n) {
    const a = "abcdefghijkmnpqrstuvwxyz23456789", b = crypto.getRandomValues(new Uint8Array(n));
    return Array.from(b, x => a[x % a.length]).join("");
  }
  function setStatus(text, state) {
    $("#statusText").textContent = text;
    $("#statusDot").className = "dot" + (state ? " " + state : "");
  }
  function deviceGuess() {
    const ua = navigator.userAgent;
    if (/Android/i.test(ua)) return "Android phone";
    if (/iPhone|iPad/i.test(ua)) return "iPhone";
    if (/Windows/i.test(ua)) return "Windows PC";
    if (/Mac/i.test(ua)) return "Mac";
    return "My computer";
  }

  // Theme
  const savedTheme = store.get("theme"); if (savedTheme) document.documentElement.dataset.theme = savedTheme;
  $("#themeBtn").onclick = () => {
    const cur = document.documentElement.dataset.theme ||
      (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
    const t = cur === "dark" ? "light" : "dark";
    document.documentElement.dataset.theme = t; store.set("theme", t);
  };
  for (const id of ["#apkLink", "#apkLink2"]) $(id).href = C.apkUrl;
  $("#repoLink").href = C.repoUrl;

  // Share the GitHub link: the system share sheet if there is one, otherwise copy it.
  $("#shareBtn").onclick = async () => {
    const data = { title: "Phone PC Share", text: "Send files between your phone and PC. Get it here:", url: C.repoUrl };
    if (navigator.share) {
      try { await navigator.share(data); return; }
      catch (e) { if (e.name === "AbortError") return; } // cancelled by the user; anything else falls back to copying
    }
    try { await navigator.clipboard.writeText(C.repoUrl); }
    catch (e) {
      const t = document.createElement("textarea"); t.value = C.repoUrl; document.body.appendChild(t);
      t.select(); document.execCommand("copy"); t.remove();
    }
    const label = $("#shareLabel");
    label.textContent = "Link copied ✓"; $("#shareBtn").classList.add("done");
    clearTimeout(label.t);
    label.t = setTimeout(() => { label.textContent = "Share GitHub link"; $("#shareBtn").classList.remove("done"); }, 2000);
  };

  // ---------- connected devices ----------
  const links = new Set();
  const me = { name: ROLE === "pc" ? store.get("pcs.name", deviceGuess()) : deviceGuess(), kind: ROLE };

  function openLink(conn) {
    const link = new PcsLink(conn, me, {
      hello: l => { links.add(l); onLinksChanged(); },
      openSink: meta => openSink(meta),
      recvProgress: (meta, bytes) => meta.row && meta.row.progress(bytes),
      recvDone: (meta, ok, saved, reason) => meta.row && meta.row.recvDone(ok, reason),
      sendProgress: (job, bytes) => job.row && job.row.progress(bytes),
      sendDone: (job, ok, err) => job.row && job.row.sendDone(ok, err),
      text: (value, l) => onText(value, l),
      close: l => { links.delete(l); onLinksChanged(); if (ROLE === "phone") phoneDisconnected(l); },
    });
    return link;
  }

  // ---------- file list ----------
  const files = $("#files");
  function addRow(dir, name, size, peerName) {
    if (files.querySelector(".empty")) files.innerHTML = "";
    const el = document.createElement("div");
    el.className = "file";
    el.innerHTML = `<div class="icon">${esc(extOf(name))}<span class="dir">${dir === "in" ? "&darr;" : "&uarr;"}</span></div>
      <div class="info"><div class="name"></div><div class="meta"></div><div class="bar"><i></i></div></div>
      <div class="btns"></div>`;
    el.querySelector(".name").textContent = name;
    files.prepend(el);
    const meta = el.querySelector(".meta"), bar = el.querySelector(".bar"), fill = bar.firstChild, btns = el.querySelector(".btns");
    const t0 = Date.now();
    const who = (dir === "in" ? "from " : "to ") + peerName;
    meta.textContent = `${fmtSize(size)} · ${who} · waiting`;
    const row = {
      el,
      progress(bytes) {
        const pct = size ? Math.min(100, bytes / size * 100) : 100;
        const speed = bytes / Math.max((Date.now() - t0) / 1000, 0.2);
        fill.style.width = pct + "%";
        meta.className = "meta";
        meta.textContent = `${fmtSize(size)} · ${who} · ${pct.toFixed(0)}% · ${fmtSize(speed)}/s`;
      },
      finish(ok, text) {
        bar.hidden = true;
        meta.className = "meta " + (ok ? "ok" : "err");
        meta.textContent = `${fmtSize(size)} · ${who} · ${text}`;
      },
      buttons(html) { btns.innerHTML = html; return btns; },
      recvDone(ok, reason) {
        if (!ok) { row.finish(false, reason || "Failed"); row.buttons(""); return; }
        row.finish(true, row.savedText || "Received");
        if (row.blobUrl) {
          row.buttons(`<a class="btn small" href="${row.blobUrl}" download="${esc(name)}">Save</a>
            <a class="btn small ghost" href="${row.blobUrl}" target="_blank" rel="noopener">Open</a>`);
        }
      },
      sendDone(ok, err) { row.finish(ok, ok ? "Sent ✓" : (err || "Failed")); row.buttons(""); },
    };
    return row;
  }
  $("#clearBtn").onclick = () => {
    for (const el of [...files.children]) if (!el.querySelector(".bar:not([hidden])")) el.remove();
    if (!files.children.length) files.innerHTML = `<div class="empty">Files you send or receive show up here.</div>`;
  };

  // ---------- where received files go ----------
  // 1) a folder picked with the File System Access API (PC, streams straight to disk)
  // 2) otherwise kept in memory, then saved to Downloads (extension: Downloads/Phone PC Share/)
  const canPickFolder = ROLE === "pc" && "showDirectoryPicker" in window;
  let dirHandle = null, dirReady = false;

  const idb = {
    db: null,
    open() {
      return this.db || (this.db = new Promise((res, rej) => {
        const r = indexedDB.open("pcs", 1);
        r.onupgradeneeded = () => r.result.createObjectStore("kv");
        r.onsuccess = () => res(r.result); r.onerror = () => rej(r.error);
      }));
    },
    async get(k) { const db = await this.open(); return new Promise(res => { const r = db.transaction("kv").objectStore("kv").get(k); r.onsuccess = () => res(r.result); r.onerror = () => res(null); }); },
    async set(k, v) { const db = await this.open(); return new Promise(res => { const t = db.transaction("kv", "readwrite"); v === null ? t.objectStore("kv").delete(k) : t.objectStore("kv").put(v, k); t.oncomplete = res; t.onerror = res; }); },
  };

  async function initSaveSetting() {
    if (!canPickFolder) {
      if (ROLE === "pc") {
        $("#saveSetting").hidden = false;
        $("#saveSetting").innerHTML = IS_EXT ? "Received files are saved to <b>Downloads/Phone PC Share</b>." : "Received files are saved to your <b>Downloads</b>.";
      }
      return;
    }
    try { dirHandle = await idb.get("dir"); } catch (e) {}
    if (dirHandle) dirReady = (await dirHandle.queryPermission({ mode: "readwrite" })) === "granted";
    renderSaveSetting();
  }
  function renderSaveSetting() {
    const box = $("#saveSetting"); box.hidden = false;
    const fallback = IS_EXT ? "Downloads/Phone PC Share" : "Downloads";
    if (!dirHandle) {
      box.innerHTML = `Received files go to <b>${fallback}</b>. <button class="link-btn" id="pickDir">Choose a folder instead</button>`;
    } else if (!dirReady) {
      box.innerHTML = `Folder <b>${esc(dirHandle.name)}</b> needs your OK again. <button class="small" id="allowDir">Allow</button>
        <button class="link-btn" id="pickDir">Change</button> <button class="link-btn" id="clearDir">Use ${fallback}</button>`;
    } else {
      box.innerHTML = `Received files are saved in <b>${esc(dirHandle.name)}</b>. <button class="link-btn" id="pickDir">Change</button>
        <button class="link-btn" id="clearDir">Use ${fallback}</button>`;
    }
    const pick = $("#pickDir"), allow = $("#allowDir"), clear = $("#clearDir");
    if (pick) pick.onclick = async () => {
      try {
        dirHandle = await showDirectoryPicker({ id: "pcs", mode: "readwrite", startIn: "downloads" });
        dirReady = true; await idb.set("dir", dirHandle);
      } catch (e) {}
      renderSaveSetting();
    };
    if (allow) allow.onclick = async () => {
      dirReady = (await dirHandle.requestPermission({ mode: "readwrite" })) === "granted"; renderSaveSetting();
    };
    if (clear) clear.onclick = async () => { dirHandle = null; dirReady = false; await idb.set("dir", null); renderSaveSetting(); };
  }

  function cleanName(name) {
    name = name.replace(/[\\/:*?"<>|\x00-\x1f]/g, "_").replace(/^\.+/, "").trim();
    return name.slice(-200) || "file";
  }

  async function uniqueInDir(name) {
    const dot = name.lastIndexOf("."), stem = dot > 0 ? name.slice(0, dot) : name, ext = dot > 0 ? name.slice(dot) : "";
    for (let i = 0; ; i++) {
      const n = i ? `${stem} (${i})${ext}` : name;
      try { await dirHandle.getFileHandle(n); } catch (e) { if (e.name === "NotFoundError") return n; throw e; }
    }
  }

  async function openSink(meta) {
    const name = cleanName(meta.name);
    const row = meta.row = addRow("in", name, meta.size, meta.from.peerName);
    if (dirHandle && dirReady) {
      const finalName = await uniqueInDir(name);
      const fh = await dirHandle.getFileHandle(finalName, { create: true });
      const w = await fh.createWritable();
      row.savedText = `Saved in ${dirHandle.name}`;
      return {
        write: ab => w.write(ab),
        close: async () => { await w.close(); return finalName; },
        abort: async () => { try { await w.abort(); } catch (e) {} try { await dirHandle.removeEntry(finalName); } catch (e) {} },
      };
    }
    const parts = [];
    return {
      write: ab => { parts.push(ab); },
      close: async () => {
        const blob = new Blob(parts, { type: meta.mime || "application/octet-stream" });
        parts.length = 0;
        row.blobUrl = URL.createObjectURL(blob);
        if (IS_EXT && chrome.downloads) {
          await new Promise(res => chrome.downloads.download(
            { url: row.blobUrl, filename: "Phone PC Share/" + name, conflictAction: "uniquify" }, () => res()));
          row.savedText = "Saved to Downloads";
        } else if (ROLE === "pc") {
          const a = document.createElement("a"); a.href = row.blobUrl; a.download = name; a.click();
          row.savedText = "Downloaded";
        } else {
          row.savedText = "Received · tap Save";
        }
        return name;
      },
      abort: () => { parts.length = 0; },
    };
  }

  // ---------- sending ----------
  $("#pick").onclick = () => $("#fileInput").click();
  $("#fileInput").onchange = e => { sendFiles(e.target.files); e.target.value = ""; };
  const drop = $("#drop");
  ["dragenter", "dragover"].forEach(ev => drop.addEventListener(ev, e => { e.preventDefault(); drop.classList.add("over"); }));
  ["dragleave", "drop"].forEach(ev => drop.addEventListener(ev, e => { e.preventDefault(); drop.classList.remove("over"); }));
  drop.addEventListener("drop", e => sendFiles(e.dataTransfer.files));

  function sendFiles(list) {
    const targets = [...links].filter(l => l.open);
    if (!targets.length) return alertStatus("No device connected");
    for (const f of list) for (const l of targets) {
      const job = l.sendFile(f);
      job.row = addRow("out", job.name, job.size, l.peerName);
      job.row.buttons(`<button class="small ghost">Cancel</button>`).firstChild.onclick = () => l.cancel(job);
    }
  }

  // ---------- shared text ----------
  const ta = $("#text");
  const isUrl = s => /^https?:\/\/\S+$/i.test(s.trim());
  const refreshOpenLink = () => { $("#openLink").hidden = !isUrl(ta.value); };
  ta.addEventListener("input", refreshOpenLink);
  function flash(msg) { $("#textStatus").textContent = msg; clearTimeout(flash.t); flash.t = setTimeout(() => $("#textStatus").textContent = "", 2500); }
  function alertStatus(msg) { flash(msg); }
  $("#sendText").onclick = () => {
    const targets = [...links].filter(l => l.open);
    if (!targets.length) return flash("No device connected");
    targets.forEach(l => l.sendText(ta.value));
    flash("Sent ✓");
  };
  $("#copyText").onclick = async () => {
    try { await navigator.clipboard.writeText(ta.value); } catch (e) { ta.select(); document.execCommand("copy"); }
    flash("Copied");
  };
  $("#openLink").onclick = () => window.open(ta.value.trim(), "_blank", "noopener");
  function onText(value, l) { ta.value = value; refreshOpenLink(); flash(`Received from ${l.peerName}`); }

  // ---------- UI state when devices come and go ----------
  function onLinksChanged() {
    const n = [...links].filter(l => l.open).length;
    if (ROLE === "pc") {
      const box = $("#devices");
      box.innerHTML = n ? "" : `<div class="empty">No phone connected yet.</div>`;
      for (const l of links) {
        const el = document.createElement("div");
        el.className = "device";
        el.innerHTML = `<div class="avatar">&#128241;</div><div class="info"><div></div>
          <div class="meta">${l.peerKind === "app" ? "Android app" : "Browser"} · connected</div></div>
          <button class="small ghost">Disconnect</button>`;
        el.querySelector(".info div").textContent = l.peerName;
        el.querySelector("button").onclick = () => l.close();
        box.appendChild(el);
      }
      $("#pick").disabled = !n;
      $("#dropHint").textContent = n ? "or drag & drop files here" : "Connect a phone first";
      $("#sendTitle").textContent = n === 1 ? `Send files to ${[...links][0].peerName}` : "Send files to phone";
      $("#pairCard").querySelector(".pair").classList.toggle("compact", n > 0);
      if (peer && peer.open) setStatus(n ? `Online · ${n} device${n > 1 ? "s" : ""} connected` : "Online · waiting for a phone", "on");
    }
  }

  // ================= PC role =================
  let peer = null;
  function pairUrl() {
    // The extension's own URL can't be opened on a phone, so point at the hosted site.
    const base = (IS_EXT || location.protocol === "file:") ? C.siteUrl : location.origin + location.pathname;
    return base + "?pc=" + pcId;
  }
  let pcId = null;

  function startPc() {
    pcId = store.get("pcs.id");
    if (!pcId) { pcId = "pcs-" + randomId(20); store.set("pcs.id", pcId); }
    $("#pcView").hidden = false;
    for (const id of ["#sendCard", "#textCard", "#filesCard"]) $(id).hidden = false;
    $("#pcName").textContent = me.name;
    $("#pairCode").textContent = pcId;
    renderQr();
    onLinksChanged();
    initSaveSetting();
    connectPc(0);
  }

  function renderQr() {
    const box = $("#qr"); box.innerHTML = "";
    try { new QRCode(box, { text: pairUrl(), width: 392, height: 392, correctLevel: QRCode.CorrectLevel.M }); }
    catch (e) { box.textContent = "QR unavailable"; }
  }

  let retryTimer = null;
  function connectPc(attempt) {
    clearTimeout(retryTimer);
    if (peer) { try { peer.destroy(); } catch (e) {} }
    setStatus(attempt ? "Reconnecting…" : "Going online…");
    peer = new Peer(pcId, PEER_OPTS);
    peer.on("open", () => { attempt = 0; onLinksChanged(); });
    peer.on("connection", conn => {
      if (conn.serialization !== "raw") { conn.on("open", () => conn.close()); return; }
      openLink(conn);
    });
    peer.on("disconnected", () => {
      setStatus("Reconnecting…", "off");
      retryTimer = setTimeout(() => { if (peer && !peer.destroyed) peer.reconnect(); }, 2000);
    });
    peer.on("error", e => {
      if (e.type === "unavailable-id") {
        // Usually the old session after a reload; the server frees the id within a minute.
        if (attempt < 12) { setStatus("Waiting for the previous session to close…", "off"); retryTimer = setTimeout(() => connectPc(attempt + 1), 5000); }
        else setStatus("Phone PC Share is already open in another tab or window.", "off");
      } else if (["network", "server-error", "socket-error", "socket-closed"].includes(e.type)) {
        setStatus("Offline · retrying…", "off");
        retryTimer = setTimeout(() => connectPc(attempt + 1), Math.min(30000, 3000 * (attempt + 1)));
      } else if (e.type === "browser-incompatible") {
        setStatus("This browser doesn't support WebRTC.", "off");
      } else {
        console.warn("peer error", e.type, e);
      }
    });
  }

  $("#copyCode").onclick = async () => {
    try { await navigator.clipboard.writeText(pairUrl()); $("#copyCode").textContent = "Copied ✓"; }
    catch (e) { prompt("Pairing link", pairUrl()); }
    setTimeout(() => $("#copyCode").textContent = "Copy link", 2000);
  };
  $("#renameBtn").onclick = () => {
    const n = prompt("Name for this PC (shown on the phone)", me.name);
    if (!n || !n.trim()) return;
    me.name = n.trim().slice(0, 40); store.set("pcs.name", me.name); $("#pcName").textContent = me.name;
    for (const l of links) l.close(); // phones reconnect and get the new name
  };
  $("#resetBtn").onclick = () => {
    if (!confirm("Make a new pairing code? Phones paired before will need to scan the new QR code.")) return;
    pcId = "pcs-" + randomId(20); store.set("pcs.id", pcId);
    for (const l of links) l.close();
    $("#pairCode").textContent = pcId; renderQr(); connectPc(0);
  };

  // ================= phone (browser) role =================
  let phoneConn = null;
  function startPhone() {
    $("#phoneView").hidden = false;
    $("#apkLink2").hidden = !/Android/i.test(navigator.userAgent);
    $("#retryBtn").onclick = () => connectPhone();
    connectPhone();
  }

  function phoneMessage(title, msg, retry) {
    $("#phoneConnect").hidden = false;
    $("#phoneTitle").textContent = title; $("#phoneMsg").textContent = msg; $("#retryBtn").hidden = !retry;
  }

  function connectPhone() {
    phoneMessage("Connecting…", "Finding your PC.", false);
    setStatus("Connecting…");
    if (!peer || peer.destroyed) {
      peer = new Peer(PEER_OPTS);
      peer.on("error", e => {
        if (e.type === "peer-unavailable") phoneMessage("PC is offline", "Open Phone PC Share on the PC (extension or website), then try again.", true);
        else if (e.type === "browser-incompatible") phoneMessage("Not supported", "This browser doesn't support WebRTC. Try Chrome.", false);
        else phoneMessage("Can't connect", "Check your internet connection, then try again. (" + e.type + ")", true);
        setStatus("Not connected", "off");
      });
      peer.on("disconnected", () => setTimeout(() => peer && !peer.destroyed && peer.reconnect(), 2000));
    }
    const go = () => {
      phoneConn = peer.connect(TARGET, { serialization: "raw", reliable: true });
      const link = openLink(phoneConn);
      const timeout = setTimeout(() => {
        if (!link.peerName) { try { phoneConn.close(); } catch (e) {} phoneMessage("Can't reach the PC", "Is Phone PC Share open on the PC? Both devices need internet.", true); }
      }, 20000);
      const origHello = link.h.hello;
      link.h.hello = l => {
        clearTimeout(timeout); origHello(l);
        $("#phoneConnect").hidden = true;
        for (const id of ["#sendCard", "#textCard", "#filesCard"]) $(id).hidden = false;
        $("#sendTitle").textContent = `Send files to ${l.peerName}`;
        setStatus(`Connected to ${l.peerName}`, "on");
      };
    };
    if (peer.open) go(); else peer.once("open", go);
  }

  // No automatic retries: say what happened and let the user reconnect with one tap.
  function phoneDisconnected(l) {
    if (!l.peerName) return; // never got connected; the timeout/error message is already showing
    setStatus("Disconnected", "off");
    phoneMessage("PC disconnected", "Open Phone PC Share on your PC (extension or website), then tap Connect.", true);
    for (const id of ["#sendCard", "#textCard"]) $(id).hidden = true; // keep received files visible
  }

  window.addEventListener("beforeunload", e => {
    const busy = [...links].some(l => l.sending || l.queue.length || l.rx);
    if (busy) { e.preventDefault(); e.returnValue = ""; }
  });

  // For troubleshooting from the dev console: await pcsDebug.route() shows direct vs relayed.
  window.pcsDebug = {
    links,
    async route() {
      const out = [];
      for (const l of links) {
        const stats = await l.conn.peerConnection.getStats();
        stats.forEach(s => {
          if (s.type === "candidate-pair" && s.nominated && s.state === "succeeded") {
            const loc = stats.get(s.localCandidateId), rem = stats.get(s.remoteCandidateId);
            out.push({ peer: l.peerName, local: loc && loc.candidateType, remote: rem && rem.candidateType, rttMs: s.currentRoundTripTime * 1000 });
          }
        });
      }
      return out;
    },
  };

  ROLE === "pc" ? startPc() : startPhone();
})();
