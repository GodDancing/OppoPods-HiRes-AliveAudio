# CLAUDE.md — OppoPods-HiRes-AliveAudio (OppoPods-HiRes空间音频同开)

## Overview
Fork of `1812z/OppoPods` adding concurrent LHDC V5 Hi-Res + Phone-side Spatial Audio (Alive Audio) + 100Hz HID head-tracking support on Xiaomi HyperOS, designed to work alongside `ColorOS-AliveAudio-Module`.

## Key Commands
- Build debug APK: `./gradlew assembleDebug`
- Run unit tests: `./gradlew testDebugUnitTest`

## Key Modified Files
- `app/src/main/java/moe/chenxy/oppopods/pods/PhoneSpatialAudioController.kt`: Android `Spatializer` control, 100Hz HID head-tracking, per-MAC state persistence & auto-restore.
- `app/src/main/java/moe/chenxy/oppopods/pods/RfcommController.kt`: RFCOMM coordination between Hi-Res and phone-side spatial audio.
- `app/src/main/java/moe/chenxy/oppopods/hook/SpatializerGuardHook.kt`: `system_server` isolation against HyperOS audio effects manager fade/disable interference.
- `app/src/main/java/moe/chenxy/oppopods/hook/HookEntry.kt`: libxposed API 102 entry point (`onSystemServerStarting`).
- `app/src/main/java/moe/chenxy/oppopods/hook/leaudio/OppoLeAudioHook.kt`: OPPO HFP vendor AT handshake (`+VDID: 1946`) bypass for phone-side spatial audio.
- `app/src/main/java/moe/chenxy/oppopods/config/ConfigManager.kt` & `ui/`: Spatial audio engine mode configuration & unlocked Hi-Res/Spatializer UI.
