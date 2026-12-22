# SpareScope

Turn a spare phone into a PCB microscope. The phone sits on a stand and streams its camera over your Wi-Fi. Any browser on the same network shows it live. There is nothing to install on the computer and no account.

## What it does

- Live picture with zoom, manual focus, exposure and white balance
- Its own autofocus: sweeps the lens and keeps the sharpest spot (can take 10 seconds or more from a far start)
- Enhance: joins 24 frames into one clearer picture
- Reads chip markings on the phone, offline (check them; similar characters can be confused)
- Measures in millimetres after you calibrate on something of known size
- Compares with a photo of a good board
- Focus stacking, focus peaking, edges, false colour, one-click setups
- Inspection reports with notes and pass or fail, saved as PDF
- Optional: lets Claude look through the camera from a Mac

Some features, such as reading text on the phone, may differ between Android and iPhone.

## Android

1. Download `SpareScope-1.0.apk` from Releases (Android 8 or newer).
2. Open it on the phone and allow installing from this source.
3. Open SpareScope, allow the camera, then scan the QR code or type the address it shows into a browser on the same Wi-Fi.

Tested on a OnePlus 6T. Other phones may expose fewer camera controls.

## iPhone

There is no download; build it yourself on a Mac with Xcode:

```bash
brew install xcodegen
```
```bash
cd source/ios && xcodegen && open *.xcodeproj
```

Pick your own team under Signing, connect the iPhone and press Run. With a free Apple ID the app must be reinstalled every 7 days.

## Privacy

The picture stays on your network. It is not encrypted and has no password, so anyone on the same Wi-Fi can open it. Use it on a network you trust.

More detail: `source/README.md`.

Made by [Jishnu Mahanta](https://www.jishnumahanta.in)
