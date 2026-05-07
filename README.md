# Android — DriveSafe

Driver drowsiness detection Android app paired with an ESP32-CAM over Wi-Fi.

This repository contains two snapshots of the project:

| Folder | Date | Notes |
|---|---|---|
| `v1_20260506_003514/` | 2026-05-06 00:35 | Earlier prototype |
| `v2_20260506_031306/` | 2026-05-06 03:13 | Version used for the presentation |

Each snapshot includes:
- `app/` — Android application (Kotlin)
- `ArduinoCode_v2/`, `ArduinoCode_v3/` — ESP32-CAM firmware (C++)
- `gradle/`, `build.gradle.kts`, etc. — Gradle build files

## Quick start (Android)

1. Open `v2_20260506_031306/` in Android Studio.
2. Sync Gradle, build, install on a device running Android 10+.
3. Power the ESP32-CAM (firmware in `ArduinoCode_v3/`).
4. Tap **Connect** in the app — it will join the ESP32-CAM-AP Wi-Fi automatically.
