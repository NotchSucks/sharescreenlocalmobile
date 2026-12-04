# ShareScreen Local

Share an Android phone's screen with other phones, tablets, laptops or TVs **on the same
Wi-Fi or hotspot**. Nothing goes over the internet, so it uses **no mobile data**.
Viewers don't install anything; they open a web address in their browser.

## Download

Get **ShareScreenLocal.apk** from the latest release:
https://github.com/NotchSucks/sharescreenlocalmobile/releases/latest/download/ShareScreenLocal.apk

Open it on the phone, then allow "Install unknown apps" for your browser or file manager if Android asks.

## How to use

1. Put the sharing phone and viewers on the same Wi-Fi.
   No Wi-Fi? Turn on the sharing phone's **Hotspot** (mobile data can stay off) and have viewers join it.
2. Open **ShareScreen Local** and tap **Start sharing**, then allow screen capture.
3. Viewers scan the QR code or type the address shown (for example `http://192.168.1.23:8080`)
   into any browser.

### Features
- Works in any browser: Chrome, Safari (iPhone/iPad), Firefox, Edge, and smart TV browsers.
- Several viewers at once.
- Optional **PIN** so only people you tell can watch.
- **Pause** hides your screen without disconnecting viewers (also from the notification).
- Optional **sound** sharing (Android 10+; only from apps that allow capture, e.g. most games and video players
  but not some protected apps). Viewers tap "Sound" to hear it.
- **Hardware H.264 video** (default): smooth 60 fps with little data and battery use.
  "Compatible (JPEG)" mode is still there for very old browsers.
- Frame rates from 5 up to **60, 90 and 120 fps**; the app and the viewer page show the real fps being sent. 60+ fps needs a fast phone,
  good Wi-Fi and Medium/Low resolution, and viewers only see as many fps as their screen refreshes
  (most screens are 60 Hz; 120 needs a 120 Hz viewer screen).
- Resolution and quality settings for slow networks or to save battery.
- Follows screen rotation.
- **In-app updates**: "Update available" appears in the app when a new release is out.
- **Adapts to busy Wi-Fi**: lowers the video bitrate when a viewer can't keep up and raises it
  again when the network recovers. Video/sound packets are marked for Wi-Fi priority queues (WMM).

### Limits
- Apps with copy protection (Netflix, some banking apps) appear black. That's Android's rule.
- Guest Wi-Fi networks often block devices from seeing each other. Use the main network or the hotspot.
- About 0.2–0.5 s delay: good for showing things, not for fast competitive gaming.

## Building

GitHub Actions (`.github/workflows/build.yml`) builds a release APK on every push and publishes it
as a GitHub release. To build locally: `./gradlew assembleRelease` with the Android SDK (API 35) installed.

### In-app updates and signing
The app checks this repository's latest release on launch (and from "Check for updates" at the
bottom of the screen), downloads the APK and installs it over the current version. Android only
allows that when both versions are signed with the same key, so add one repository secret
(Settings → Secrets and variables → Actions → New repository secret):

- `KEYSTORE_BASE64`: a base64-encoded PKCS12/JKS keystore with alias `sharescreen` and password
  `sharescreenlocal` (or also set `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`).

```
keytool -genkeypair -keystore release.jks -storetype PKCS12 -alias sharescreen -keyalg RSA \
  -keysize 2048 -validity 20000 -storepass sharescreenlocal -keypass sharescreenlocal -dname "CN=ShareScreen Local"
base64 -w0 release.jks   # paste the output as KEYSTORE_BASE64
```

Without the secret every build gets a temporary key, so updating needs an uninstall first.

## How it works
**Fastest (default): WebRTC.** MediaProjection draws the screen into a GPU texture
(SurfaceTexture), which goes straight to WebRTC's hardware H.264 encoder and out as RTP over UDP.
Lost Wi-Fi packets are re-sent individually (no TCP head-of-line stalls), WebRTC's congestion
control adapts the bitrate, packets are DSCP-marked for Wi-Fi priority queues, and the browser's
real-time video path shows frames with a ~10 ms jitter buffer. Signaling is a single HTTP
request (`POST /rtc`, offer in, answer out; no STUN/TURN, local network only). Works on plain
`http://` pages.

**Automatic fallback: MP4 stream.** If WebRTC can't connect in a browser, the page switches to
`/video`: the same GPU frames are drawn into a second hardware H.264 encoder (only while such
viewers exist), wrapped as fragmented MP4 and played with Media Source Extensions.

**Other engines (Settings):** "Fast: MP4 video stream" sends the screen straight into the
hardware encoder for `/video` only; "Compatible: JPEG" streams MJPEG for very old browsers.
If an encoder accepts its settings but produces no frames (some vendor encoders), the app
moves on to the next encoder on the phone automatically.
