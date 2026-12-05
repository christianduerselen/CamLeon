# CamLeon

Android app for sports recording with the **XbotGo Chameleon** gimbal as hardware: tracking, RTMP
streaming and local recording, plus a browser control page with live preview in the local network.

> CamLeon is an independent private project and is not affiliated with or endorsed by XbotGo.
> Run either CamLeon or another app on the gimbal at a time — both use the same Bluetooth connection.

- Phone (landscape on the Chameleon) runs the app; everything is also controllable from a browser:
  `http://<phone-ip>:8080` (QR code in the app).
- Tracking runs on the gimbal itself; the app talks to it over BLE (protocol: [docs/ble-protocol.md](docs/ble-protocol.md)).
- The app remembers the gimbal and reconnects to it on its own, also with the screen off. Searching for a
  new gimbal needs the screen on (Android allows no unfiltered Bluetooth scan in screen-off); the app says so.
- Camera: the rear camera is selectable when the phone exposes several to apps (labelled by field of
  view and megapixels), and a zoom crops the sensor image before scaling — live, for stream, recording
  and preview alike, lossless up to about 2× at 1080p. The gimbal tracks with its own camera.
  Focus: on automatic the camera focuses continuously by itself from 1× on; below 1×, on the wide
  lens, CamLeon sets a fixed far focus (sharp from well under a metre to infinity), because the wide
  lens's auto-focus is not dependable everywhere — on a Pixel 9 it could stay at its close-up limit
  after the switch from the main lens and leave the picture blurred (since 1.8.1). Since 1.9.0 the
  focus can also be held by hand from the remote view: a near–far slider, or a tap on a spot in the
  picture whose distance then becomes the slider value. The status shows the mode as `preview.focus`
  ("auto", "fixed … dpt", "manual … dpt").
- Audio (since 1.9.0): stream and recording always carry an audio track; "audio off" silences the
  microphone. So audio can be switched at any time, also while streaming or recording. The
  microphone stays open while audio is off (Android shows its microphone indicator).
- Streaming/recording: RootEncoder (H.264/AAC), one encoder shared by stream and recording. Since
  1.8.0 every frame keeps the camera's capture time on its way through the encoder, so stream and
  file have the camera's frame spacing (before, the time a frame left the encoder was used, which
  made the spacing uneven).
  Preview to the browser: WebRTC at 30 fps, resolution/bitrate per the "Browser preview" setting
  (360p · 0.8 Mbps … 1080p · 4 Mbps, default 540p · 1.5 Mbps; never above the capture resolution;
  a change applies to open viewers at once) — per viewer (each open browser
  tab adds its own encoder on the phone; a tab that is closed or navigates away frees it at once, a
  crashed tab or lost Wi-Fi after about 15 s).
- Qualities: 720p30, 1080p30 and 1080p60. 1080p60 is only offered when the camera supports 60 fps
  at 1080p for apps (e.g. moto g51 5G: yes; Galaxy S22 Ultra: no). At 60 fps the exposure time is
  at most 1/60 s, so in dim light the picture gets darker or noisier than at 30 fps.
  Since 1.7.1 every quality asks the camera for a fixed frame rate where it has one ("60 to 60"
  rather than "15 to 60", which let a Pixel 9 fall back to 30 in dim light; a dark scene then gets
  darker instead of slower) and, where the camera offers it, captures one size larger than the
  output (for example 2688x1512 for 1080p) and scales down: a camera may read its sensor at a low
  resolution when the stream is only as large as the output (Pixel 9 ultra-wide at 1080p60 and
  720p30: soft and noisy, worse with zoom). The status shows the size in use as `preview.capture`.
- Video bitrate (since 1.7.0): "Automatic" uses the quality's own (2.5 / 4.5 / 6 Mbps), or pick
  2.5 … 20 Mbps. It applies to stream and recording alike (one encoder) and can be changed while
  they run. Fast pans, 60 fps and a noisy picture in dim light need more; a stream needs an upload
  that carries it.

## At a glance

The live picture in these screenshots is a drawn placeholder (`docs/tools/placeholder-court.svg`); the
real thing shows the camera. App and browser pages come in English, German, French, Spanish, Italian,
Portuguese (Brazil), Dutch, Polish and Turkish: the app follows the phone's language (or its per-app
language setting on Android 13+), the pages follow the browser's language with a selector at the top.

<p align="center"><img src="docs/img/app.png" alt="CamLeon app on the phone: live picture, QR code for the browser control, the three switches, status" width="900"></p>

