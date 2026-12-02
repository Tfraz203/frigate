"""HTTP companion for one CM5.

Frigate keeps doing detection, recording, and go2rtc. This process advertises
the node, mirrors recordings to a second path, probes customer cameras, and
stores the camera proposal the phone built.
"""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlparse

from .mirror import RecordingMirror
from .onvif import probe_onvif
from .planner import Draft, Probe, build_plan
from .probe import run_ffprobe


class Companion:
    def __init__(
        self,
        recordings: Path,
        mirror_dest: Path,
        token: str = "",
        node_name: str = "cm5",
        frigate_url: str = "http://127.0.0.1:5000",
    ) -> None:
        self.recordings = recordings
        self.mirror = RecordingMirror(recordings, mirror_dest)
        self.token = token
        self.node_name = node_name
        self.frigate_url = frigate_url
        self.proposals: list[dict[str, Any]] = []
        self.events: list[dict[str, Any]] = []

    def authorized(self, header: str | None) -> bool:
        if not self.token:
            return True
        return header == f"Bearer {self.token}"


class CompanionHandler(BaseHTTPRequestHandler):
    server: "CompanionServer"

    def log_message(self, fmt: str, *args: Any) -> None:
        return

    def do_GET(self) -> None:  # noqa: N802
        if not self._auth():
            return
        path = urlparse(self.path).path
        companion = self.server.companion
        if path == "/health":
            state = companion.mirror.state
            self._json(200, {
                "ok": True,
                "node": companion.node_name,
                "frigate": companion.frigate_url,
                "mirror_ok": state.ok,
                "service": "_frigate-node._tcp",
            })
            return
        if path == "/api/mirror/status":
            self._json(200, companion.mirror.state.as_dict())
            return
        if path == "/api/cameras/proposals":
            self._json(200, {"proposals": companion.proposals})
            return
        if path == "/api/ask":
            question = parse_qs(urlparse(self.path).query).get("q", [""])[0]
            self._json(200, {"answer": _answer(question, companion.events)})
            return
        self._json(404, {"ok": False, "message": "not found"})

    def do_POST(self) -> None:  # noqa: N802
        if not self._auth():
            return
        path = urlparse(self.path).path
        companion = self.server.companion
        body = self._body()
        if path == "/api/mirror/scan":
            self._json(200, companion.mirror.scan().as_dict())
            return
        if path == "/api/ffprobe":
            probe = run_ffprobe(str(body.get("url") or ""))
            self._json(200, _probe_dict(probe))
            return
        if path == "/api/onvif/probe":
            result = probe_onvif(
                str(body.get("host") or ""),
                int(body.get("port") or 80),
                str(body.get("username") or ""),
                str(body.get("password") or ""),
            )
            self._json(200 if result.get("success") else 502, result)
            return
        if path == "/api/cameras/plan":
            draft = _draft(body.get("draft") or {})
            main = _probe(body.get("main"))
            sub = _probe(body.get("sub"))
            plan = build_plan(draft, main, sub)
            self._json(200, _plan_dict(plan))
            return
        if path == "/api/cameras/proposals":
            companion.proposals.append(body)
            self._json(201, {"ok": True, "stored": len(companion.proposals), "applied": False,
                             "note": "Stored beside Frigate. Restart Frigate only after you merge this into config.yml or PUT /api/config/set."})
            return
        if path == "/api/events":
            if isinstance(body, dict):
                companion.events.append(body)
            self._json(201, {"ok": True})
            return
        self._json(404, {"ok": False, "message": "not found"})

    def _auth(self) -> bool:
        if self.server.companion.authorized(self.headers.get("Authorization")):
            return True
        self._json(401, {"ok": False, "message": "bad token"})
        return False

    def _body(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            data = json.loads(raw.decode() or "{}")
        except json.JSONDecodeError:
            return {}
        return data if isinstance(data, dict) else {}

    def _json(self, code: int, payload: dict) -> None:
        data = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class CompanionServer(ThreadingHTTPServer):
    def __init__(self, address: tuple[str, int], companion: Companion) -> None:
        super().__init__(address, CompanionHandler)
        self.companion = companion


def serve(companion: Companion, host: str = "0.0.0.0", port: int = 8787) -> CompanionServer:
    server = CompanionServer((host, port), companion)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


def _draft(data: dict) -> Draft:
    return Draft(
        camera_name=str(data.get("camera_name") or data.get("cameraName") or "camera"),
        ownership=str(data.get("ownership") or "customer"),
        brand=str(data.get("brand") or "other").lower(),
        host=str(data.get("host") or ""),
        username=str(data.get("username") or ""),
        password=str(data.get("password") or ""),
        link=str(data.get("link") or "wired"),
        reolink_protocol=str(data.get("reolink_protocol") or data.get("reolinkProtocol") or "http-flv"),
        custom_main_url=str(data.get("custom_main_url") or data.get("customMainUrl") or ""),
        custom_sub_url=str(data.get("custom_sub_url") or data.get("customSubUrl") or ""),
    )


def _probe(data: Any) -> Probe | None:
    if not isinstance(data, dict):
        return None
    return Probe(
        url=str(data.get("url") or ""),
        success=bool(data.get("success")),
        video_codec=data.get("video_codec") or data.get("videoCodec"),
        audio_codec=data.get("audio_codec") or data.get("audioCodec"),
        width=int(data.get("width") or 0),
        height=int(data.get("height") or 0),
        fps=data.get("fps"),
        error=data.get("error"),
    )


def _probe_dict(probe: Probe) -> dict:
    return {
        "url": probe.url,
        "success": probe.success,
        "video_codec": probe.video_codec,
        "audio_codec": probe.audio_codec,
        "width": probe.width,
        "height": probe.height,
        "fps": probe.fps,
        "error": probe.error,
    }


def _plan_dict(plan) -> dict:
    return {
        "camera_name": plan.camera_name,
        "ownership": plan.ownership,
        "detect_path": plan.detect_path,
        "detect_width": plan.detect_width,
        "detect_height": plan.detect_height,
        "detect_fps": plan.detect_fps,
        "hwaccel": plan.hwaccel,
        "compatibility": plan.compatibility,
        "gotcha_codes": plan.gotcha_codes,
        "yaml": plan.yaml,
        "main_url": plan.main_url,
        "detect_url": plan.detect_url,
    }


def _answer(question: str, events: list[dict]) -> str:
    q = question.lower()
    people = [event for event in events if str(event.get("label", "")).lower() == "person"]
    if "how many" in q and "people" in q:
        return f"{len(people)} people in the events this node has stored."
    if "package" in q or "deliver" in q:
        hit = next((event for event in reversed(events) if "package" in json.dumps(event).lower()), None)
        return "No package delivery stored on this node." if hit is None else f"Last package: {hit.get('summary', hit)}"
    if not events:
        return "This node has no stored events yet."
    return str(events[-1].get("summary") or events[-1])
