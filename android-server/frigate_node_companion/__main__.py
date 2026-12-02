"""python -m frigate_node_companion"""

from __future__ import annotations

import argparse
import socket
from pathlib import Path

from .mdns import announcement
from .server import Companion, CompanionServer


def main() -> None:
    parser = argparse.ArgumentParser(description="Frigate CM5 companion")
    parser.add_argument("--recordings", default="/media/frigate/recordings")
    parser.add_argument("--mirror", default="/mnt/nas/frigate")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--name", default=socket.gethostname())
    parser.add_argument("--token", default="")
    parser.add_argument("--frigate", default="http://127.0.0.1:5000")
    parser.add_argument("--no-mdns", action="store_true")
    args = parser.parse_args()
    companion = Companion(
        recordings=Path(args.recordings),
        mirror_dest=Path(args.mirror),
        token=args.token,
        node_name=args.name,
        frigate_url=args.frigate,
    )
    server = CompanionServer(("0.0.0.0", args.port), companion)
    if not args.no_mdns:
        _advertise(args.name, args.port)
    print(f"companion listening on {args.port} for {args.name}")
    server.serve_forever()


def _advertise(name: str, port: int) -> None:
    try:
        ip = _local_ip()
        packet = announcement(name, name, port, ip, {"path": "/", "version": "1"})
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
        sock.sendto(packet, ("224.0.0.251", 5353))
        sock.close()
    except OSError as err:
        print(f"mDNS announcement skipped: {err}")


def _local_ip() -> str:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("192.0.2.1", 9))
        return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


if __name__ == "__main__":
    main()
