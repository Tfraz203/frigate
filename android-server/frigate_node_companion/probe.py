"""ffprobe wrapper. The companion calls this; the phone never opens the camera."""

from __future__ import annotations

import json
import shutil
import subprocess
from typing import Callable

from .planner import Probe


Runner = Callable[[list[str]], subprocess.CompletedProcess[str]]


def _default_runner(cmd: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=False)


def parse_ffprobe_json(url: str, payload: str, return_code: int = 0) -> Probe:
    if return_code != 0:
        return Probe(url, False, error=payload.strip() or "ffprobe failed")
    try:
        data = json.loads(payload)
    except json.JSONDecodeError:
        return Probe(url, False, error="ffprobe did not return JSON")
    streams = data.get("streams") or []
    video = next((s for s in streams if s.get("codec_type") == "video"), None)
    audio = next((s for s in streams if s.get("codec_type") == "audio"), None)
    if video is None:
        return Probe(url, False, error="no video stream")
    fps = _fps(video.get("avg_frame_rate"))
    return Probe(
        url=url,
        success=True,
        video_codec=video.get("codec_name"),
        audio_codec=audio.get("codec_name") if audio else None,
        width=int(video.get("width") or 0),
        height=int(video.get("height") or 0),
        fps=fps,
    )


def _fps(value: str | None) -> float | None:
    if not value or "/" not in value:
        return None
    num, den = value.split("/", 1)
    try:
        denom = float(den)
        if denom == 0:
            return None
        return float(num) / denom
    except ValueError:
        return None


def run_ffprobe(url: str, runner: Runner | None = None) -> Probe:
    if not url:
        return Probe(url, False, error="missing url")
    if runner is None and shutil.which("ffprobe") is None:
        return Probe(url, False, error="ffprobe is not installed on this Pi")
    cmd = [
        "ffprobe",
        "-v",
        "error",
        "-print_format",
        "json",
        "-show_streams",
        url,
    ]
    try:
        completed = (runner or _default_runner)(cmd)
    except (OSError, subprocess.TimeoutExpired) as err:
        return Probe(url, False, error=str(err))
    text = completed.stdout if completed.returncode == 0 else completed.stderr
    return parse_ffprobe_json(url, text or "", completed.returncode)
