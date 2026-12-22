# <img src="https://raw.githubusercontent.com/Z1xus/parale/assets/icon.png" width="32" height="32" align="absmiddle" alt=""> parale

Make raw, data-rich captures for agentic 3D modeling.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/Z1xus/parale/assets/demo-dark.png">
  <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/Z1xus/parale/assets/demo-light.png">
  <img alt="Motion traces, a steel part with a ruler, and the ZIP files" src="https://raw.githubusercontent.com/Z1xus/parale/assets/demo-dark.png">
</picture>

Normal camera apps bake images, strip optical geometry, and discard motion between shots. Proprietary 3D scanners lock captures behind opaque meshes and cloud pipelines. parale keeps the raw captures, camera geometry, and timestamped sensor data open for reconstruction workflows built around [sculta](https://github.com/wrong-nebula/sculta), [COLMAP](https://colmap.github.io/), and [3D Gaussian Splatting](https://repo-sam.inria.fr/fungraph/3d-gaussian-splatting/).

- Continuous capture across photos, short-GOP HEVC or H.264 video sweeps, lens switches, and optional [ARCore](https://developers.google.com/ar) depth passes, with visual feature tracks and timestamped accelerometer, gyroscope, magnetometer, and barometer streams where available.
- Uncooked [Camera2](https://developer.android.com/media/camera/camera2) geometry: lossless compressed Bayer [DNG](https://helpx.adobe.com/camera-raw/digital-negative.html) stills, EIS and OIS off for rigid camera-to-IMU extrinsics, rolling-shutter skew, focus distance, and per-lens intrinsics and poses.
- Agent-ready STORE zip (ZIP64) for instant random access with an embedded AGENTS.md guide, a manifest-indexed contact sheet, lightweight previews for fast vision passes, full-resolution originals, scale references, and binary telemetry.
- Local-only native [Zig](https://ziglang.org/) core over the [Android NDK](https://developer.android.com/ndk) for sensor logging, lossless DNG encoding, SIMD blur gating, and zip packing, with no accounts or servers.

## Install

Download an APK from [Releases](https://github.com/Z1xus/parale/releases/latest) (Android 13+), or build locally with Android SDK 37, NDK, and Zig 0.16:

```sh
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > android/local.properties
cd android && ./gradlew :app:assembleRelease
```