*The app on the phone (landscape, mounted on the gimbal): live picture and QR code for the browser
control on the left, the three switches Tracking / Streaming / Recording and the status on the right.*

<table>
<tr>
<td width="55%" valign="top"><img src="docs/img/control-page.png" alt="Browser control page: gimbal link, live preview, pad, the three switches, status, settings"></td>
<td width="45%" valign="top"><img src="docs/img/remote-portrait.png" alt="Remote view on a phone in portrait: the picture as a band in the middle, controls below"></td>
</tr>
<tr>
<td><em>Control page <code>http://&lt;phone-ip&gt;:8080</code>: gimbal link, live preview, pan/tilt pad, the three switches, status, settings.</em></td>
<td><em>Remote view <code>/remote</code> on a phone held upright: the controls sit in the black area below the picture.</em></td>
</tr>
</table>

<p align="center"><img src="docs/img/remote-landscape.png" alt="Remote view on a tablet in landscape: full-screen picture with half-transparent switches, battery, pad and speed" width="900"></p>

*Remote view on a tablet: the picture fills the screen, the switches, battery, pad and speed float on top.*

<p align="center"><img src="docs/img/recordings.png" alt="Recordings page: list of MP4 files with play, download and delete" width="820"></p>

*Recordings page `/recordings`: play in the browser, download, delete.*

## How it works

![System overview: gimbal, phone with the CamLeon app, browser, RTMP server and MP4 files](docs/img/system-overview.svg)

The gimbal tracks on its own; the phone selects the mode, starts and stops it and sends manual pan/tilt
over Bluetooth LE. Everything the phone does is controllable from a browser in the same Wi-Fi.

![Video path: one camera, one H.264 encoder for stream and recording, one WebRTC encoder per browser viewer](docs/img/video-path.svg)

One camera feeds everything: the H.264 encoder for stream and recording at the full capture format,
and one WebRTC encoder per browser viewer at the preview quality (30 fps, no audio).

![Browser pages: control page, remote view, recordings, all on the REST API](docs/img/browser-pages.svg)

## Background operation and quitting

CamLeon keeps running when its window is closed (Back, Home) or the screen is locked: a foreground
service (notification "CamLeon is running") holds camera, stream, recording, gimbal link and the
browser control page. Without it Android would take the camera away a few seconds after the screen
locks.

Swiping CamLeon away from the recent apps ends it, like any other app — but orderly: tracking stops, a
running recording is finished, the stream stops, the gimbal is disconnected. For unattended use switch
on **Keep running in background** (settings → Phone, also on the control page): then only **Quit**
ends CamLeon — in the notification or in the app (bottom right, asks for confirmation while
streaming, recording or tracking). Avoid Android's "Force stop" (or reinstalling) during a recording:
the MP4 is then not finalized and usually does not play.

## Build

Requirements: Java 17 or newer (built with Android Studio's JBR 21), Android SDK platform 37.2 (the build
fetches it when the SDK licences are accepted), .NET SDK with the `nbgv` tool. Toolchain since 1.8.0:
Gradle 9.9, Android Gradle plugin 9.5 with its built-in Kotlin 2.5.

```
dotnet tool install -g nbgv            # once
gradlew assembleRelease                # → app/build/outputs/apk/release/app-release.apk
gradlew assembleDebug                  # → app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` must point to the SDK with forward slashes (`sdk.dir=C:/Users/.../Android/Sdk`).

### Versioning (Nerdbank.GitVersioning)

`version.json` holds major.minor.patch. The build asks `nbgv get-version`:

| Build on | versionName | versionCode |
|---|---|---|
| `main` or tag `vX.Y.Z` | `1.0.0` | major·10 000 000 + minor·100 000 + patch·1 000 + git height |
| any other branch | `1.0.0-g<commit>` | same formula |
| debug build type | name + `-debug` | same |

Release: bump `version.json` if needed, commit on `main`, `git tag v1.0.0`, `gradlew assembleRelease`.
Without `nbgv` the build still works but reports `0.0.0-dev`.

### Signing

Release builds are signed with the key referenced by `keystore.properties` in the repo root
(**not** in git). Template:

```
storeFile=C:/_WORK/CamLeon-signing/camleon-release.jks
storePassword=...
keyAlias=camleon
keyPassword=...
```

Keep the keystore and its password backed up: every future update must be signed with the same key,
otherwise Android refuses to install it over the existing app.
Without `keystore.properties` `assembleRelease` produces an unsigned APK.

