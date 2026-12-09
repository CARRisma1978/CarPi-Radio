# CarPi Radio

FM (and later DAB/DAB+) radio app for a Raspberry Pi 4 car stereo running
KonstaKANG LineageOS (Android), using an RTL-SDR dongle (Nooelec NESDR SMArt v5).

## Status

**Stage 1 – FM** (this version)
- Talks to the dongle through the **SDR driver** app (`marto.rtl_tcp_andro`, rtl_tcp on port 1234)
- FM stereo with 50 µs de-emphasis (UK/Europe)
- RDS: station name (PS), RadioText, PI code
- 6 presets (tap = tune, long-press = save), ±0.1 MHz tuning
- Media session: play/pause/next/previous from media keys / steering-wheel controls,
  works with the CarPiHAT ignition script's pause/resume
- Remembers the last station and starts playing it when opened

Planned: station scan, DAB/DAB+ (welle.io engine), car-friendly layout, mixed FM/DAB presets.

## Building

Every push builds an APK with GitHub Actions: **Actions** tab → latest run → **Artifacts**.
Unzip the artifact and install with:

```
adb install -r app-debug.apk
```

The APK is signed with a fixed key kept in the repo (`app/carpi-debug.keystore`), so new
builds install over old ones and keep your presets.

## Logs

```
adb logcat -s CarPiRadio
```
A status line is written every 5 seconds (frequency, signal, pilot, stereo, RDS blocks, CPU load).

## Licence

GPL-3.0 (DAB support will use code from welle.io, which is GPL).

## Stage 2 (v0.2) - scan, seek, traffic, options
- **Seek ◀◀ / ▶▶**: jumps to the next station (wideband FFT check, confirmed from a second window to ignore dongle mirror images).
- **Scan**: full band 87.5-108 MHz. Pass 1 measures every 100 kHz channel (graph fills in), pass 2 checks each peak for stereo pilot, RDS name and TP. Asks before replacing existing presets.
- **List**: graph + station list from the last scan; tap to tune.
- **12 presets** on two pages (Page button). Long-press to save.
- **TA**: when another app takes the audio and the station has TP, the radio mutes but keeps listening (RDS only). A traffic announcement pauses the other app, plays, then hands the audio back.
- **Options**: background transparency (wallpaper), TA on/off, force mono, export/import `Download/radio.cfg` (plain text).
- **Back / Exit** = radio off and the SDR driver released. **Home** = keeps playing (toast).

## Third-party code

DAB/DAB+ decoding uses the backend of [welle.io](https://github.com/AlbrechtL/welle.io)
(GPL-2.0-or-later), copied into `app/src/main/cpp/welle` (commit in `WELLE_COMMIT.txt`),
with its bundled libraries: faad2 (GPL-2.0-or-later), mpg123 (LGPL-2.1), KISS FFT (BSD)
and Phil Karn's FEC library (LGPL). Their licence files are kept alongside the code.
