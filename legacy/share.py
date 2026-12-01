"""
Phone <-> PC Share
A tiny Wi-Fi file sharing server. Run it on the PC, scan the QR code with
your phone, and send files both ways from the browser. No phone app needed.

Standard library only. Python 3.9+.
"""

import hmac
import html
import json
import mimetypes
import os
import secrets
import shutil
import socket
import sys
import threading
import time
import uuid
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, unquote, urlparse

BASE_DIR = Path(__file__).resolve().parent
SHARED = BASE_DIR / "Shared"
PARTIAL = SHARED / ".partial"
CONFIG = BASE_DIR / "pcshare.json"
START_PORT = 8000
DISCOVERY_PORT = 47800
DISCOVERY_MAGIC = b"PCSHARE_DISCOVER"
CHUNK = 1024 * 1024
COOKIE = "pcshare_k"
MAX_FAILS = 10

PIN = ""        # set from pcshare.json in main()
SERVER_ID = ""  # lets the phone app recognise this PC when it rediscovers it
shared_text = {"value": "", "updated": 0.0}
rename_lock = threading.Lock()
fails = {}
earlier = set()  # names already in Shared when the app started
LAN_IP = "127.0.0.1"
PORT = START_PORT

WIN_RESERVED = {"CON", "PRN", "AUX", "NUL",
                *(f"COM{i}" for i in range(1, 10)),
                *(f"LPT{i}" for i in range(1, 10))}


