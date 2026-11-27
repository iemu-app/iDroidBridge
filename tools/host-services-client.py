#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Talk to the guest's host services (protocol/host-services.md) from a Mac.

The macOS launcher forwards a loopback port to the guest's vsock port 5562:

    tools/boot_android.py ... --vsock-forward 5562-5562      (in Kernarium)
    tools/host-services-client.py hello
    tools/host-services-client.py clipboard "text for Android"
    tools/host-services-client.py config --night --locales zh-Hant-TW,en-US
    tools/host-services-client.py listen --save DIR

The guest keeps one connection, so each run replaces the previous one.
"""
from __future__ import annotations

import argparse
import json
import socket
import struct
import sys
from pathlib import Path

MAX_HEADER = 64 * 1024
MAX_BODY = 64 * 1024 * 1024


def send(sock: socket.socket, header: dict, body: bytes = b"") -> None:
    encoded = json.dumps(header, ensure_ascii=False).encode()
    sock.sendall(struct.pack("<II", len(encoded), len(body)) + encoded + body)


def receive_exactly(sock: socket.socket, count: int) -> bytes:
    data = bytearray()
    while len(data) < count:
        chunk = sock.recv(min(count - len(data), 1 << 20))
        if not chunk:
            raise EOFError("the guest closed the connection")
        data.extend(chunk)
    return bytes(data)


def receive(sock: socket.socket) -> tuple[dict, bytes]:
    header_length, body_length = struct.unpack("<II", receive_exactly(sock, 8))
    if not 0 < header_length <= MAX_HEADER or body_length > MAX_BODY:
        raise ValueError(f"frame out of range: {header_length}/{body_length}")
    header = json.loads(receive_exactly(sock, header_length))
    return header, receive_exactly(sock, body_length)


def connect(port: int, timeout: float) -> tuple[socket.socket, dict]:
    sock = socket.create_connection(("127.0.0.1", port), timeout=timeout)
    send(sock, {"t": "hello", "v": 1, "caps": ["clipboard", "config", "share"]})
    while True:
        header, _ = receive(sock)
        if header.get("t") == "hello":
            return sock, header


def save_share(header: dict, body: bytes, directory: Path) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    offset = 0
    for entry in header.get("files", []):
        size = int(entry["size"])
        name = Path(str(entry.get("name") or "shared")).name or "shared"
        target = directory / name
        target.write_bytes(body[offset:offset + size])
        offset += size
        print(f"  saved {target} ({entry.get('mime')}, {size} bytes)")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--port", type=int, default=5562,
                        help="the loopback port forwarded to vsock 5562")
    parser.add_argument("--timeout", type=float, default=10.0)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("hello", help="print the guest's hello")
    clip = commands.add_parser("clipboard", help="put text on Android's clipboard")
    clip.add_argument("text")
    config = commands.add_parser("config", help="set appearance and language")
    mode = config.add_mutually_exclusive_group()
    mode.add_argument("--night", dest="night", action="store_true", default=None)
    mode.add_argument("--day", dest="night", action="store_false")
    config.add_argument("--locales")
    config.add_argument("--font-scale", type=float)
    listen = commands.add_parser("listen", help="print what the guest sends")
    listen.add_argument("--save", type=Path, help="write shared files here")
    listen.add_argument("--seconds", type=float, default=0,
                        help="stop after this long (default: run until the guest closes)")
    options = parser.parse_args()

    sock, hello = connect(options.port, options.timeout)
    print("guest:", json.dumps(hello, ensure_ascii=False))
    if options.command == "clipboard":
        send(sock, {"t": "clipboard", "mime": "text/plain"}, options.text.encode())
    elif options.command == "config":
        header = {"t": "config"}
        if options.night is not None:
            header["night"] = options.night
        if options.locales:
            header["locales"] = options.locales
        if options.font_scale is not None:
            header["fontScale"] = options.font_scale
        send(sock, header)
    elif options.command == "listen":
        sock.settimeout(options.seconds or None)
        try:
            while True:
                header, body = receive(sock)
                print("guest:", json.dumps(header, ensure_ascii=False))
                if header.get("t") == "clipboard":
                    print("  text:", body.decode(errors="replace"))
                elif header.get("t") == "share" and options.save:
                    save_share(header, body, options.save)
        except (TimeoutError, socket.timeout):
            pass
        except EOFError as error:
            print(error)
    sock.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
