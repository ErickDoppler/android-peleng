# Peleng

Radio direction finding with **one** RTL-SDR dongle and a Yagi, on an Android phone.

Press **Add Point**, turn on the spot with the Yagi, and the app draws a vector along the
strongest signal, with a dimmer fan of weaker directions around it. Save the point, move,
repeat: where the vectors cross, a red crosshair marks the likely transmitter.

- Map: MapLibre GL JS with OpenFreeMap tiles (needs internet for the map; day and night styles).
- SDR: pure-Kotlin RTL-SDR driver over the Android USB host API. No root, no NDK.
  Supports R820T / R820T2 / R828D tuners (not E4000).
- Measurement: narrowband SNR, flank-based beam centre, timestamped compass heading with
  clockwise / counter-clockwise lag cancellation, weighted least-squares fixes with error ellipses.
- The app runs and previews with no dongle attached; a simulation mode is always captioned SIMULATED.

## Screenshots

All three show **simulated** data (a virtual transmitter, captioned SIMULATED in the app): no real signal was measured.

| Saved vectors and a fix | Measurement detail, day | Measurement detail, night |
|---|---|---|
| <img src="docs/map-day.png" width="260"> | <img src="docs/point-day.png" width="260"> | <img src="docs/point-night.png" width="260"> |

Kotlin, framework Views only, no dependencies. Android 8.0+ (minSdk 26).

## Build

```
export JAVA_HOME=/path/to/jdk17
sh ./build.sh        # -> out/peleng-debug.apk
```

## Licence

GPL-2.0-or-later, see [LICENSE](LICENSE). The SDR driver (`sdr/RtlUsb.kt`, `sdr/R82xx.kt`,
`sdr/RtlDevice.kt`) is a Kotlin port of librtlsdr and its R820T tuner code, so the whole
project is released under the same terms. You are free to download, fork and modify it.

Bundled: MapLibre GL JS (BSD-3-Clause), in `app/src/main/assets/`.

## Contributing

Fork it and open a pull request. Only the maintainer merges to `main`.
