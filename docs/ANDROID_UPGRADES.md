# Android client and CM5 companion

Upstream Frigate is unchanged. This fork adds:

- `android/` — Kotlin client (Jetpack Compose, minSdk 26). One phone manages
  many customer sites. Each site is many CM5 boards. Each board runs one
  Frigate for one camera.
- `android-server/` — a small Python process on the CM5. It does not replace
  Frigate. It mirrors recordings, probes cameras, and announces the node.

## Where work runs

| Work | On the phone | On the CM5 |
| --- | --- | --- |
| Hailo object detection | No | Frigate |
| Recording and go2rtc | No | Frigate |
| Second copy of recordings | Shows health only | Companion copies files to the second path |
| mDNS discovery | NSD browse `_frigate-node._tcp` | Companion announces it |
| Live view | Media3 RTSP of the go2rtc substream | go2rtc serves it |
| Plain-English alerts, schedules, zones, grouping, severity | Rules engine on the phone, fed by `/api/review` (MQTT client is in the app but not started until a broker is configured) | Frigate emits the events |
| Overnight recap | WorkManager + on-screen builder | No |
| BYO camera plan | Brand templates, gotchas, compatibility | `ffprobe` and ONVIF probe |
| Optional phone camera | CameraX + frame differencing + TFLite hook | Not used |

Live transport: **RTSP is implemented.** go2rtc MSE (`/live/mse/api/ws`) and
WebRTC (`/live/webrtc/api/ws`) URLs are constructed and labeled scaffolded.
MSE is go2rtc's fMP4-over-WebSocket, which ExoPlayer does not speak. WebRTC
needs a peer connection this APK does not include.

## Upgrade backlog

Status is **done**, **partial**, or **designed only**.

