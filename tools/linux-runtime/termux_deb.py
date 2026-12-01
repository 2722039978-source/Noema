"""Read the locked Termux packages without dpkg or filesystem extraction."""

from __future__ import annotations

import io
import posixpath
import tarfile
from contextlib import contextmanager


TERMUX_PREFIX = "data/data/com.termux/files/usr/"


@contextmanager
def data_tar(blob: bytes):
    if not blob.startswith(b"!<arch>\n"):
        raise ValueError("not a Debian ar archive")
    offset = 8
    while offset + 60 <= len(blob):
        header = blob[offset : offset + 60]
        if header[-2:] != b"`\n":
            raise ValueError("invalid Debian ar member header")
        name = header[:16].decode("ascii").strip().rstrip("/")
        size = int(header[48:58])
        start = offset + 60
        if size < 0 or start + size > len(blob):
            raise ValueError("truncated Debian ar member")
        if name in {"data.tar.xz", "data.tar.gz", "data.tar"}:
            with tarfile.open(fileobj=io.BytesIO(blob[start : start + size]), mode="r:*") as archive:
                yield archive
            return
        offset = start + size + (size % 2)
    raise ValueError("Debian package has no supported data.tar member")


def termux_members(archive: tarfile.TarFile) -> dict[str, tarfile.TarInfo]:
    """Index only entries under the official Android Termux prefix."""
    members = {}
    for entry in archive:
        path = entry.name.removeprefix("./")
        if not path.startswith(TERMUX_PREFIX) or entry.isdir():
            continue
        relative = path.removeprefix(TERMUX_PREFIX)
        if not relative or posixpath.normpath(relative) != relative or relative.startswith("../"):
            raise ValueError(f"invalid Debian member path {entry.name!r}")
        if relative in members:
            raise ValueError(f"duplicate Debian member {entry.name!r}")
        members[relative] = entry
    return members


def read_member(archive: tarfile.TarFile, members: dict, path: str) -> bytes:
    seen = set()
    while path not in seen:
        seen.add(path)
        entry = members.get(path)
        if entry is None:
            raise ValueError(f"missing Debian member {path!r}")
        if entry.isfile():
            with archive.extractfile(entry) as stream:
                return stream.read()
        if entry.issym():
            if entry.linkname.startswith("/" + TERMUX_PREFIX):
                path = entry.linkname.removeprefix("/" + TERMUX_PREFIX)
            else:
                path = posixpath.normpath(posixpath.join(posixpath.dirname(path), entry.linkname))
        elif entry.islnk() and entry.linkname.removeprefix("./").startswith(TERMUX_PREFIX):
            path = entry.linkname.removeprefix("./").removeprefix(TERMUX_PREFIX)
        else:
            raise ValueError(f"unsupported Debian member {path!r}")
    raise ValueError(f"cyclic Debian link {path!r}")