def get_lan_ip():
    # Connecting a UDP socket sends nothing; it just picks the outbound interface.
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def load_config():
    """Keep the PIN and server id across restarts. Delete pcshare.json to reset them."""
    cfg = {}
    try:
        cfg = json.loads(CONFIG.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        pass
    pin, sid = str(cfg.get("pin", "")), str(cfg.get("id", ""))
    if not (len(pin) == 6 and pin.isdigit()) or not sid:
        pin = pin if len(pin) == 6 and pin.isdigit() else f"{secrets.randbelow(1_000_000):06d}"
        sid = sid or secrets.token_hex(8)
        CONFIG.write_text(json.dumps({"pin": pin, "id": sid}, indent=2), encoding="utf-8")
    return pin, sid


def discovery_responder():
    """Answer LAN broadcasts from the phone app so it can find this PC if the IP/port changes.
    The reply never contains the PIN."""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
    except OSError as e:
        print(f"  Note: auto-discovery is off (UDP {DISCOVERY_PORT} unavailable: {e})")
        return
    reply = json.dumps({"app": "pcshare", "id": SERVER_ID, "port": PORT}).encode()
    while True:
        try:
            data, addr = sock.recvfrom(256)
            if data.strip() == DISCOVERY_MAGIC:
                sock.sendto(reply, addr)
        except OSError:
            time.sleep(0.5)


def clean_name(name):
    name = os.path.basename(name.replace("\\", "/")).strip()
    name = "".join(c for c in name if c not in '<>:"/\\|?*' and ord(c) >= 32)
    name = name.rstrip(". ")
    if not name or name in (".", ".."):
        return None
    if name.split(".")[0].upper() in WIN_RESERVED:
        name = "_" + name
    if len(name) > 200:
        stem, ext = os.path.splitext(name)
        name = stem[: 200 - len(ext)] + ext
    return name


def unique_path(name):
    p = SHARED / name
    stem, ext = os.path.splitext(name)
    i = 1
    while p.exists():
        p = SHARED / f"{stem} ({i}){ext}"
        i += 1
    return p


def shared_file(name):
    name = clean_name(unquote(name))
    if not name:
        return None
    p = (SHARED / name).resolve()
    if p.parent != SHARED.resolve() or not p.is_file():
        return None
    return p


class Handler(BaseHTTPRequestHandler):
    server_version = "PhonePCShare/1.0"

    def log_message(self, fmt, *args):
        pass

    # ---------- helpers ----------
    def query(self):
        return {k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()}

    def is_local(self):
        return self.client_address[0] in ("127.0.0.1", "::1", LAN_IP)

    def authed(self):
        key = self.query().get("k", "")
        for part in self.headers.get("Cookie", "").split(";"):
            k, _, v = part.strip().partition("=")
            if k == COOKIE:
                key = key or v
        return hmac.compare_digest(key.encode(), PIN.encode())

    def send_json(self, obj, code=200):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_html(self, text, code=200):
        body = text.encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def read_body(self, limit=1024 * 1024):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(min(n, limit))

    def blocked(self):
        return fails.get(self.client_address[0], 0) >= MAX_FAILS

    # ---------- routes ----------
    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/":
            return self.route_root()
        if self.blocked() or not self.authed():
            return self.send_json({"error": "unauthorized"}, 401)
        if path == "/api/files":
            return self.route_list()
        if path == "/api/text":
            return self.send_json(shared_text)
        if path == "/api/info":
            return self.send_json({"id": SERVER_ID, "name": socket.gethostname(), "port": PORT})
        if path.startswith("/download/"):
            return self.route_download(path[len("/download/"):])
        self.send_json({"error": "not found"}, 404)

    def do_POST(self):
        path = urlparse(self.path).path
        if self.blocked() or not self.authed():
            return self.send_json({"error": "unauthorized"}, 401)
        if path == "/upload":
            return self.route_upload()
        if path == "/api/text":
            data = json.loads(self.read_body() or b"{}")
            shared_text["value"] = str(data.get("value", ""))[:100_000]
            shared_text["updated"] = time.time()
            return self.send_json(shared_text)
        if path == "/api/delete":
            p = shared_file(self.query().get("name", ""))
            if not p:
                return self.send_json({"error": "not found"}, 404)
            p.unlink()
            earlier.discard(p.name)
            return self.send_json({"ok": True})
        if path == "/api/openfolder" and self.is_local():
            os.startfile(SHARED)
            return self.send_json({"ok": True})
        self.send_json({"error": "not found"}, 404)

    def route_root(self):
        ip = self.client_address[0]
        q = self.query()
        if "k" in q:
            if not self.blocked() and hmac.compare_digest(q["k"].encode(), PIN.encode()):
                fails.pop(ip, None)
                self.send_response(302)
                self.send_header("Set-Cookie", f"{COOKIE}={PIN}; Path=/; Max-Age=31536000; SameSite=Lax")
                self.send_header("Location", "/")
                self.end_headers()
                return
            fails[ip] = fails.get(ip, 0) + 1
            return self.send_html(login_page("Wrong PIN" if not self.blocked() else "Too many wrong attempts. Restart the PC app."), 401)
        if self.blocked() or not self.authed():
            return self.send_html(login_page(""))
        page = (APP_HTML
                .replace("__URL__", html.escape(f"http://{LAN_IP}:{PORT}/?k={PIN}"))
                .replace("__ADDR__", html.escape(f"http://{LAN_IP}:{PORT}"))
                .replace("__PIN__", PIN)
                .replace("__IS_PC__", "true" if self.is_local() else "false"))
        self.send_html(page)

    def route_list(self):
        files = []
        for p in SHARED.iterdir():
            if p.is_file():
                st = p.stat()
                files.append({"name": p.name, "size": st.st_size, "mtime": st.st_mtime,
                              "earlier": p.name in earlier})
        files.sort(key=lambda f: f["mtime"], reverse=True)
        self.send_json({"files": files})

    def route_download(self, name):
        p = shared_file(name)
        if not p:
            return self.send_json({"error": "not found"}, 404)
        inline = self.query().get("inline") == "1"
        ctype = mimetypes.guess_type(p.name)[0] or "application/octet-stream"
        if p.suffix.lower() == ".apk":
            ctype = "application/vnd.android.package-archive"
        size = p.stat().st_size
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(size))
        disp = "inline" if inline else "attachment"
        ascii_name = p.name.encode("ascii", "replace").decode().replace('"', "_")
        self.send_header("Content-Disposition",
                         f"{disp}; filename=\"{ascii_name}\"; filename*=UTF-8''{quote(p.name)}")
        self.end_headers()
        try:
            with open(p, "rb") as f:
                shutil.copyfileobj(f, self.wfile, CHUNK)
        except (ConnectionError, OSError):
            pass

    def route_upload(self):
        name = clean_name(self.query().get("name", ""))
        if not name:
            return self.send_json({"error": "bad file name"}, 400)
        length = self.headers.get("Content-Length")
        if length is None:
            return self.send_json({"error": "length required"}, 411)
        remaining = int(length)
        PARTIAL.mkdir(exist_ok=True)
        tmp = PARTIAL / f"{uuid.uuid4().hex}.part"
        try:
            with open(tmp, "wb") as f:
                while remaining > 0:
                    chunk = self.rfile.read(min(CHUNK, remaining))
                    if not chunk:
                        raise ConnectionError("upload interrupted")
                    f.write(chunk)
                    remaining -= len(chunk)
            with rename_lock:
                final = unique_path(name)
                os.replace(tmp, final)
                earlier.discard(final.name)
        except (ConnectionError, OSError):
            tmp.unlink(missing_ok=True)
            return
        print(f"  Received: {final.name}  ({fmt_size(int(length))})")
        self.send_json({"ok": True, "name": final.name})


