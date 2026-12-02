"""Minimal DNS-SD announcement for `_frigate-node._tcp.local`."""

from __future__ import annotations

import socket
import struct


def _name(parts: list[str]) -> bytes:
    out = b""
    for part in parts:
        raw = part.encode()
        out += bytes([len(raw)]) + raw
    return out + b"\x00"


def encode_txt(attributes: dict[str, str]) -> bytes:
    blob = b""
    for key, value in attributes.items():
        item = f"{key}={value}".encode()
        blob += bytes([len(item)]) + item
    return blob


def announcement(hostname: str, service: str, port: int, ip: str, txt: dict[str, str]) -> bytes:
    """One unsolicited mDNS response advertising the companion."""
    instance = service  # already like "Yard CM5"
    service_type = ["_frigate-node", "_tcp", "local"]
    host_parts = [hostname, "local"]
    ptr_name = _name(service_type)
    instance_name = _name([instance, *service_type])
    host_name = _name(host_parts)
    txt = encode_txt(txt)

    def record(name: bytes, rtype: int, rclass: int, ttl: int, data: bytes) -> bytes:
        return name + struct.pack(">HHIH", rtype, rclass, ttl, len(data)) + data

    ip_bytes = socket.inet_aton(ip)
    ptr = record(ptr_name, 12, 0x8001, 120, instance_name)
    srv = record(instance_name, 33, 0x8001, 120, struct.pack(">HHH", 0, 0, port) + host_name)
    txt_rec = record(instance_name, 16, 0x8001, 120, txt or b"\x00")
    a_rec = record(host_name, 1, 0x8001, 120, ip_bytes)
    header = struct.pack(">HHHHHH", 0, 0x8400, 0, 4, 0, 0)
    return header + ptr + srv + txt_rec + a_rec


def parse_header(packet: bytes) -> tuple[int, int]:
    _ident, flags, _questions, answers, _auth, _extra = struct.unpack(">HHHHHH", packet[:12])
    return flags, answers
