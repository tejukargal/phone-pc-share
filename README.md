# Phone ⇄ PC Share

Send files, text and links between your Android phone and your PC, in both directions.
Files go **directly from device to device** (WebRTC). Nothing is uploaded to a server.

- **On the PC:** a Chrome extension, or just the website: **https://tejukargal.github.io/phone-pc-share/**
- **On the phone:** the Android app (adds **Send to PC** to the Share menu), or just the phone's browser.

Made with ❤️ by **Thejaraj R**

## Downloads

| What | Link |
|---|---|
| PC website (no install) | https://tejukargal.github.io/phone-pc-share/ |
| Chrome extension | [phone-pc-share-extension.zip](https://github.com/tejukargal/phone-pc-share/releases/latest/download/phone-pc-share-extension.zip) |
| Android app | [PhonePCShare.apk](https://github.com/tejukargal/phone-pc-share/releases/latest/download/PhonePCShare.apk) |

## Install the Chrome extension

Chrome only installs extensions from the Chrome Web Store automatically. This one you load yourself, once:

1. Download **phone-pc-share-extension.zip** (link above) and **unzip** it. You get a folder called `phone-pc-share`.
   Move it somewhere it can stay (for example `Documents\phone-pc-share`). Chrome loads it from there.
2. In Chrome, open **`chrome://extensions`** (type it into the address bar).
3. Turn on **Developer mode** (switch in the top-right corner).
4. Click **Load unpacked** and select the `phone-pc-share` folder (the one that contains `manifest.json`).
5. Click the puzzle-piece icon in Chrome's toolbar and **pin** Phone PC Share.
6. Click the Phone PC Share icon. The app opens in a tab with a QR code.

Received files are saved to **Downloads/Phone PC Share**. To pick a different folder, click *Choose a folder instead* in the Files card.

To update later, replace the folder's contents with the new zip, then click the **reload** ↻ button on the extension's card in `chrome://extensions`.

> Chrome may show a "Disable developer mode extensions" notice when it starts. Click ✕ to keep it.
> No Chrome extension? The website works the same way: just open the link above.

## Install the Android app

1. On the phone, open the **PhonePCShare.apk** link above and download it.
2. Open the downloaded file. When Android asks, allow your browser to **install unknown apps**, then tap **Install**.
   (Play Protect may warn you because the app isn't from the Play Store. Tap *Install anyway*.)
3. Open **Phone PC Share** and tap **Scan QR code**. Scan the code shown on the PC. You only do this once.

Android 10 or newer is needed.

## Use it

- **Phone → PC:** in Gallery, Files, Chrome or any app tap **Share → Send to PC**, check the list, tap **Send**.
  Or open the app and tap **Choose files**. Progress shows in a notification.
- **PC → phone:** drag files onto the PC page (or click *Choose files*). Keep the app open on the phone.
  Files land in **Downloads/Phone PC Share**.
- **Text and links:** share them to *Send to PC*, or use the **Shared text** box on either device.
- **No app on the phone?** Scan the PC's QR code with the phone camera. It opens the same app in the phone's browser.

Keep the Phone PC Share tab open on the PC while you share.

## Share it with friends

Send them the website link and the APK link above. Everyone's PC gets its own pairing QR code.
Each phone sends to the PC whose code it scanned.

## How it works and privacy

- The PC page and the phone find each other through the free public [PeerJS](https://peerjs.com) server.
  After that, files go straight between the two devices over an encrypted WebRTC connection.
- On the same Wi-Fi the transfer stays inside your network. On different networks it still works. On
  very strict networks the data may pass through the PeerJS relay (TURN) server, still encrypted.
- Both devices need internet access to find each other.
- The QR code holds this PC's private pairing code. Anyone with it can send to your PC while the page is open.
  Click **New pairing code** on the PC to revoke it (paired phones must scan again).

## Project layout

```
web/        PC app: GitHub Pages site AND the Chrome extension (manifest.json)
android/    Android app (Kotlin, native WebRTC)
tools/      package.py builds dist/PhonePCShare.apk and dist/phone-pc-share-extension.zip
legacy/     the old Python Wi-Fi server (not needed any more)
```

Build: `python tools/package.py` (needs Android SDK + JDK 17). The web app has no build step.
The transfer protocol is described at the top of `web/link.js` and is implemented again in
`android/app/src/main/java/com/pcshare/app/PeerLink.kt`.

## Developer

Made with ❤️ by **Thejaraj R** ([@tejukargal](https://github.com/tejukargal))