## Install / update

```
adb install -r app/build/outputs/apk/release/app-release.apk
```

or copy the APK to the phone and open it (allow "install unknown apps" for the file manager once).
Debug builds use the application id `de.camleon.app.debug` and install side by side with the release
(`de.camleon.app`). Run only one of them at a time: both use the camera, the gimbal link and port 8080.

### Update check and self-update

At app start CamLeon asks GitHub once whether a newer release exists (`api.github.com`, nothing but the
request itself is sent; switch it off under Settings → Phone or with `updateCheck=false`). "Check now"
next to the version does the same on demand. When a newer release exists, the app shows a dialog with
two ways to get it:

- **Open download page** — the release page in the phone's browser; download and install by hand as above.
- **Download and install** — CamLeon downloads the release's APK, checks it (size, checksum, package,
  higher version) and hands it to Android as an in-place update; settings and the remembered gimbal
  stay. Android asks once to allow CamLeon to install apps, verifies the signature itself and may ask
  for confirmation. The installation ends the app, so it is not offered while stream or recording
  run, and CamLeon has to be opened again afterwards — a notification offers it (Android does not let
  an app that was just replaced bring its camera back by itself). Release builds only.

"Later" hides the dialog until the next app start. "Skip this version" hides it for good: CamLeon asks
again only when a release newer than the skipped one appears ("Check now" and the "Update …" button next
to the version still bring the dialog back). The control page shows a note with a link to the release
page — not for a skipped version; installing is deliberately offered on the phone only. The status has
the block `update`: `installed`, `state` (`idle`, `checking`, `current`, `available`, `failed`), and for
an available release `latest`, `pageUrl`, `selfUpdate`, `ignored`.

## Debug builds only

- Developer card on the web page: open `http://<phone-ip>:8080/?dev` (protocol tools, raw BLE frames,
  protocol log).
- Developer endpoints (`/api/ble/send|op|crcinit|log`, `/api/webrtc/stats`, `/api/video/orient`,
  `/api/video/capture?w=&h=` to force a capture size, `/api/video/feed?stall=true|kick=true|auto=`
  to test the encoder feed watchdog) answer 404 in release builds.

## REST API (all builds, no authentication — LAN only)

```
POST /api/tracking?on=true|false
POST /api/streaming?on=true|false
POST /api/recording?on=true|false
GET  /api/status
POST /api/settings?quality=P1080&bitrate=8000&audio=true&previewQuality=P540&url=rtmp://...&sport=BASKETBALL&variant=full_high&youth=false&yawRange=120&acceleration=800&screenMode=ON&keepInBackground=false&camera=<id>&zoom=1.5&keepTilt=true&speed=50&focus=auto|manual&focusDiopters=0.5&guides=true|false&updateCheck=true|false
POST /api/focus?mode=auto | ?mode=manual&d=<dioptres> | ?x=0..1&y=0..1   (focus, see below)
POST /api/gimbal/move?yaw=-100..100&pitch=-100..100      POST /api/gimbal/stop
POST /api/gimbal/home?axis=yaw|pitch                     POST /api/gimbal/home/cancel
GET  /api/snapshot.jpg                                    (current camera frame at capture resolution)
GET  /api/recordings                                     GET  /api/recordings/file?name=…[&download=1]
POST /api/recordings/delete?name=…
POST /api/update/check                                   (ask GitHub for the latest release now; result in status `update`)
```

