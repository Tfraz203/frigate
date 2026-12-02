# Bring-your-own-camera onboarding

This is the path the Android app walks when a customer already has IP cameras,
and when we install new ones on the same site. Each camera ends up on its own
Raspberry Pi CM5 with a Hailo-8L, running upstream Frigate. The phone does not
become the NVR.

The Pi companion (`android-server`) is the thing that can see the camera. The
phone builds the plan and stores it. Frigate's own config is only changed when
a person merges the snippet or sends it to `PUT /api/config/set`.

## Who does what

1. The installer opens **Cameras → Connect a camera** on the phone.
2. The phone asks which customer site and which CM5 this camera belongs to.
3. The phone asks whether the camera is **existing** (the customer already
   owned it) or **new** (we installed it). That flag stays on the site screen.
4. The phone asks wired/PoE or Wi-Fi. Wi-Fi is allowed and is flagged. PoE is
   what we recommend.
5. The phone asks for the brand. The choices match Frigate's camera wizard:
   Dahua/Amcrest/EmpireTech, Hikvision/Uniview/Annke, Reolink, Ubiquiti, Axis,
   TP-Link, Foscam, or Other (paste an RTSP URL).
6. The phone fills the main and sub URLs from those templates. Passwords are
   URL-encoded. Reolink defaults to HTTP-FLV (`channel0_main.bcs` /
   `channel0_ext.bcs`) because a lot of Reolink firmware mishandles RTSP.
   RTSP (`Preview_01_main` / `Preview_01_sub`) is the fallback.
7. The phone tells the CM5 companion to probe. The companion runs `ffprobe` on
   the main URL and the sub URL, and can run a short ONVIF
   `GetDeviceInformation` / `GetProfiles` / `GetStreamUri` with digest auth.
   Use the camera's ONVIF user here when it is not the same as the RTSP user.
   Dahua and Hikvision often work that way.
8. The phone reads the probe and picks a detect path:
   - A real substream (about 640×360, long side at most 1280, smaller than the
     main stream) is used for detection. Frigate is told `detect.fps: 5`. If
     the camera is actually sending more than 10 fps, the plan says to set
     5 fps **on the camera**. Frigate dropping frames does not stop the camera
     from encoding them.
   - If there is no substream and the main stream is H.265, detection uses the
     main stream scaled to a 640-long-side frame. The CM5 can hardware-decode
     H.265 (`preset-rpi-64-h265`, `hevc_v4l2m2m`, the stateless decoder that
     shows up as `/dev/video19`). The plan still warns that a full-resolution
     decode costs memory.
   - If there is no substream and the main stream is H.264 (or anything else),
     go2rtc transcodes a low-res detect stream. The Pi 5 / CM5 does **not**
     hardware-decode H.264, so this spends CPU. The plan says so, and asks for
     a camera substream or an H.265 stream if the camera has one.
9. Record and live stay on a path browsers and ExoPlayer can play. H.264 + AAC
   is the recommendation. A main stream that is H.265 gets an extra go2rtc
   `ffmpeg:` output (`<camera>_live`) that transcodes to H.264 + AAC, and a
   warning that browser MSE playback of H.265 is poor. Non-AAC audio
   (PCMU and friends) is flagged because Frigate recordings want AAC.
10. Mismatched aspect ratios between main and sub are flagged. Zones drawn on
    one will not line up with the other.
11. The installer reads the gotchas, then either saves the camera on the phone
    or sends the YAML/JSON proposal to the companion. The site screen then
    shows the camera as existing or new, with compatibility **good**, **warn**,
    or **blocked**.
12. Somebody with access to that Frigate merges the proposal and restarts
    Frigate. The phone's live view then uses the low-res go2rtc RTSP restream.

## Gotchas the flow always surfaces

| Situation | What the installer sees |
| --- | --- |
| Wi-Fi camera | Prefer wired PoE. Wi-Fi drops frames and stalls detection. |
| Reolink | HTTP-FLV first. RTSP only if HTTP is unavailable. |
| Separate ONVIF account | Common on Dahua and Hikvision. Digest auth. Not the same password as RTSP. |
| No substream | Older cameras. Fall back as in step 8 and warn about CPU if the fallback is H.264. |
| fps set inside Frigate only | Tell them to set 5 fps on the camera for the detect stream. |
| Main and sub aspect differ | Zones will not match. Fix the camera's substream resolution. |
| Audio is not AAC | Transcode to AAC in go2rtc before recording. |
| H.265 main stream | Good for the CM5 detector. Bad for browser live view. Keep an H.264 live/record output. |
| H.264 detect on CM5 | CPU decode. Prefer H.265 for detect when the camera allows it. |

## What is not done in the app

The phone does not scan ONVIF itself. It does not write Frigate's `config.yml`.
It does not flash camera firmware or change a camera's encode settings. Those
stay on the camera's own pages, which is also where fps and the substream have
to be turned on.
