"""Bring-your-own-camera plan for one CM5.

The phone has the same rules in `android/nvr-core`. This copy lets a Pi build
a Frigate snippet when nobody is holding the phone. It does not edit Frigate's
own source or its config unless the operator posts the snippet.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from urllib.parse import quote


BRAND_TEMPLATES = {
    "dahua": (
        "rtsp://{username}:{password}@{host}:554/cam/realmonitor?channel=1&subtype=0",
        "rtsp://{username}:{password}@{host}:554/cam/realmonitor?channel=1&subtype=1",
    ),
    "hikvision": (
        "rtsp://{username}:{password}@{host}:554/Streaming/Channels/101",
        "rtsp://{username}:{password}@{host}:554/Streaming/Channels/102",
    ),
    "ubiquiti": (
        "rtsp://{username}:{password}@{host}:554/live/ch0",
        "rtsp://{username}:{password}@{host}:554/live/ch1",
    ),
    "axis": (
        "rtsp://{username}:{password}@{host}:554/axis-media/media.amp",
        "rtsp://{username}:{password}@{host}:554/axis-media/media.amp?resolution=640x360",
    ),
    "tplink": (
        "rtsp://{username}:{password}@{host}:554/stream1",
        "rtsp://{username}:{password}@{host}:554/stream2",
    ),
    "foscam": (
        "rtsp://{username}:{password}@{host}:88/videoMain",
        "rtsp://{username}:{password}@{host}:88/videoSub",
    ),
}


def _enc(value: str) -> str:
    return quote(value or "", safe="")


@dataclass
class Probe:
    url: str
    success: bool
    video_codec: str | None = None
    audio_codec: str | None = None
    width: int = 0
    height: int = 0
    fps: float | None = None
    error: str | None = None


@dataclass
class Draft:
    camera_name: str
    ownership: str
    brand: str
    host: str
    username: str = ""
    password: str = ""
    link: str = "wired"
    reolink_protocol: str = "http-flv"
    custom_main_url: str = ""
    custom_sub_url: str = ""


@dataclass
class Plan:
    camera_name: str
    ownership: str
    detect_path: str
    detect_width: int
    detect_height: int
    detect_fps: int
    hwaccel: str | None
    compatibility: str
    gotcha_codes: list[str] = field(default_factory=list)
    yaml: str = ""
    main_url: str = ""
    detect_url: str = ""


def _fill(template: str, draft: Draft) -> str:
    return (
        template.replace("{username}", _enc(draft.username))
        .replace("{password}", _enc(draft.password))
        .replace("{host}", draft.host.strip())
    )


def reolink_urls(draft: Draft) -> tuple[str, str]:
    user = _enc(draft.username)
    password = _enc(draft.password)
    host = draft.host.strip()
    if draft.reolink_protocol == "rtsp":
        return (
            f"rtsp://{user}:{password}@{host}:554/Preview_01_main",
            f"rtsp://{user}:{password}@{host}:554/Preview_01_sub",
        )
    return (
        f"http://{host}/flv?port=1935&app=bcs&stream=channel0_main.bcs&user={user}&password={password}",
        f"http://{host}/flv?port=1935&app=bcs&stream=channel0_ext.bcs&user={user}&password={password}",
    )


def candidate_urls(draft: Draft) -> list[str]:
    urls: list[str] = []
    if draft.custom_main_url:
        urls.append(draft.custom_main_url.strip())
    if draft.custom_sub_url:
        urls.append(draft.custom_sub_url.strip())
    if draft.brand == "reolink":
        urls.extend(reolink_urls(draft))
    elif draft.brand in BRAND_TEMPLATES:
        main, sub = BRAND_TEMPLATES[draft.brand]
        urls.append(_fill(main, draft))
        urls.append(_fill(sub, draft))
    return urls


def _hevc(codec: str | None) -> bool:
    return (codec or "").lower() in {"hevc", "h265"}


def _substream_ok(sub: Probe | None, main: Probe | None) -> bool:
    if sub is None or not sub.success or sub.width <= 0 or sub.height <= 0:
        return False
    if max(sub.width, sub.height) > 1280 or min(sub.width, sub.height) < 240:
        return False
    if main and main.success and main.width > 0 and sub.width * sub.height >= main.width * main.height:
        return False
    return True


def _scaled(width: int, height: int, long_side: int = 640) -> tuple[int, int]:
    if width <= 0 or height <= 0:
        return 640, 360
    scale = long_side / max(width, height)
    w = max(2, int(width * scale))
    h = max(2, int(height * scale))
    if w % 2:
        w -= 1
    if h % 2:
        h -= 1
    return w, h


def _quote(value: str) -> str:
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"'


def build_plan(draft: Draft, main: Probe | None = None, sub: Probe | None = None) -> Plan:
    if draft.brand == "reolink":
        main_url, sub_url = reolink_urls(draft)
    elif draft.brand == "other":
        main_url, sub_url = draft.custom_main_url.strip(), draft.custom_sub_url.strip()
    elif draft.brand in BRAND_TEMPLATES:
        main_t, sub_t = BRAND_TEMPLATES[draft.brand]
        main_url, sub_url = _fill(main_t, draft), _fill(sub_t, draft)
    else:
        main_url, sub_url = draft.custom_main_url.strip(), draft.custom_sub_url.strip()
    if draft.custom_main_url:
        main_url = draft.custom_main_url.strip()
    if draft.custom_sub_url:
        sub_url = draft.custom_sub_url.strip()

    codes: list[str] = []
    if draft.link == "wifi":
        codes.append("wifi")
    if draft.brand == "reolink" and draft.reolink_protocol != "rtsp":
        codes.append("reolink-http-flv")
    if draft.brand == "reolink" and draft.reolink_protocol == "rtsp":
        codes.append("reolink-rtsp")
    if draft.brand in {"dahua", "hikvision"}:
        codes.append("onvif-account")
    if main is not None and not main.success:
        codes.append("probe-failed")

    sub_ok = _substream_ok(sub, main)
    unprobed = main is None and sub is None
    main_codec = main.video_codec if main else None
    if sub is not None and not sub_ok:
        codes.append("no-substream")

    if sub_ok and sub is not None:
        path = "substream"
        detect_url = sub.url or sub_url
        width, height = sub.width, sub.height
        hwaccel = "preset-rpi-64-h265" if _hevc(sub.video_codec) else None
    elif unprobed and sub_url:
        path = "substream"
        detect_url = sub_url
        width, height = 640, 360
        hwaccel = None
        codes.append("probe-skipped")
    elif _hevc(main_codec):
        path = "main_downscaled"
        detect_url = main_url
        width, height = _scaled(main.width if main else 0, main.height if main else 0)
        hwaccel = "preset-rpi-64-h265"
        codes.append("main-downscale")
        codes.append("hevc-live")
    else:
        path = "transcode"
        detect_url = main_url
        width, height = _scaled(main.width if main else 0, main.height if main else 0)
        hwaccel = None
        if main is not None:
            codes.append("transcode-cpu")

    if main and sub and main.width and sub.width and main.height and sub.height:
        if abs(main.width / main.height - sub.width / sub.height) > 0.08:
            codes.append("aspect-mismatch")
    if main and main.success and main.audio_codec and main.audio_codec.lower() != "aac":
        codes.append("audio-not-aac")
    if (main and (main.fps or 0) > 10) or (sub and (sub.fps or 0) > 10):
        codes.append("fps-on-camera")

    name = "".join(ch if ch.isalnum() or ch == "_" else "_" for ch in (draft.camera_name or "camera"))
    record_http = main_url.startswith("http")
    main_source = f"ffmpeg:{main_url}#video=h264#audio=aac" if record_http else main_url
    lines = ["go2rtc:", "  streams:", f"    {name}:", f"      - {_quote(main_source)}"]
    if path == "substream" and (sub_url or detect_url):
        source = sub_url or detect_url
        if source.startswith("http"):
            source = f"ffmpeg:{source}#video=h264"
        lines += [f"    {name}_sub:", f"      - {_quote(source)}"]
    if path == "transcode":
        lines += [
            f"    {name}_detect:",
            f"      - {_quote(f'ffmpeg:{main_url}#video=h264#width={width}#height={height}#audio=aac')}",
        ]
    if _hevc(main_codec):
        lines += [f"    {name}_live:", f"      - {_quote(f'ffmpeg:{main_url}#video=h264#audio=aac')}"]
    detect_input = {
        "substream": f"rtsp://127.0.0.1:8554/{name}_sub",
        "transcode": f"rtsp://127.0.0.1:8554/{name}_detect",
        "main_downscaled": f"rtsp://127.0.0.1:8554/{name}",
    }[path]
    record_args = "preset-http-reolink" if record_http else "preset-rtsp-generic"
    hw_line = f"\n          hwaccel_args: {hwaccel}" if hwaccel else ""
    lines += [
        "cameras:",
        f"  {name}:",
        "    enabled: true",
        "    ffmpeg:",
        "      inputs:",
        f"        - path: {_quote(f'rtsp://127.0.0.1:8554/{name}')}",
        "          roles:",
        "            - record",
        f"          input_args: {record_args}",
        f"        - path: {_quote(detect_input)}",
        "          roles:",
        "            - detect",
        f"          input_args: preset-rtsp-generic{hw_line}",
        "    detect:",
        f"      width: {width}",
        f"      height: {height}",
        "      fps: 5",
    ]
    if not main_url or "probe-failed" in codes:
        compatibility = "blocked"
    elif any(code in codes for code in ("wifi", "transcode-cpu", "main-downscale", "no-substream", "aspect-mismatch", "audio-not-aac", "reolink-http-flv", "fps-on-camera")):
        compatibility = "warn"
    else:
        compatibility = "good"
    return Plan(
        camera_name=name,
        ownership=draft.ownership,
        detect_path=path,
        detect_width=width,
        detect_height=height,
        detect_fps=5,
        hwaccel=hwaccel,
        compatibility=compatibility,
        gotcha_codes=codes,
        yaml="\n".join(lines) + "\n",
        main_url=main_url,
        detect_url=detect_url,
    )
