import json
import tempfile
import threading
import unittest
import urllib.request
from pathlib import Path

from frigate_node_companion.mdns import announcement, parse_header
from frigate_node_companion.mirror import RecordingMirror
from frigate_node_companion.onvif import parse_device_info, parse_profiles, parse_stream_uri, probe_onvif
from frigate_node_companion.planner import Draft, Probe, build_plan, candidate_urls
from frigate_node_companion.probe import parse_ffprobe_json, run_ffprobe
from frigate_node_companion.server import Companion, CompanionServer


class PlannerTest(unittest.TestCase):
    def test_templates_match_frigate_wizard(self):
        dahua = Draft("yard", "customer", "dahua", "10.0.0.8", "admin", "secret")
        urls = candidate_urls(dahua)
        self.assertEqual(
            "rtsp://admin:secret@10.0.0.8:554/cam/realmonitor?channel=1&subtype=0",
            urls[0],
        )
        self.assertIn("subtype=1", urls[1])
        hik = Draft("door", "installed", "hikvision", "10.0.0.9", "admin", "p@ss")
        self.assertIn("p%40ss", candidate_urls(hik)[0])
        self.assertIn("/102", candidate_urls(hik)[1])
        reolink = Draft("gate", "customer", "reolink", "10.0.0.10", "admin", "pw", reolink_protocol="http-flv")
        self.assertIn("channel0_main.bcs", candidate_urls(reolink)[0])
        self.assertIn("channel0_ext.bcs", candidate_urls(reolink)[1])

    def test_substream_and_fallbacks(self):
        draft = Draft("yard", "customer", "dahua", "10.0.0.8", "admin", "secret", link="wifi")
        plan = build_plan(
            draft,
            Probe("main", True, "h264", "aac", 2560, 1440, 15),
            Probe("sub", True, "hevc", "aac", 640, 360, 5),
        )
        self.assertEqual("substream", plan.detect_path)
        self.assertEqual("preset-rpi-64-h265", plan.hwaccel)
        self.assertIn("wifi", plan.gotcha_codes)
        self.assertEqual("warn", plan.compatibility)
        self.assertIn("fps: 5", plan.yaml)

        bare = Draft("lot", "installed", "other", "10.0.0.5", custom_main_url="rtsp://10.0.0.5/main")
        h264 = build_plan(bare, Probe("rtsp://10.0.0.5/main", True, "h264", "pcmu", 1920, 1080, 20), None)
        self.assertEqual("transcode", h264.detect_path)
        self.assertIn("transcode-cpu", h264.gotcha_codes)
        self.assertIn("audio-not-aac", h264.gotcha_codes)
        self.assertIsNone(h264.hwaccel)

        hevc = build_plan(
            bare,
            Probe("rtsp://10.0.0.5/hevc", True, "hevc", "aac", 1920, 1080, 15),
            Probe("missing", False, error="404"),
        )
        self.assertEqual("main_downscaled", hevc.detect_path)
        self.assertEqual("preset-rpi-64-h265", hevc.hwaccel)
        self.assertIn("hevc-live", hevc.gotcha_codes)

        blocked = build_plan(
            Draft("bad", "customer", "foscam", "10.0.0.4", "admin", "pw"),
            Probe("rtsp://bad", False, error="timeout"),
            None,
        )
        self.assertEqual("blocked", blocked.compatibility)


