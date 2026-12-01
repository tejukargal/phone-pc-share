# Legacy: Wi-Fi server version

`share.py` is the original version of Phone PC Share: a small Python web server you run on the PC,
which phones open over the local Wi-Fi (`http://<PC-IP>:8000`).

The current app (the `web/` PC app, Chrome extension and Android app) doesn't need it.
It's kept only as an offline option that works without internet. Run `Start Share.bat`.
The Android app no longer talks to this server.