| # | Item | Status | Where it lives |
| --- | --- | --- | --- |
| 1 | Plain-English alerts | done | `nvr-core` `plainEnglish`, Alerts screen, monitor notification |
| 2 | Schedule and zone rules | done | Rules engine, zone pad, after-hours / weekend / staff presets |
| 3 | Daily or weekly recap | partial | Overnight recap is built and notified. Weekly is the same builder with a wider window, not a separate job. |
| 4 | Native Android app | partial | Live RTSP, sites, alerts, recap. Two-way talk and a siren are not wired. |
| 5 | Health monitoring | partial | Per-Pi online/offline, fps, detector pid, storage free, mirror health. Lens tamper is the full-frame motion flag in core, not a Hailo model. |
| 6 | Search footage by description | partial | Keyword search over saved summaries. No embeddings. |
| 7 | Secure remote access | designed only | Would be a tunnel (Tailscale or similar) in front of each Pi. The app already takes a host and a bearer token. No tunnel code. |
| 8 | Low-bandwidth mode | done | Substream toggle. Live URL switches to `<camera>_sub`. |
| 9 | Foldable two-pane layout | designed only | Screens scroll on one pane. A width check would host the site list beside the detail. |
| 10 | Home-screen widget | partial | `LatestAlertWidget` shows the latest summary. No lock-screen snapshot bitmap. |
| 11 | Custom objects for a business | designed only | Label filters exist. Training a Hailo model stays on the Pi and is out of this client. |
| 12 | Loitering | partial | `loitered()` in core, covered by tests. Not yet a toggle in the rules screen. |
| 13 | Fewer false alarms | partial | Hotspot suppressor and mask polygons in core. Not a learned model. |
| 14 | Known faces and plates | partial | A name list suppresses alerts. No face or plate model on the phone. |
| 15 | Grouped alerts | done | `groupEvents`, one card per visit. |
| 16 | Severity levels | done | Urgent at night or in a zone, notice for a daytime person, info otherwise. |
| 17 | Alert action buttons | partial | Dismiss is real. View opens the app. Siren is not wired. |
| 18 | Escalation chain | partial | `dueEscalations` is tested. Nothing pages the next contact yet. |
| 19 | Camera setup wizard | partial | BYO flow in the app and companion. See `BYO_CAMERA_ONBOARDING.md`. ONVIF discovery of the whole LAN is not a scan. |
| 20 | Camera groups by site | done | Sites hold nodes and cameras. |
| 21 | Bulk camera settings | partial | `bulkDetectNote` tells the installer to set fps on the cameras. There is no multi-select editor. |
| 22 | In-app config editor | partial | Rules, zones, nodes, and the camera proposal are edited in the app. Full Frigate YAML is not. |
| 23 | Retention by event type | partial | 30 days person, 7 days car, 1 day default, plus cleanup selection. The Pi companion does not delete yet. |
| 24 | Cloud backup of important clips | partial | Second path is a directory or WebDAV PUT. S3 signing is implemented and tested. Drive OAuth is not. |
| 25 | Storage forecasts | partial | `daysOfStorageRemaining` in core. The site screen shows mirror health, not a day count. |
| 26 | One-click evidence export | partial | SHA-256 manifest in core. No share-sheet flow. |
| 27 | Smart cleanup | partial | Deletes expired and then lowest-value segments in core. Not running on the Pi disk. |
| 28 | Richer notification webhooks | partial | JSON payload and a phone POST. Slack/Twilio/email formatting is left to the receiver. |
| 29 | Automation triggers | partial | Same webhook with `type: frigate.alert`. No Zapier app. |
| 30 | Lock, light, and alarm actions | designed only | An action would be another webhook URL on the rule. No device drivers. |
| 31 | POS and door-access matching | designed only | Would join external timestamps to `StoredEvent.atMs` in `nvr-core`. No POS client. |
| 32 | White-labeled customer portal API | partial | Companion stores proposals and answers `/api/ask`. No branded web portal. |
| 33 | Heatmaps and foot-traffic counts | partial | Line-crossing counts in core. No heatmap bitmap. |
| 34 | Installer console | done | The sites screen is the console: many customers, many Pis, online and second-copy state. |
| 35 | Privacy masks and view audit | partial | Mask polygons skip boxes in core. An audit list exists on the fleet model and is not written from the UI yet. |
| 36 | High-res snapshots from a separate stream | partial | The plan keeps detect on the substream and record/live on the main or an H.264 restream. The phone does not fetch a full-res JPEG itself. |
| 37 | Archive / cold storage tier | partial | `selectForArchive` chooses segments older than the hot window. The companion mirror is one extra copy, not a tiered mover. |
| 38 | Record to more than one location | partial | Companion copies Frigate's recordings directory to a second path and reports health. Frigate itself still writes one path. Issue #6557 stays an upstream gap. |
| 39 | Keep running if storage or the detector dies | partial | The on-phone pipeline keeps motion events if the detector or the sink throws. Frigate's own process behavior is unchanged (issues #19505 and #2904). |
| 40 | Line-crossing and object counts | partial | `countCrossings` in core, tested. Not drawn on the live view yet. |
| 41 | Ask questions through an MCP / LLM hook | partial | Keyword `askAboutEvents` on the phone and `/api/ask` on the companion. No MCP server and no LLM call. |
| 42 | Interactive site map | designed only | Cameras can store `mapX`, `mapY`, and `fovDegrees`. No floor-plan canvas yet. |
| 43 | Review audio detections | designed only | A review row would be another `StoredEvent` with an audio label. No audio screen. |

## Blockers

- A real CM5, Hailo-8L, and camera are not in this environment. Polling, RTSP,
  ONVIF, and the file mirror are implemented and unit-tested against fakes.
- Android background limits: the foreground service is `dataSync` and polls
  every 20s. The OS can still defer it. Do not expect 24/7 phone-side
  detection. Detection belongs on the Hailo.
- RTSP in ExoPlayer needs the stream to be H.264 for reliable playback. H.265
  depends on the phone. The planner adds an H.264 go2rtc output when the
  camera's main stream is H.265.
- A TFLite file is not bundled. Drop `detector.tflite` (SSD layout) into app
  storage to exercise the phone hook. Wrong shapes are rejected.
- Second-location credentials (NAS, WebDAV, S3) are supplied on the Pi, not
  baked into the app.
- mDNS needs multicast on the LAN. If it is blocked, type the Pi's IP.
- The companion stores a Frigate snippet. It does not restart Frigate.
