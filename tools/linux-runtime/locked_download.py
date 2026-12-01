"""Fetch HTTPS build inputs against a committed byte count and SHA-256."""

import hashlib
import re
import tempfile
import urllib.parse
import urllib.request
from pathlib import Path


def sha256(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def read_locked(url: str, record: dict, cache: Path) -> bytes:
    digest = record["sha256"]
    if not re.fullmatch(r"[0-9a-f]{64}", digest) or type(record["size"]) is not int or record["size"] <= 0:
        raise ValueError(f"invalid lock entry for {url}")
    destination = cache / digest
    if destination.is_file():
        content = destination.read_bytes()
    else:
        request = urllib.request.Request(url, headers={"User-Agent": "Noema Linux runtime fetcher"})
        with urllib.request.urlopen(request, timeout=60) as response:
            if urllib.parse.urlsplit(response.url).scheme != "https":
                raise ValueError(f"refused non-HTTPS download for {url}")
            content = response.read(record["size"] + 1)
    if len(content) != record["size"] or sha256(content) != digest:
        raise ValueError(f"size or SHA-256 mismatch for {url}; check cached file {destination}")
    if not destination.exists():
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as output:
            temp = Path(output.name)
            output.write(content)
        try:
            temp.replace(destination)
        finally:
            temp.unlink(missing_ok=True)
    return content
