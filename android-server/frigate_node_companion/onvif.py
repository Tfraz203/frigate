"""Small ONVIF probe: device info plus stream URIs.

Many cameras want a separate ONVIF user and HTTP digest. This does not try to
be a full ONVIF stack. Frigate's own ONVIF client remains the one that drives PTZ.
"""

from __future__ import annotations

import xml.etree.ElementTree as ET
from urllib.request import HTTPDigestAuthHandler, HTTPPasswordMgrWithDefaultRealm, Request, build_opener


DEVICE_NS = "http://www.onvif.org/ver10/device/wsdl"
MEDIA_NS = "http://www.onvif.org/ver10/media/wsdl"
SOAP = "http://www.w3.org/2003/05/soap-envelope"

DEVICE_INFO = f"""<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="{SOAP}" xmlns:tds="{DEVICE_NS}">
  <s:Body><tds:GetDeviceInformation/></s:Body>
</s:Envelope>
"""

GET_PROFILES = f"""<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="{SOAP}" xmlns:trt="{MEDIA_NS}">
  <s:Body><trt:GetProfiles/></s:Body>
</s:Envelope>
"""


def stream_uri_body(token: str) -> str:
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="{SOAP}" xmlns:trt="{MEDIA_NS}" xmlns:tt="http://www.onvif.org/ver10/schema">
  <s:Body>
    <trt:GetStreamUri>
      <trt:StreamSetup>
        <tt:Stream>RTP-Unicast</tt:Stream>
        <tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport>
      </trt:StreamSetup>
      <trt:ProfileToken>{token}</trt:ProfileToken>
    </trt:GetStreamUri>
  </s:Body>
</s:Envelope>
"""


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def _find_text(root: ET.Element, name: str) -> str | None:
    for node in root.iter():
        if _local(node.tag) == name and node.text:
            return node.text.strip()
    return None


def _profile_tokens(root: ET.Element) -> list[str]:
    tokens: list[str] = []
    for node in root.iter():
        if _local(node.tag) == "Profiles":
            token = node.attrib.get("token")
            if token:
                tokens.append(token)
    return tokens


def parse_device_info(xml_text: str) -> dict:
    root = ET.fromstring(xml_text)
    return {
        "manufacturer": _find_text(root, "Manufacturer"),
        "model": _find_text(root, "Model"),
        "firmware": _find_text(root, "FirmwareVersion"),
    }


def parse_profiles(xml_text: str) -> list[str]:
    return _profile_tokens(ET.fromstring(xml_text))


def parse_stream_uri(xml_text: str) -> str | None:
    return _find_text(ET.fromstring(xml_text), "Uri")


def probe_onvif(host: str, port: int, user: str, password: str, timeout: int = 8, poster=None) -> dict:
    """poster(path, body) -> xml text, so tests do not need a camera."""
    if poster is None:
        poster = _digest_poster(host, port, user, password, timeout)
    try:
        info_xml = poster("/onvif/device_service", DEVICE_INFO)
        info = parse_device_info(info_xml)
        profiles_xml = poster("/onvif/media_service", GET_PROFILES)
        tokens = parse_profiles(profiles_xml)
        uris = []
        for token in tokens:
            uri_xml = poster("/onvif/media_service", stream_uri_body(token))
            uri = parse_stream_uri(uri_xml)
            if uri:
                uris.append(uri)
        return {"success": True, "host": host, "port": port, **info, "rtsp_candidates": uris}
    except Exception as err:  # network, auth, and XML failures all become a probe miss
        return {"success": False, "host": host, "port": port, "message": str(err), "rtsp_candidates": []}


def _digest_poster(host: str, port: int, user: str, password: str, timeout: int):
    manager = HTTPPasswordMgrWithDefaultRealm()
    base = f"http://{host}:{port}"
    manager.add_password(None, base, user, password)
    opener = build_opener(HTTPDigestAuthHandler(manager))

    def poster(path: str, body: str) -> str:
        request = Request(
            base + path,
            data=body.encode(),
            headers={"Content-Type": "application/soap+xml; charset=utf-8"},
            method="POST",
        )
        with opener.open(request, timeout=timeout) as response:
            return response.read().decode()

    return poster
