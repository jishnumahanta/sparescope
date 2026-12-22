<div align="center">

<img src="media/icon.png" width="88" alt="SpareScope icon">

# SpareScope

**Turn the spare phone in your drawer into a PCB microscope.**

It sits on a stand, streams its camera over your Wi-Fi, and you inspect the board in any browser.<br>
Nothing to install on the computer. No account.

[![Download the Android APK](https://img.shields.io/badge/Download-Android_APK-2dd4a8?style=for-the-badge&logo=android&logoColor=white)](https://github.com/jishnumahanta/sparescope/releases/latest)
[![Build for iPhone](https://img.shields.io/badge/Build-for_iPhone-1f2937?style=for-the-badge&logo=apple&logoColor=white)](#iphone)

![Android 8+](https://img.shields.io/badge/Android-8%2B-3ddc84) ![iOS 17+](https://img.shields.io/badge/iOS-17%2B-lightgrey) ![Release](https://img.shields.io/github/v/release/jishnumahanta/sparescope?color=2dd4a8)

<img src="media/hero.gif" width="760" alt="A phone on a stand above a circuit board, then the board shown live and close up on a screen">

[Watch the video](#watch-it-work) · [Features](#what-it-does) · [Set it up](#set-it-up) · [Tips](#get-a-good-picture) · [Problems](#if-something-goes-wrong) · [For developers](#for-developers)

</div>

---

## Why

A phone you no longer use still has a good camera. Plenty of apps can turn it into a webcam, but a webcam only shows video. SpareScope adds what you need at an electronics bench: reading a chip, measuring a gap, comparing with a good board, and writing down what you found.

## Watch it work

https://github.com/user-attachments/assets/8e5b1aef-5da3-4661-8973-8609ae1407aa

<sub>1 min 23 s. Some clips are sped up.</sub>

## What it does

<table>
<tr>
<td width="50%"><img src="media/zoom.gif" alt="Zooming from the whole board to a few parts"><br><b>Zoom right in</b><br>Go from the whole board to a single part. <b>Best</b> picks the highest zoom that still shows real detail.</td>
<td width="50%"><img src="media/read-chip.gif" alt="A list of chip markings found on the board"><br><b>Read chip markings</b><br>The phone reads the text offline and lists it, with a search link for each. Check part numbers by eye: 8 and B look alike.</td>
</tr>
<tr>
<td><img src="media/measure.gif" alt="A 30 mm line measured on a cutting mat"><br><b>Measure in millimetres</b><br>Drag across something you know, such as a ruler, then measure anything else in view.</td>
<td><img src="media/enhance.gif" alt="Slider comparing the live picture with the enhanced one"><br><b>Enhance</b><br>Joins 24 frames into one cleaner, crisper picture. Hold still for about three seconds.</td>
</tr>
<tr>
<td><img src="media/views.gif" alt="The same board with focus peaking, edges, false colour and inverted"><br><b>See what the eye misses</b><br>Focus peaking, edges, false colour and invert help you spot cracks, scratches and faint text.</td>
<td><img src="media/report.gif" alt="Adding a passed finding to an inspection report"><br><b>Write inspection reports</b><br>Save views with a note and a pass or fail, then export them as a PDF.</td>
</tr>
</table>

**Also in there**

- **Compare with a good board:** blend, difference, wipe or flicker between a reference picture and the live one
- **Focus stacking:** tall parts and the board behind them, sharp in one picture
- **One-click setups** for soldering, solder joints, chip text, scratches and low light
- **Manual control** of focus, exposure and white balance, plus the phone's torch
- **Save anything:** PNG, full-resolution photo, video, or a timed batch of photos in one zip
- **Stabiliser** for a wobbly phone arm, and an **only picture** mode for a clean full screen
- **Works with other apps:** open the stream in OBS or VLC
- **Optional:** let Claude look through the camera from a Mac ([how](source/README.md#let-claude-use-the-camera-mac))

## Set it up

### You need

- A spare phone: **Android 8 or newer**, or **iOS 17 or newer**
- A stand or phone arm that can point the camera straight down
- A computer, tablet or second phone with a browser, on the same Wi-Fi

### Android

1. On the phone, download **`SpareScope-1.0.apk`** from the [latest release](https://github.com/jishnumahanta/sparescope/releases/latest).
2. Open it. Android will ask you to allow installing from this source.
3. Open SpareScope and allow the camera.
4. On your computer, type the address the phone shows, such as `http://192.168.1.23:8080`. On a tablet or another phone, scan the QR code.

The live picture appears in the browser.

### iPhone

There is no App Store version, so you build it yourself. You need a Mac with Xcode and [Homebrew](https://brew.sh). A free Apple ID is enough.

```bash
brew install xcodegen
git clone https://github.com/jishnumahanta/sparescope.git
cd sparescope/source/ios
xcodegen
open Microscope.xcodeproj
```

1. In Xcode, open **Signing & Capabilities** and choose your own team. If the bundle ID is taken, change it.
2. Connect the iPhone, select it at the top and press **Run**.
3. On the iPhone, allow **Camera** and **Local Network**, then open the address it shows.

With a free Apple ID the app stops after 7 days. Press **Run** again to renew it.

## Get a good picture

| Do this | Why |
|---|---|
| Start with the phone about 15 cm above the board | It worked well on a OnePlus 6T. Your phone may focus closer or farther. |
| Use a lamp or ring light from the side | The phone's own torch causes glare on solder and chips. |
| Press **Best**, then move the phone closer if you need more | Past a point, zoom only makes the picture bigger. |
| Press **Lock** before you solder | The focus won't chase your hands. |
| Use **Pick white** on a sheet of paper | It removes a colour tint from your lamp. |
| Calibrate again after moving the stand | Measurements depend on the height. |

<details>
<summary><b>Keyboard shortcuts</b></summary>

| Key | Action | Key | Action |
|---|---|---|---|
| `Space` | Freeze | `M` | Measure |
| `E` | Enhance | `C` | Calibrate |
| `A` | Autofocus | `T` | Add a label |
| `L` | Focus, then lock | `K` | Focus peaking |
| `[` `]` | Fine focus | `G` | Grid |
| `S` | Save PNG | `I` | Add to report |
| `Shift` + `S` | Phone photo | `W` | Only the picture |
| `R` | Record video | `0` | Fit to window |

</details>

## Tested on

| Phone | Result |
|---|---|
| OnePlus 6T (Android 11) | Works, about 21 to 24 frames per second |
| iPhone 17 | Works |

It should run on other phones with Android 8+ or iOS 17+, but some give apps fewer camera controls. If you try one, please [open an issue](https://github.com/jishnumahanta/sparescope/issues) and say how it went.

## If something goes wrong

<details>
<summary><b>The browser can't open the address</b></summary>

- Check that both devices are on the same Wi-Fi, not a guest network, and that the app is open on the phone.
- Type `http://` at the start, not `https://`.
- Your router may be keeping devices apart. Look for "AP isolation" or "client isolation". Mixed WPA/WPA2 security caused this on my router.
- No Wi-Fi? Turn on the phone's hotspot and join it from the computer.
- On iPhone, check that **Local Network** is allowed for SpareScope in Settings.

</details>

<details>
<summary><b>The picture is slow or behind</b></summary>

- Try **Camera > Smooth video**. It needs much less Wi-Fi.
- Choose a smaller stream size.
- Use a cable instead. For Android, with USB debugging on, run `adb forward tcp:8088 tcp:8080` and open `http://localhost:8088`. For iPhone, see the [USB bridge](source/README.md#iphone-over-usb-no-wi-fi-lag).

</details>

<details>
<summary><b>The picture is blurred</b></summary>

- Move the phone a little higher. Most main cameras can't focus very close.
- Press **Auto** and wait. From far out of focus it can take 10 seconds or more.
- Press **Manual** and move the slider.

</details>

<details>
<summary><b>The copy button only opens the picture</b></summary>

Browsers allow one-click copying only on secure pages, and the phone's page is plain `http`. Right-click the picture and copy it, or press **Save viewer to this device** once and use the saved file.

</details>

## Privacy and limits

- **The picture is sent straight from your phone to your browser.** There is no SpareScope server and no account.
- **The stream has no password or encryption.** Anyone on the same Wi-Fi can open it, so use a network you trust.
- **It's a phone camera, not a lab microscope.** It can't show detail the lens never captured.

## For developers

```mermaid
flowchart LR
    A["Phone camera"] --> B["SpareScope app<br/>small web server"]
    B -- "live frames over WebSocket" --> C["Viewer page<br/>in any browser"]
    C -- "focus, zoom, exposure" --> B
    B -- "MJPEG stream" --> D["OBS, VLC"]
```

The phone serves one HTML page and streams frames to it. Both apps speak the same protocol, so they share a single viewer. Filters, measuring and reports run in the browser. Autofocus, photos and offline text reading run on the phone.

| Folder | What's inside |
|---|---|
| [`source/viewer`](source/viewer) | The viewer, one HTML file |
| [`source/android`](source/android) | Android app: Kotlin, CameraX |
| [`source/ios`](source/ios) | iPhone app: Swift, SwiftUI, AVFoundation |
| [`source/tools/mock-phone`](source/tools/mock-phone) | A pretend phone, to try the viewer without one (Java 17+) |

To try the viewer without a phone:

```bash
cd source/tools/mock-phone
./gradlew run
```

Then open `http://localhost:8080`. The protocol, every setting and the full test notes are in [`source/README.md`](source/README.md).

Bug reports and ideas are welcome in [Issues](https://github.com/jishnumahanta/sparescope/issues). No licence has been chosen yet, so please ask before reusing the code.

---

<div align="center">

Made in Assam, India by [Jishnu Mahanta](https://www.jishnumahanta.in)

If SpareScope gives your old phone a second life, a ⭐ helps others find it.

</div>
