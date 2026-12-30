# SpareScope: phone camera as a Wi-Fi inspection microscope

Turns a phone on a top-down stand into a PCB inspection microscope. The phone streams
its camera over your Wi-Fi; you watch and control it in a browser on your Mac, PC,
laptop, tablet or another phone. Both phone apps speak the same protocol, so the one
viewer works with the iPhone and the Android phones.

```
microscope/
  viewer/index.html        browser viewer (served by the phone; also works opened as a file)
  android/                 Android app (Kotlin, CameraX + Camera2 manual controls)
  ios/                     iPhone app (Swift, SwiftUI + AVFoundation), XcodeGen project
  tools/mock-phone/        desktop stand-in for a phone (same server code, fake circuit board)
```

## Quick start

1. Install the app on the phone (steps below), put the phone on the stand, open the app.
2. The phone shows an address such as `http://192.168.1.23:8080/` and a QR code.
3. Open that address in any browser on the same Wi-Fi (or scan the QR with a tablet).
   No Wi-Fi? Turn on the phone's hotspot and join it from the laptop; the app shows the hotspot address too.
4. In the viewer: pick the lens, press **Manual** focus and move the focus slider (or `[` `]`),
   then **Lock auto** exposure. Double-click anything to focus on it.

Other ways to watch the same stream:

* VLC: *Media › Open Network Stream* → `http://PHONE:8080/stream.mjpg`
* OBS: *Media Source* (untick "Local file") or *Browser Source* with the same URL. OBS Virtual Camera then makes it a webcam for Zoom/Meet.
* A still: `http://PHONE:8080/snapshot.jpg`

## iPhone over USB (no Wi-Fi lag)

If the Wi-Fi is slow, plug the iPhone into the Mac, open the app, and run:

```
python3 tools/usb-bridge/usb_bridge.py
```

Then open `http://localhost:8090/`. The picture comes through the cable, the phone charges, and because
localhost counts as a secure page, one-click copy works. For Android use `adb forward tcp:8090 tcp:8080`.

## Smooth video (H.264, iPhone, optional)

Sends only what changes, so it needs about a quarter of the Wi-Fi. Open the phone's address as usual and press
Camera > **Smooth video**; press it again for the normal stream. It is off by default and remembered per browser.
On plain http the browser's video player is used (MSE); on localhost or a saved viewer file, WebCodecs, which is
slightly quicker. Viewers on the normal stream get about 5 fps while someone else is using video.

Protocol: `{"t":"codec","c":"h264"|"jpeg"}` picks the stream, `{"t":"key"}` asks for a keyframe. Video frames
use the same 16-byte header, followed by Annex B H.264 instead of a JPEG.

## Read text (iPhone)

**Read text** finds chip markings, labels and barcodes in view at any angle, using Apple's on-device recognition
(offline). Drag a box to read one spot. Always check part numbers by eye. Protocol: `{"t":"cmd","c":"read","x","y","w","h"}`
(0..1 of the stream frame), answered with `{"t":"read","items":[{text,kind,conf,x,y,w,h}]}`.

## Let Claude use the camera (Mac)

`tools/claude-camera/camera.py` gives Claude tools to look, record a burst (up to 60 fps on iPhone) and study the timed
frames, so it can check what a robot arm or board really did. Claude reads still pictures, not video: a recording comes back
as one sheet of numbered, timed frames plus when movement began and ended, and any other frame can be asked for.
Needs Xcode and Pillow. Add it to Claude Code:

```
claude mcp add -s user microscope-camera -- /opt/homebrew/bin/python3 "$PWD/tools/claude-camera/camera.py"
```

Clips (the newest 30) and part photos are kept in `~/Pictures/Microscope`. The phone is found by its last address or by
Bonjour. **It is not a safety device**: pictures arrive late and can be missed, so keep a real stop switch.

**Photos of parts:** `camera_photo` saves a full-resolution photo on your computer. If you have your own inventory app with an
upload inbox, set `partloom_url` and `partloom_token` in `~/.config/microscope/config.json` and a second tool can send it
there. Without both, that tool is not offered and nothing is uploaded.

## Android

If a browser can't open the address but the phone is on the same Wi-Fi, the router may be keeping devices apart ("AP" or
"client isolation"). "WPA/WPA2 mixed" Wi-Fi security can cause the same thing: switching the router to WPA2 with AES only
fixed it in one case. With a USB cable it still works: `adb forward tcp:8088 tcp:8080`, then open `http://localhost:8088/`.

Open `android/` in Android Studio (Ladybug or newer) and press Run, or from a terminal:

```
cd android
./gradlew installDebug          # phone plugged in with USB debugging on
```

### A spare phone that stays on the stand

