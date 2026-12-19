# CarPi Radio

FM and DAB/DAB+ radio for an Android car stereo, using a cheap RTL-SDR USB dongle.
It was made for a Raspberry Pi 4 running LineageOS (Android) with a 1024 × 600 touch
screen, but it should run on any 64-bit Android device with USB host support.

No separate driver app and no internet connection are needed: the dongle driver and
the DAB decoder are built into the app.

| FM | DAB |
|---|---|
| ![FM: 102.7 MHz Heart with RDS radio text](screenshots/fm.png) | ![DAB+: Gold Radio London with its station logo](screenshots/dab.png) |

## Features

**FM (87.5–108 MHz)**
- Stereo with 50 µs de-emphasis (UK/Europe)
- RDS: station name, radio text, traffic programme (TP) and traffic announcements (TA)
- Seek, fine tuning (±0.1 MHz) and a full band scan with a graph of the band
- Noise and interference spikes are rejected by scan and seek

**DAB / DAB+ (Band III, 174–240 MHz)**
- Scan of all 38 channels, station list grouped by multiplex
- MP2 (DAB) and HE-AAC (DAB+) audio, scrolling text (DLS), station logos and slideshow
- Weak stations are retried; if one can't be received, the radio goes back to the station
  that was playing
- Short audio drop-outs on a weak signal are filled in smoothly instead of cutting out
- DAB traffic announcements

**Car use**
- 12 FM presets and 12 DAB presets; long-press a preset to save it and give it a name
- Signal meter and signal marks out of 10 for every station
- Volume levelling: all stations, FM and DAB, at the same loudness (can be switched off)
- Traffic announcements over other apps (e.g. Poweramp or Maps): the radio waits muted,
  then pauses the other app, plays the announcement in a pop-up and hands the sound back
- Steering-wheel / media keys (see below)
- Ignition off: the station is saved and the dongle released before Android shuts down;
  the radio carries on with the same station next time
- The power button closes the radio completely (nothing left running in the background);
  Home keeps it playing
- Settings can be exported to and imported from `Download/CarPi-Radio.cfg` (plain text)

## What you need

| Item | Detail |
|---|---|
| Android | 8.0 or later, 64-bit (arm64-v8a), USB host |
| Dongle | RTL-SDR with an RTL2832U chip and an R820T / R828D tuner (tested: Nooelec NESDR SMArt v5) |
| Aerial | FM and DAB car aerial (DIN to SMA adapter for the Nooelec) |
| Root | Not needed. With root (e.g. Magisk) the app can also reset a stuck dongle and allow the traffic pop-up by itself |

Tested on a Raspberry Pi 4 with KonstaKANG LineageOS 24 (Android 17).

## Installing

1. Download the latest `CarPi-Radio-….apk` from the
   [Releases](https://github.com/CARRisma1978/CarPi-Radio/releases/latest) page.
2. Copy it to the device (USB stick, network share, …).
3. Open the APK with a file manager and allow installing from that app when Android asks.
4. Plug the dongle in and open CarPi Radio. Allow the USB device; tick **"Always open"**
   so you are not asked again. Plugging the dongle in (or it reconnecting by itself) does
   not open CarPi Radio; if CarPi Radio is already open, the radio restarts by itself.

New builds install over old ones and keep your presets and settings. Press the **power
button** in the radio before installing a new build.

## Using it

The screen shows the station (DAB: with its logo), the signal meter on the left and the
radio text / DLS along the bottom (centred, or scrolling when it is too long), with the
12 presets underneath.

| Control | Where | What it does |
|---|---|---|
| ⚙ Options | Top left | Background colour, full screen, force mono, volume levelling, detailed log, export / import settings, ⓘ About |
| Power button | Top right | Radio off, dongle released, app closed |
| FM / DAB | Right | Switch band (DAB plays the last DAB station) |
| TA | Right | Traffic announcements on / off |
| Tune (dial) | Right | FM: scan, seek, ±0.1 MHz. DAB: scan, previous / next station, previous / next multiplex |
| List | Right | Station list from the last scan (tap to play) |
| Presets | Bottom | Tap = play, long-press = save the station playing (with a name) |

While a weak DAB station is still being tried, any other choice (a preset, FM, the list,
a steering-wheel key) cancels it straight away.

Run **Scan DAB** once before using DAB.

### Steering-wheel and media keys

| Key | FM | DAB |
|---|---|---|
| Next / Previous | Next / previous preset | Next / previous DAB preset |
| Fast forward / Rewind | Seek up / down | Next / previous station in the DAB list |
| Play/Pause | Pause / play | Pause / play |
| Record | Switch to DAB | Switch to FM |

A USB keyboard-style controller (e.g. an RP2040 reading the steering-wheel resistor ladder)
can send these as standard media keys; a long press can send Fast forward / Rewind / Record.

## Logs

The app logs to Android's logcat with the tag `CarPiRadio`: one summary line every 30 s
(station, signal mark, errors, levelling, CPU). Options › **Detailed log** adds a status line
every 5 s and the scan and seek details, for fault-finding. To save the log from a computer:

```
adb logcat -d -s CarPiRadio AndroidRuntime > radio_log.txt
```

## Building from source

Every push builds an APK with GitHub Actions (`.github/workflows/build.yml`). To build
locally you need JDK 17, the Android SDK (34), NDK 26.1.10909125 and CMake 3.22.1:

```
gradle assembleDebug
```

| Part | Where |
|---|---|
| App (Kotlin, no AndroidX) | `app/src/main/java/io/github/carrisma1978/carpiradio` |
| FM receiver and RDS decoder | `…/dsp` |
| DAB decoder (welle.io backend) + JNI bridge | `app/src/main/cpp/welle`, `app/src/main/cpp/carpi_dab.cpp` |
| Built-in dongle driver (librtlsdr + libusb) + JNI bridge | `app/src/main/cpp/rtlsdr`, `app/src/main/cpp/carpi_usb.cpp` |

The APK is signed with a fixed key kept in the repository (`app/carpi-debug.keystore`),
so every build installs over the previous one.

## Licence

CarPi Radio is free software under the **GNU General Public License v3.0** (see `LICENSE`).
It comes with ABSOLUTELY NO WARRANTY.

## Third-party code (thank you)

| Code | Licence | Used for |
|---|---|---|
| [welle.io](https://github.com/AlbrechtL/welle.io) backend (commit in `WELLE_COMMIT.txt`, local changes listed there) | GPL-2.0-or-later | DAB / DAB+ decoding |
| faad2 | GPL-2.0-or-later | DAB+ AAC audio |
| mpg123 | LGPL-2.1 | DAB MP2 audio |
| KISS FFT | BSD-3-Clause | FFT |
| FEC library by Phil Karn | LGPL-2.1 | Reed-Solomon error correction |
| librtlsdr and libusb, Android versions from [rtl_tcp_andro](https://github.com/martinmarinov/rtl_tcp_andro-) by Martin Marinov (commit in `cpp/rtlsdr/SOURCE.txt`) | GPL-2.0-or-later / LGPL-2.1-or-later | Built-in dongle driver |

Their licence files are kept alongside the code.