class MirrorProbeTest(unittest.TestCase):
    def test_mirror_copies_and_reports_health(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "rec"
            dest = root / "nas"
            (source / "yard").mkdir(parents=True)
            (source / "yard" / "clip.mp4").write_bytes(b"video")
            mirror = RecordingMirror(source, dest)
            state = mirror.scan()
            self.assertTrue(state.ok)
            self.assertEqual(b"video", (dest / "yard" / "clip.mp4").read_bytes())
            again = mirror.scan()
            self.assertEqual(1, again.copied_files)
            missing = RecordingMirror(root / "nope", dest / "other")
            self.assertFalse(missing.scan().ok)

    def test_ffprobe_parser(self):
        payload = json.dumps({
            "streams": [
                {"codec_type": "video", "codec_name": "hevc", "width": 640, "height": 360, "avg_frame_rate": "5/1"},
                {"codec_type": "audio", "codec_name": "aac"},
            ]
        })
        probe = parse_ffprobe_json("rtsp://cam", payload, 0)
        self.assertTrue(probe.success)
        self.assertEqual("hevc", probe.video_codec)
        self.assertEqual(5.0, probe.fps)

        class Result:
            returncode = 0
            stdout = payload
            stderr = ""

        ran = run_ffprobe("rtsp://cam", runner=lambda cmd: Result())
        self.assertTrue(ran.success)
        self.assertIn("ffprobe", " ".join(["ffprobe"]))


class OnvifMdnsTest(unittest.TestCase):
    def test_onvif_parse_and_poster(self):
        info = """<Envelope><Body><GetDeviceInformationResponse>
            <Manufacturer>Dahua</Manufacturer><Model>IPC</Model><FirmwareVersion>1</FirmwareVersion>
            </GetDeviceInformationResponse></Body></Envelope>"""
        self.assertEqual("Dahua", parse_device_info(info)["manufacturer"])
        profiles = '<Profiles token="main"/><Profiles token="sub"/>'
        self.assertEqual(["main", "sub"], parse_profiles(f"<root>{profiles}</root>"))
        self.assertEqual("rtsp://cam/main", parse_stream_uri("<Uri>rtsp://cam/main</Uri>"))

        def poster(path, body):
            if "GetDeviceInformation" in body:
                return info
            if "GetProfiles" in body:
                return f"<root>{profiles}</root>"
            return "<Uri>rtsp://cam/main</Uri>"

        result = probe_onvif("10.0.0.8", 80, "onvif", "secret", poster=poster)
        self.assertTrue(result["success"])
        self.assertEqual(["rtsp://cam/main", "rtsp://cam/main"], result["rtsp_candidates"])

    def test_mdns_packet_advertises_four_answers(self):
        packet = announcement("yard", "Yard CM5", 8787, "10.0.0.20", {"path": "/"})
        flags, answers = parse_header(packet)
        self.assertEqual(0x8400, flags)
        self.assertEqual(4, answers)
        self.assertIn(b"_frigate-node", packet)


class ServerTest(unittest.TestCase):
    def test_health_plan_and_token(self):
        with tempfile.TemporaryDirectory() as tmp:
            companion = Companion(Path(tmp) / "rec", Path(tmp) / "nas", token="secret", node_name="yard")
            server = CompanionServer(("127.0.0.1", 0), companion)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            port = server.server_address[1]
            try:
                self.assertEqual(401, _status(port, "/health"))
                health = _json(port, "/health", token="secret")
                self.assertTrue(health["ok"])
                plan = _json(port, "/api/cameras/plan", token="secret", method="POST", payload={
                    "draft": {
                        "camera_name": "yard",
                        "brand": "dahua",
                        "host": "10.0.0.8",
                        "username": "admin",
                        "password": "secret",
                        "ownership": "customer",
                    },
                    "main": {"url": "rtsp://main", "success": True, "video_codec": "h264", "width": 1920, "height": 1080, "fps": 5, "audio_codec": "aac"},
                    "sub": {"url": "rtsp://sub", "success": True, "video_codec": "h264", "width": 640, "height": 360, "fps": 5},
                })
                self.assertEqual("substream", plan["detect_path"])
                stored = _json(port, "/api/cameras/proposals", token="secret", method="POST", payload={"yaml": plan["yaml"]})
                self.assertFalse(stored["applied"])
                answer = _json(port, "/api/ask?q=how%20many%20people", token="secret")
                self.assertIn("0 people", answer["answer"])
            finally:
                server.shutdown()


def _status(port: int, path: str) -> int:
    try:
        urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=3)
        return 200
    except urllib.error.HTTPError as err:
        return err.code


def _json(port: int, path: str, token: str, method: str = "GET", payload: dict | None = None) -> dict:
    data = None if payload is None else json.dumps(payload).encode()
    request = urllib.request.Request(
        f"http://127.0.0.1:{port}{path}",
        data=data,
        method=method,
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=3) as response:
        return json.loads(response.read().decode())


if __name__ == "__main__":
    unittest.main()