def fmt_size(n):
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024:
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024
    return f"{n:.1f} TB"


def login_page(msg):
    return LOGIN_HTML.replace("__MSG__", html.escape(msg))


THEME_CSS = """
:root{--bg:#f4f5f7;--card:#ffffff;--text:#1b1d22;--muted:#6b7080;--line:#e3e5ea;
--accent:#2563eb;--accent-text:#fff;--danger:#dc2626;--bar:#e8ebf2}
@media (prefers-color-scheme:dark){:root:not([data-theme="light"]){--bg:#0f1115;--card:#1a1d24;
--text:#eceef3;--muted:#9aa0ae;--line:#2a2e38;--accent:#4f8cff;--accent-text:#fff;--danger:#f05252;--bar:#262a33}}
:root[data-theme="dark"]{--bg:#0f1115;--card:#1a1d24;--text:#eceef3;--muted:#9aa0ae;--line:#2a2e38;
--accent:#4f8cff;--accent-text:#fff;--danger:#f05252;--bar:#262a33}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--text);font:15px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
button,.btn{font:inherit;border:0;border-radius:10px;padding:10px 16px;background:var(--accent);
color:var(--accent-text);cursor:pointer;text-decoration:none;display:inline-block}
button.ghost,.btn.ghost{background:transparent;color:var(--text);border:1px solid var(--line)}
input,textarea{font:inherit;color:var(--text);background:var(--bg);border:1px solid var(--line);border-radius:10px;padding:10px;width:100%}
"""