`bitrate` is the video bitrate in kbit/s (500–30000; `0` = automatic, the quality's own). The status
reports it as `settings.bitrateKbps` (as set) and `settings.videoBitrateKbps` (what the encoder gets).

Focus (since 1.9.0): `mode=auto` lets the camera focus by itself; `mode=manual&d=` holds the lens at a
distance given in dioptres (1 / metres: `0` = infinity, `0.5` = 2 m, `2` = 50 cm); `x`/`y` name a spot in
the picture (from the top left, 0..1): the camera focuses there once and the distance it finds becomes
the manual value. The mode is saved. The status has `settings.focusMode` / `settings.focusDiopters`,
`preview.focus`, `preview.focusDiopters` (where the lens stands now), `preview.focusNearestDiopters`
(the lens's close-up limit) and `preview.focusPoint` (`state`: `focusing`, `failed` or empty).
`audio=true|false` works at any time; `false` silences the microphone, the audio track stays.

Guide lines: `guides=true|false` (status `settings.guideLines`) lays dashed lines over the live picture
in the app, on the control page and in the remote view — for aligning the camera at mounting: a square
grid around the picture centre (spacing = a sixth of the picture height), the two centre lines coloured,
a ring on the centre. One saved switch for all three: the grid button in the top right corner of the
app's preview, "Guide lines" in the live preview card, the grid button in the remote view's top strip.
The lines are drawn by the viewer only; stream, recording and snapshot never contain them.

### Recordings

The browser page `http://<phone-ip>:8080/recordings` (button "Recordings" next to the recording switch)
lists the files in `Movies/CamLeon` and lets you play them in the browser, download and delete them.

- `GET /api/recordings` → `{"recordings":[{"name","size","modified","durationMs","recording","playable","deletable"}],"totalBytes"}`.
  `playable: false` marks a file whose recording was cut off (no MP4 index; most players refuse it).
- `GET /api/recordings/file?name=` serves the MP4 with HTTP range support (seeking, resumable
  downloads); `download=1` sends it as an attachment. The file being recorded is not served (409).
- `POST /api/recordings/delete?name=` deletes a file (409 while it is being recorded).
- Without extra permission Android shows CamLeon only the files it recorded in the current
  installation. With the "Videos" permission (asked at start) older files are listed and served too,
  but Android only lets you delete those on the phone (`deletable: false`, delete returns 403).

### Remote view (since 1.3.0)

`http://<phone-ip>:8080/remote` (button "Remote" in the live preview card): the live picture fills the
screen and the controls float on top, half-transparent — for correcting the camera during a game from a
phone or tablet. Top strip: back link, the switches Tracking / Stream / REC / Audio (stopping the stream
or the recording and switching the audio off ask for confirmation), gimbal and phone battery. Bottom
right: pad (hold to move, arrow keys on a PC). Bottom left, since 1.9.0: focus (Auto on/off, a near–far
slider that shows where auto-focus stands and switches Auto off when moved, and a tap button — tap it,
then a spot in the picture, and that spot's distance becomes the slider value), zoom (slider and − / +
in steps of 0.1, live also while streaming or recording) and the pad speed. The page keeps the screen
awake while it is visible.
Android/desktop have a fullscreen button; iOS Safari has no page fullscreen — add the page to the home
screen instead (Share → "Add to Home Screen"), it then runs without browser bars.
The pad and preview logic is shared with the main page (`web/control.js`).

### Status: phone health (since 1.1.0)

`GET /api/status` contains a `phone` block for remote monitoring (e.g. a stream portal):

```json
"phone": {
  "battery": 87, "powered": true, "thermal": "none",
  "storageFreeBytes": 52345678901, "recordMinutesLeft": 1530
}
```

- `battery`: percent; `powered`: external power connected (also when full or when the phone pauses
  charging). The `gimbal` block uses the same two fields with the same meaning (see below).
- `thermal`: Android thermal status `none`, `light`, `moderate`, `severe`, `critical`, `emergency`,
  `shutdown` (`unknown` if not reported). From `severe` on the phone throttles hard.
- `storageFreeBytes`: free shared storage where `Movies/CamLeon` lives;
  `recordMinutesLeft`: free space at the configured quality (video + audio bitrate).

`preview.encoderFeed` (since 1.7.1) reports the path from the camera to the stream/recording encoder
and the phone's own preview: `active` (something is being fed), `alive` (frames are arriving) and
`kicks`. That path can stall while the browser preview keeps running; the app notices within about a
second and restarts it by itself, counting each time in `kicks`.

The `gimbal` block has `battery` (percent, opcode `0x67`) and, since 1.1.0, `powered`
(USB power connected to the gimbal, opcode `0x66`; null until the first report). The gimbal reports
both every 10 s, so a change shows up within about 10 s. Treat `battery` as an estimate: it jumps up
when power is connected and does not drop back right after unplugging
(see [docs/ble-protocol.md](docs/ble-protocol.md)).

## License

MIT — see [LICENSE](LICENSE).

Screenshots in `docs/img` are made with `docs/tools/screenshots.py` (headless Chrome against the running
app, live picture replaced by the placeholder); the app picture is an `adb screencap` with the placeholder
pasted over the preview.

`app/src/main/java/org/webrtc/FpsCamera2Session.java` is a modified copy of WebRTC's
`Camera2Session` (BSD-3-Clause, © The WebRTC project authors; original header kept).
