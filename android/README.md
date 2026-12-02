# Frigate node console (Android)

A Kotlin / Jetpack Compose client for a fleet of Frigate nodes. The deployment
this app is built for is **one Raspberry Pi CM5 + Hailo-8L per camera**, each
Pi running upstream Frigate, with many Pis per customer and many customers.

Upstream Frigate in this repo is not modified. The Pi-side helper lives in
`../android-server`.

## What runs where

| Piece | Where |
| --- | --- |
| Hailo detection, recording, go2rtc | Frigate on the CM5 |
| Second-copy health, camera probe, mDNS | `android-server` on the CM5 |
| Sites, alerts, rules, recap, live view, onboarding | This app |
| Optional phone camera + frame differencing | This app, not the production path |

## Build

Install Android SDK 35 and put it in `local.properties`:

```
sdk.dir=/path/to/android-sdk
```

Then:

```bash
./gradlew :nvr-core:test assembleDebug
```

`nvr-core` is plain JVM. It holds the rules engine, motion detector, recap
builder, dual-write logic, Frigate API parsers, and the bring-your-own-camera
planner. `app` is the Compose UI.

Live view plays the **go2rtc RTSP** restream (`rtsp://pi:8554/<camera>_sub`
when low-bandwidth is on). go2rtc MSE (`/live/mse/api/ws`) and WebRTC
(`/live/webrtc/api/ws`) URLs are built and shown. They are not opened: MSE is
go2rtc's own fMP4 WebSocket, and WebRTC needs a peer connection this build
does not ship.

Cleartext HTTP is allowed on purpose. A CM5 on the LAN speaks plain HTTP.

## Modules

- `nvr-core` — testable pipeline, fleet model, camera planner
- `app` — Compose screens, CameraX, Media3 RTSP, WorkManager recap, NSD discovery, foreground poller

See `docs/ANDROID_UPGRADES.md` and `docs/BYO_CAMERA_ONBOARDING.md`.