LOGIN_HTML = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Phone PC Share</title>
<style>""" + THEME_CSS + """
.box{max-width:340px;margin:18vh auto;padding:24px;background:var(--card);border-radius:16px;border:1px solid var(--line);text-align:center}
.msg{color:var(--danger);min-height:1.4em}
input{text-align:center;font-size:24px;letter-spacing:6px;margin:14px 0}
</style></head><body><form class="box" method="get" action="/">
<h2 style="margin:0">Enter PIN</h2><p style="color:var(--muted);margin:6px 0 0">Shown in the window on your PC</p>
<input name="k" inputmode="numeric" autocomplete="off" maxlength="6" autofocus>
<div class="msg">__MSG__</div><button style="width:100%">Connect</button></form></body></html>"""

APP_HTML = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Phone PC Share</title>
<style>""" + THEME_CSS + """
.wrap{max-width:760px;margin:0 auto;padding:16px}
header{display:flex;align-items:center;justify-content:space-between;gap:8px;margin:4px 0 14px}
h1{font-size:20px;margin:0}
.card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:16px;margin-bottom:14px}
.card h2{font-size:15px;margin:0 0 10px;color:var(--muted);font-weight:600;text-transform:uppercase;letter-spacing:.04em}
.connect{display:flex;gap:18px;align-items:center;flex-wrap:wrap}
#qr{background:#fff;padding:10px;border-radius:12px;line-height:0}
.addr{font-family:ui-monospace,Consolas,monospace;word-break:break-all}
.pin{font-size:26px;font-weight:700;letter-spacing:4px}
.drop{border:2px dashed var(--line);border-radius:14px;padding:26px 12px;text-align:center;transition:.15s}
.drop.over{border-color:var(--accent);background:color-mix(in srgb,var(--accent) 8%,transparent)}
.drop button{font-size:17px;padding:14px 26px}
.hint{color:var(--muted);font-size:13px;margin-top:8px}
.up{margin-top:10px;font-size:14px}
.up .row{display:flex;justify-content:space-between;gap:8px}
.up .name{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.bar{height:6px;background:var(--bar);border-radius:3px;overflow:hidden;margin:4px 0 8px}
.bar i{display:block;height:100%;width:0;background:var(--accent)}
.file{display:flex;align-items:center;gap:10px;padding:10px 0;border-top:1px solid var(--line)}
.file:first-child{border-top:0}
.file .info{flex:1;min-width:0}
.file a.n{color:var(--text);text-decoration:none;display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.file .meta{color:var(--muted);font-size:12px}
.file button,.file .btn{padding:8px 12px;font-size:14px}
.icon{width:38px;height:38px;border-radius:10px;background:var(--bar);display:grid;place-items:center;font-size:12px;font-weight:700;color:var(--muted);flex:none}
.empty{color:var(--muted);text-align:center;padding:14px}
.actions{display:flex;gap:8px;margin-top:8px;flex-wrap:wrap}
textarea{min-height:90px;resize:vertical}
details summary{cursor:pointer;color:var(--muted)}
#earlier{margin-top:10px;padding-top:10px;border-top:1px solid var(--line)}
#earlier[open] summary{margin-bottom:4px}
</style></head><body><div class="wrap">
<header><h1>Phone &#8644; PC Share</h1><button class="ghost" id="themeBtn" title="Toggle theme">&#9680;</button></header>

<div class="card" id="connectCard"><h2>Connect your phone</h2>
<div class="connect"><div id="qr"></div><div>
<div>Scan this QR code with your phone camera, or open:</div>
<div class="addr" style="margin:6px 0">__ADDR__</div>
<div>PIN: <span class="pin">__PIN__</span></div>
<div class="hint">The phone and the PC must be on the same Wi-Fi.</div></div></div></div>

<div class="card"><h2>Send files</h2>
<div class="drop" id="drop"><button id="pick">Choose files to send</button>
<div class="hint">or drag &amp; drop files here</div>
<input type="file" id="fileInput" multiple hidden></div>
<div id="uploads"></div></div>

<div class="card"><h2>Shared text / links</h2>
<textarea id="text" placeholder="Type or paste text here, then press Send. It appears on the other device."></textarea>
<div class="actions"><button id="sendText">Send</button><button class="ghost" id="copyText">Copy</button><span class="hint" id="textStatus"></span></div></div>

<div class="card" id="filesCard"><h2>Shared files</h2>
<div id="files"><div class="empty">Loading&hellip;</div></div>
<details id="earlier" hidden><summary>Earlier files (<span id="earlierCount">0</span>)</summary>
<div id="earlierFiles"></div></details>
<div class="actions" id="pcActions" hidden><button class="ghost" id="openFolder">Open folder on PC</button></div></div>
</div>

<script src="https://cdnjs.cloudflare.com/ajax/libs/qrcodejs/1.0.0/qrcode.min.js"></script>
<script>
const IS_PC = __IS_PC__, URL_FULL = "__URL__", PIN = "__PIN__";
const $ = s => document.querySelector(s);

// Theme
try { const t = localStorage.getItem("theme"); if (t) document.documentElement.dataset.theme = t; } catch (e) {}
$("#themeBtn").onclick = () => {
  const dark = document.documentElement.dataset.theme
    ? document.documentElement.dataset.theme === "dark"
    : matchMedia("(prefers-color-scheme: dark)").matches;
  const t = dark ? "light" : "dark";
  document.documentElement.dataset.theme = t;
  try { localStorage.setItem("theme", t); } catch (e) {}
};

// Connect card: show on the PC, hide on the phone
if (IS_PC) {
  $("#pcActions").hidden = false;
  try { new QRCode($("#qr"), { text: URL_FULL, width: 180, height: 180 }); }
  catch (e) { $("#qr").style.display = "none"; }
} else {
  $("#connectCard").hidden = true;
}

function fmtSize(n) {
  const u = ["B", "KB", "MB", "GB", "TB"]; let i = 0;
  while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
  return (i ? n.toFixed(1) : n) + " " + u[i];
}
function fmtTime(t) {
  const d = new Date(t * 1000), now = new Date();
  return d.toDateString() === now.toDateString()
    ? d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
    : d.toLocaleDateString();
}
function esc(s) { return s.replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c])); }

// Uploads (one at a time for best throughput)
const queue = []; let busy = false;
$("#pick").onclick = () => $("#fileInput").click();
$("#fileInput").onchange = e => { addFiles(e.target.files); e.target.value = ""; };
const drop = $("#drop");
["dragenter", "dragover"].forEach(ev => drop.addEventListener(ev, e => { e.preventDefault(); drop.classList.add("over"); }));
["dragleave", "drop"].forEach(ev => drop.addEventListener(ev, e => { e.preventDefault(); drop.classList.remove("over"); }));
drop.addEventListener("drop", e => addFiles(e.dataTransfer.files));

function addFiles(list) {
  for (const f of list) {
    const el = document.createElement("div");
    el.className = "up";
    el.innerHTML = `<div class="row"><span class="name">${esc(f.name)}</span><span class="st">Waiting</span></div><div class="bar"><i></i></div>`;
    $("#uploads").prepend(el);
    queue.push({ f, el });
  }
  next();
}
function next() {
  if (busy || !queue.length) return;
  busy = true;
  const { f, el } = queue.shift();
  const st = el.querySelector(".st"), bar = el.querySelector("i");
  const xhr = new XMLHttpRequest(), t0 = Date.now();
  xhr.open("POST", "/upload?name=" + encodeURIComponent(f.name));
  xhr.upload.onprogress = e => {
    if (!e.lengthComputable) return;
    const pct = e.loaded / e.total * 100, secs = (Date.now() - t0) / 1000;
    bar.style.width = pct + "%";
    st.textContent = `${pct.toFixed(0)}% · ${fmtSize(e.loaded / Math.max(secs, 0.1))}/s`;
  };
  xhr.onload = () => {
    const ok = xhr.status === 200;
    st.textContent = ok ? "Sent ✓" : "Failed";
    bar.style.width = "100%";
    if (!ok) bar.style.background = "var(--danger)";
    else setTimeout(() => el.remove(), 3000); // it now shows in the file list
    done();
  };
  xhr.onerror = () => { st.textContent = "Failed (connection lost)"; bar.style.background = "var(--danger)"; done(); };
  xhr.send(f);
  function done() { busy = false; loadFiles(); next(); }
}

// File list
let lastJson = "";
async function loadFiles() {
  try {
    const r = await fetch("/api/files");
    if (r.status === 401) return location.reload();
    const txt = await r.text();
    if (txt === lastJson) return;
    lastJson = txt;
    const files = JSON.parse(txt).files;
    // Only this session's files are listed up front; older ones stay collapsed.
    const recent = files.filter(f => !f.earlier), old = files.filter(f => f.earlier);
    $("#files").innerHTML = recent.length ? recent.map(fileRow).join("")
      : `<div class="empty">${old.length ? "No new files yet. Send something!" : "No files yet. Send something!"}</div>`;
    $("#earlier").hidden = !old.length;
    $("#earlierCount").textContent = old.length;
    $("#earlierFiles").innerHTML = old.map(fileRow).join("");
  } catch (e) {}
}
function fileRow(f) {
  const href = "/download/" + encodeURIComponent(f.name) + "?k=" + PIN;
  const ext = (f.name.includes(".") ? f.name.split(".").pop() : "file").slice(0, 4).toUpperCase();
  return `<div class="file"><div class="icon">${esc(ext)}</div>
    <div class="info"><a class="n" href="${href}&inline=1" target="_blank">${esc(f.name)}</a>
    <div class="meta">${fmtSize(f.size)} · ${fmtTime(f.mtime)}</div></div>
    <a class="btn" href="${href}" download>Download</a>
    <button class="ghost" data-del="${esc(f.name)}" title="Delete">✕</button></div>`;
}
$("#filesCard").addEventListener("click", async e => {
  const name = e.target.dataset && e.target.dataset.del;
  if (!name || !confirm(`Delete "${name}"?`)) return;
  await fetch("/api/delete?name=" + encodeURIComponent(name), { method: "POST" });
  loadFiles();
});
$("#openFolder").onclick = () => fetch("/api/openfolder", { method: "POST" });

// Shared text
let textStamp = 0, editing = false;
const ta = $("#text");
ta.addEventListener("focus", () => editing = true);
ta.addEventListener("blur", () => editing = false);
$("#sendText").onclick = async () => {
  const r = await fetch("/api/text", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ value: ta.value }) });
  textStamp = (await r.json()).updated;
  $("#textStatus").textContent = "Sent ✓";
  setTimeout(() => $("#textStatus").textContent = "", 2000);
};
$("#copyText").onclick = async () => {
  try { await navigator.clipboard.writeText(ta.value); }
  catch (e) { ta.select(); document.execCommand("copy"); }
  $("#textStatus").textContent = "Copied";
  setTimeout(() => $("#textStatus").textContent = "", 2000);
};
async function loadText() {
  try {
    const d = await (await fetch("/api/text")).json();
    if (d.updated !== textStamp && !editing) { textStamp = d.updated; ta.value = d.value; }
  } catch (e) {}
}

loadFiles(); loadText();
setInterval(() => { if (!document.hidden) { loadFiles(); loadText(); } }, 3000);
</script></body></html>"""


