#!/usr/bin/env python3
"""Read and validate Noema's read-only virtio public-key seed."""

import base64
import os
import re
from pathlib import Path


def ssh_string(value: bytes) -> bytes:
    return len(value).to_bytes(4, "big") + value


with open("/dev/vdb", "rb") as seed:
    payload = seed.read(4096)
if len(payload) != 4096:
    raise ValueError("Invalid Noema seed size")
match = re.fullmatch(
    rb"NOEMA-SSH-PUBKEY-v1\n(ssh-ed25519|ecdsa-sha2-nistp256) ([A-Za-z0-9+/]+={0,2})\n\x00*",
    payload,
)
if match is None:
    raise ValueError("Invalid Noema seed header or public key")

algorithm, encoded = match.groups()
wire = base64.b64decode(encoded, validate=True)
prefix = ssh_string(algorithm)
if algorithm == b"ssh-ed25519":
    prefix += (32).to_bytes(4, "big")
    length = 32
else:
    prefix += ssh_string(b"nistp256") + (65).to_bytes(4, "big") + b"\x04"
    length = 64
if not wire.startswith(prefix) or len(wire) != len(prefix) + length or base64.b64encode(wire) != encoded:
    raise ValueError("Invalid Noema public key encoding")

os.umask(0o077)
ssh_dir = Path("/root/.ssh")
ssh_dir.mkdir(mode=0o700, exist_ok=True)
ssh_dir.chmod(0o700)
temporary = ssh_dir / "authorized_keys.noema"
temporary.unlink(missing_ok=True)
with temporary.open("xb") as authorized:
    authorized.write(algorithm + b" " + encoded + b"\n")
temporary.replace(ssh_dir / "authorized_keys")
