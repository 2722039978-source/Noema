"""Query the guest's actual IPv6 slirp resolver from the guest smoke test."""

import secrets
import socket
import struct


RESOLVER = "fd42:4e6f:656d:6100::3"
QUESTION = b"\x06dl-cdn\x0balpinelinux\x03org\x00" + struct.pack("!HH", 1, 1)


def verified_answer(packet, txid):
    if len(packet) < 12 + len(QUESTION):
        return False
    received, flags, questions, answers, _, _ = struct.unpack_from("!6H", packet)
    if received != txid or (flags & 0xfa0f) != 0x8000 or questions != 1 or answers == 0:
        return False
    if packet[12:12 + len(QUESTION)].lower() != QUESTION:
        return False
    offset = 12 + len(QUESTION)
    for _ in range(answers):
        while offset < len(packet):
            length = packet[offset]
            offset += 1
            if length == 0:
                break
            if length & 0xc0 == 0xc0:
                if offset >= len(packet) or ((length & 0x3f) << 8 | packet[offset]) >= offset - 1:
                    return False
                offset += 1
                break
            if length > 63:
                return False
            offset += length
        if offset + 10 > len(packet):
            return False
        kind, family, _, size = struct.unpack_from("!HHIH", packet, offset)
        offset += 10 + size
        if offset > len(packet):
            return False
        if (kind, family, size) == (1, 1, 4):
            return True
    return False


def probe(resolver=RESOLVER, port=53):
    txid = secrets.randbits(16)
    request = struct.pack("!6H", txid, 0x0100, 1, 0, 0, 0) + QUESTION
    with socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as peer:
        peer.settimeout(3)
        peer.connect((resolver, port))
        for _ in range(3):
            peer.send(request)
            try:
                if verified_answer(peer.recv(4096), txid):
                    return
            except socket.timeout:
                continue
    raise RuntimeError("No matching A response from the guest IPv6 DNS resolver")


if __name__ == "__main__":
    probe()