def main():
    global LAN_IP, PORT, PIN, SERVER_ID
    # A file name the console can't display must not break the upload reply.
    sys.stdout.reconfigure(errors="replace")
    PIN, SERVER_ID = load_config()
    SHARED.mkdir(exist_ok=True)
    shutil.rmtree(PARTIAL, ignore_errors=True)
    earlier.update(p.name for p in SHARED.iterdir() if p.is_file())
    LAN_IP = get_lan_ip()

    server = None
    for port in range(START_PORT, START_PORT + 20):
        try:
            server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
            PORT = port
            break
        except OSError:
            continue
    if server is None:
        sys.exit("No free port found between 8000 and 8019.")
    server.daemon_threads = True
    threading.Thread(target=discovery_responder, daemon=True).start()

    url = f"http://{LAN_IP}:{PORT}"
    print()
    print("  ==========  Phone <-> PC Share  ==========")
    print(f"  On your phone open:  {url}")
    print(f"  PIN:                 {PIN}   (stays the same; delete pcshare.json to change it)")
    print(f"  Files are saved in:  {SHARED}")
    if LAN_IP == "127.0.0.1":
        print("  WARNING: No network found. Connect the PC to Wi-Fi and restart.")
    print("  Keep this window open. Press Ctrl+C to stop.")
    print()

    webbrowser.open(f"http://localhost:{PORT}/?k={PIN}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("Stopped.")


if __name__ == "__main__":
    main()