The Android app looks after itself: the camera rests 90 s after the last viewer leaves (about 3% CPU) and is back in under a
second when someone looks; the phone's screen goes black after 2 minutes untouched (tap to see it), which saves an OLED from
burn-in; it slows down above 43 °C; and it restarts the camera if frames stop. To have it reopen by itself after a phone restart
or crash, press **Auto-start** in the app and allow "Display over other apps". A phone with a PIN must be unlocked once first.
If colours look tinted, use Exposure and colour > **Pick white** on a sheet of paper under the working light; it is remembered.

`./gradlew assembleRelease` gives `app/build/outputs/apk/release/app-release.apk`, signed with
your own debug key. It can't be installed over the APK from Releases, which has a different key; uninstall that first. Min Android 8.0, target 15.

The viewer page is packed into the APK from `../viewer`, so keep the folder layout.

## iPhone (free Apple ID, no paid account)

On a Mac:

```
brew install xcodegen
cd ios && xcodegen          # creates Microscope.xcodeproj
open Microscope.xcodeproj
```

In Xcode: target *Microscope* › *Signing & Capabilities* › Team = your Personal Team
(change the bundle id if Xcode says it is taken). Plug in the iPhone, pick it as the
run destination, press Run. On the phone: *Settings › General › VPN & Device Management*
› trust your developer certificate, and *Settings › Privacy & Security › Developer Mode* on.
Free-account apps expire after 7 days; press Run again to renew.

Allow **Camera** and **Local Network** when asked. If the viewer can't connect, check
*Settings › SpareScope › Local Network* is on.

## Try the viewer without a phone

```
cd tools/mock-phone
./gradlew run         # needs Java 17+; or ./gradlew installDist && build/install/mock-phone/bin/mock-phone
```

Open `http://localhost:8080/`. The fake board has a ruler (1 mm ticks) for calibration, a
"tall" left half and a flat right half (best focus 0.40 and 0.70) so focus peaking and
focus stacking can be tried for real.

## Viewer features

* Lens picker, stream size (480p to the largest the lens allows), JPEG quality, fps cap, torch
* Focus: continuous AF, manual focus slider with fine steps, "AF then lock", double-click to focus at a point
* Exposure: auto, EV, lock, or manual ISO + shutter; white balance auto/lock/presets
* Lens zoom and **sensor crop** (1:1 pixel window of a high-res frame, moved with arrow keys)
* Phone processing (Android): noise reduction, sharpening and OIS on/off
* View: rotate, mirror, wheel zoom/pan, pinch on touch screens, freeze
* **Enhance** (✨ or E): lines up 24 frames, averages them and undoes lens blur, then freezes on the result (about 2 s; keep
  things still). Cleaner and crisper, but it cannot add detail the lens never saw
* **Best** zoom: the most lens zoom that still shows real detail; past it the picture only gets bigger
* **Stabilise** (View > Shake): holds the picture still when a bendy arm sways, plus the phone's own OIS if it has one
* Live look (GPU): brightness, contrast, gamma, saturation, unsharp mask, local contrast,
  temporal frame averaging (motion-aware denoise), grey/invert/false colour/edges/R/G/B modes
* **Only picture** (W): full screen with every bar and button hidden; touch or move the mouse for the exit button, or press Esc
* Overlays: grid, crosshair, calibrated scale bar, focus peaking, exposure warning (blown/crushed), histogram
* Measure: calibrate once on a ruler, then measure in mm/µm; text labels; kept across lens crops
* Compare with a golden board: blend, difference, wipe, flicker, with pixel nudging
* Focus stacking from a range of focus distances (all-in-focus PNG)
* Chip marking OCR (Tesseract.js, loads from the internet once) with datasheet search links
* Save PNG of the view, full-resolution phone photo (also saved in the phone's gallery), record video
* **Copy for AI apps** (📋, or Ctrl/⌘+C): puts the picture on the clipboard to paste into ChatGPT, Claude,
  Gemini and so on. Choose "What I see" (filters, measurements and labels, cut to the picture) or
  "Clean camera frame" (the stream frame at full stream size, no overlays).
* **Batch photos**: N shots every X seconds, as camera frames (fast), the view as PNG, or
  full-resolution phone photos. Downloaded as one zip with `shots.csv` (time, focus, ISO, shutter per shot).
  Good for time-lapse of a reflow, or a set of angles to send to an AI app in one go.

### Copying to the clipboard: where one click works

Browsers only let a page write images to the clipboard on a "secure" page (https, localhost or a
file on your computer). The viewer comes from the phone over plain http, so:

| Viewer | What 📋 does |
|---|---|
| Mac/PC/laptop, page opened from the phone | Opens the picture: right-click › Copy Image, then paste. Or press **Save viewer to this device** once and open the saved `SpareScope viewer.html`: from then on 📋 copies in one click. The saved file remembers the phone's address (type a new one in the address box if the phone's IP changes). Chrome may ask once to allow access to devices on your local network: allow it. |
| iPhone/iPad Safari, Android Chrome | Opens the picture: press and hold › Copy, then paste in the AI app. |
| Saved viewer file, or the mock on localhost | One click; then Ctrl/⌘+V in the AI app. |

