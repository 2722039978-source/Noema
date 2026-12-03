#!/usr/bin/python3
"""One read-only HTTP request to the approved guest loopback port, then exit."""
import http.client
import re
import signal
import socket
import sys
from urllib.parse import unquote

MAX_BYTES = 2 * 1024 * 1024
SAFE_TYPES = {
    "text/html", "text/plain", "text/css", "text/javascript", "application/javascript",
    "application/json", "image/png", "image/jpeg", "image/webp", "image/gif",
    "image/x-icon", "font/woff", "font/woff2",
}


def main(mode, port, reader, writer):
    if not 1024 <= port <= 65535:
        raise ValueError("invalid preview port")
    if mode == "probe":
        with socket.create_connection(("127.0.0.1", port), timeout=3):
            writer.write(b"NOEMA_HTTP_PREVIEW_1\n")
        return
    if mode != "read":
        raise ValueError("invalid preview operation")
    line = reader.readline(2049)
    match = re.fullmatch(rb"(GET|HEAD) (/[^\x00-\x20\x7f-\xff]*)\n", line)
    if not match or match[2].startswith(b"//") or b"\\" in match[2] or b"#" in match[2]:
        raise ValueError("invalid origin-form request")
    method, path = (part.decode("ascii") for part in match.groups())
    pathname = unquote(path.partition("?")[0], errors="strict")
    if pathname.startswith("//") or any(p in {".", ".."} for p in pathname.split("/")) or any(
        c in {"%", "\\"} or ord(c) < 32 or ord(c) == 127 for c in pathname
    ):
        raise ValueError("invalid preview path")
    guest = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
    try:
        guest.request(method, path, headers={"Accept-Encoding": "identity", "Connection": "close"})
        response = guest.getresponse()
        mime = response.headers.get_content_type()
        if response.status != 200 or mime not in SAFE_TYPES or response.getheader("Content-Encoding", "identity") != "identity":
            raise ValueError("unsupported preview response")
        data = response.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES:
            raise ValueError("preview too large")
        writer.write(f"{mime} {len(data)}\n".encode("ascii"))
        writer.write(data)
    finally:
        guest.close()


if __name__ == "__main__":
    try:
        signal.alarm(8)
        main(sys.argv[1], int(sys.argv[2]), sys.stdin.buffer, sys.stdout.buffer)
    except (OSError, ValueError, IndexError, http.client.HTTPException):
        sys.exit(2)