Keyboard: Ctrl/⌘+C copy · B start/stop batch · Space freeze · E enhance · S PNG · Shift+S phone photo · R record · 0 fit · [ ] fine focus ·
{ } coarse focus · A autofocus · L AF+lock · G grid · X crosshair · K peaking · Z exposure warning ·
M measure · C calibrate · T label · O OCR · V pan · arrows move the sensor crop · Shift+arrows nudge reference · P panel.

## Protocol

HTTP on port 8080 (falls back to another port if busy):

| Path | What |
|---|---|
| `/` | viewer page |
| `/ws` | WebSocket. Binary messages = 16-byte header (int32 seq, int64 capture time ms, uint16 w, uint16 h, big-endian) + JPEG. Text = JSON. |
| `/stream.mjpg` | MJPEG |
| `/snapshot.jpg` | newest frame |
| `/api/state` | state JSON |
| `/photos/NAME` | full-res photo from a capture |

JSON from the viewer: `{"t":"set","k":"focus","v":0.42}`, `{"t":"cmd","c":"capture"|"af"|"afLock","x":..,"y":..}`,
`{"t":"ack"}` after each frame (the phone keeps at most 2 frames unacknowledged, so the picture never
lags behind on a slow link), `{"t":"ping","id":..}`. The phone sends `state`, `photo`, `pong`, `info`, `error`.

Settings keys: `camera res q fps focusMode focus aeMode ev aeLock iso shutterUs awb torch zoom crop cx cy`
and on Android also `nr edge ois`. `focus` is 0 (far) to 1 (closest) on both platforms.

The stream is sent in the sensor's own landscape orientation; rotate it in the viewer.
Nothing is encrypted or password-protected: use it on your own network.

## What was and wasn't tested

* Viewer + stream server: run end to end in headless Chromium against the mock phone (connect,
  stream, filters, peaking, calibration to 16.00 mm on a 16 mm chip, crop, compare, focus stack,
  PNG/photo download, rotate/mirror). The WebSocket flow control and MJPEG were also checked from Node and curl.
* Copy and batch: tested in headless Chromium. One-click copy put a 1056×594 PNG (view) and a 1920×1080 PNG
  (clean frame) on the clipboard on a secure page; on a plain-http page the picture opened for manual copy;
  the saved viewer file streamed from the phone and copied in one click. Batch zips of frames, view PNGs and
  phone photos passed `unzip -t`. Safari and real phones weren't available to test.
* iPhone 17: in daily use since Dec 22, 2026 (both streams, 60 fps recording, photos, Read text).
* OnePlus 6T (Android 11): run Dec 22, 2026 over USB: both streams at 24 fps, lens sizes, manual focus, photo, torch, crop.
  Its camera tops out at 30 fps. Turning noise reduction off breaks autofocus and can warp the picture on this phone, so
  the app keeps it on Fast there. Works over Wi-Fi too (about 21 fps).
  The phone's own autofocus missed 5 times in 6 at 16 cm, so the Android app has its own: it sweeps the lens and keeps the
  crispest position. Its lens can also stick and report a position it is not at, so from 1.1, when the quick look nearby isn't
  clear-cut, the app swings the lens end to end, climbs in small steps and stops on the sharpest picture. At 29 cm, zoom 8: 0 of 5
  sharp before, 4 of 4 after, about 15 s each. At 18 cm: 5 of 5, about 17 s each. It refocuses only after the scene changes and settles;
  use Lock while soldering.
  **Its camera freezes for about 35 s at high zoom** (7.2x at 1080p froze within seconds every time; 2.4x and 4.3x did not), so past
  the sensor's own detail the app cuts out the middle of the picture itself instead of asking the camera to enlarge. After that:
  100 s at 7.2x with constant refocusing and 5 min of random zooming with two viewers, no freeze. In Smooth video, a fast zoom
  can still pause the picture for up to a second. If frames ever stop, the viewer says "Not live" and the camera restarts.
  The stabiliser was tested with a simulated sway, not yet with a real one.
* Viewing: both phones' links open on a Samsung Galaxy Tab S4, and the OnePlus link opens on the iPhone.
* Nothing Phone 2: not tried yet.
