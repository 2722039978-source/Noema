#!/usr/bin/env python3
"""Fetch, audit and stage official Termux QEMU's Android arm64 runtime."""

from __future__ import annotations

import argparse
import json
import posixpath
import re
import tempfile
import urllib.parse
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path, PurePosixPath

from locked_download import read_locked, sha256
from termux_deb import data_tar, read_member, termux_members
from termux_elf import apk_library_name, read_elf, rename_libraries


HERE = Path(__file__).resolve().parent
TOOLPACK = HERE.parent.parent / "toolpack-linux" / "src" / "main"
LIBRARIES = TOOLPACK / "jniLibs" / "arm64-v8a"
ASSETS = TOOLPACK / "assets" / "noema-linux"
PROVENANCE = "termux-qemu-provenance.json"
EXECUTABLES = {
    "qemu-system-aarch64": "libqemu-system-aarch64.so",
    "qemu-img": "libqemu-img.so",
}
# Public NDK libraries available to a native executable at Android API 26.
ANDROID_LIBRARIES = frozenset({"libc.so", "libdl.so", "liblog.so", "libm.so"})
LIBRARY_FILENAME = re.compile(r"lib[A-Za-z0-9_+.-]+\.so")
LICENSE_FILENAME = re.compile(r"(?:copyright|license|licence|copying|bsd)(?:[._-].+)?", re.IGNORECASE)
TERMUX_RESOLVER = b"/data/data/com.termux/files/usr/etc/resolv.conf\0"
NOEMA_RESOLVER = b"resolv.conf"


def check_closure(objects: dict) -> None:
    pending = list(EXECUTABLES)
    visited = set()
    while pending:
        name = pending.pop()
        if name in visited or name in ANDROID_LIBRARIES:
            continue
        if name not in objects:
            raise ValueError(f"unresolved DT_NEEDED {name!r}")
        visited.add(name)
        _, elf, _ = objects[name]
        pending.extend(elf.needed)
    if extra := objects.keys() - visited:
        raise ValueError(f"ELF objects outside the executable dependency closure: {sorted(extra)}")


def file_metadata(content: bytes) -> dict:
    return {"size": len(content), "sha256": sha256(content)}


def collect_packages(lock: dict, cache: Path) -> tuple[dict, dict, dict]:
    objects = {}
    licenses = {}
    packages = {}

    def download(record: dict) -> tuple[str, bytes]:
        path = record["path"]
        if not re.fullmatch(r"pool/main/[A-Za-z0-9_+./:~-]+\.deb", path) or ".." in path.split("/"):
            raise ValueError(f"invalid Termux pool path {path!r}")
        url = lock["repository"] + urllib.parse.quote(path, safe="/")
        return url, read_locked(url, record, cache)

    _, license_deb = download(lock["packages"]["termux-licenses"])
    with data_tar(license_deb) as archive:
        members = termux_members(archive)
        common_licenses = {
            name: read_member(archive, members, name)
            for name in members if name.startswith("share/LICENSES/") and name.endswith(".txt")
        }
        for name, content in common_licenses.items():
            filename = PurePosixPath(name).name.replace(" ", "_")
            licenses[f"termux-licenses/common/{filename}"] = content

    with ThreadPoolExecutor(max_workers=8) as pool:
        for (package, record), (url, blob) in zip(lock["packages"].items(), pool.map(download, lock["packages"].values())):
            packages[package] = {key: record[key] for key in ("version", "sha256", "size", "recipe")}
            packages[package]["url"] = url
            with data_tar(blob) as archive:
                members = termux_members(archive)
                for name, path in record["files"].items():
                    expected_path = f"bin/{name}" if name in EXECUTABLES else f"lib/{name}"
                    if path != expected_path or name in objects:
                        raise ValueError(f"invalid or duplicate ELF member {path!r} in {package}")
                    content = read_member(archive, members, path)
                    elf = read_elf(content)
                    executable = name in EXECUTABLES
                    if (executable and elf.interpreter != "/system/bin/linker64") or (not executable and elf.interpreter):
                        raise ValueError(f"unexpected Android ELF interpreter for {name}: {elf.interpreter!r}")
                    if elf.android_api is None or not 21 <= elf.android_api <= 26:
                        raise ValueError(f"{name} has unsupported Android ABI note {elf.android_api!r}")
                    if elf.soname and elf.soname != name:
                        raise ValueError(f"{name} has unexpected DT_SONAME {elf.soname!r}")
                    objects[name] = (content, elf, package)
                for path, entry in members.items():
                    relative = PurePosixPath(path)
                    if not path.startswith("share/doc/") or not LICENSE_FILENAME.fullmatch(relative.name):
                        continue
                    target = posixpath.normpath(posixpath.join(str(relative.parent), entry.linkname))
                    key = f"{package}/{relative.parts[-2]}/{relative.name}"
                    if entry.issym() and target in common_licenses:
                        licenses[key] = common_licenses[target]
                    else:
                        licenses[key] = read_member(archive, members, path)

    check_closure(objects)
    for package, record in packages.items():
        license_package = lock["packages"][package].get("licensePackage", package)
        paths = sorted(f"licenses/{path}" for path in licenses if path.startswith(f"{license_package}/"))
        if not paths:
            raise ValueError(f"missing license text for {package}")
        record["licenses"] = paths
    return objects, licenses, packages


def stage(lock: dict, cache: Path, libraries: Path, assets: Path) -> None:
    if lock["schemaVersion"] != 1 or lock["architecture"] != "aarch64":
        raise ValueError("unsupported Termux lock format")
    objects, licenses, packages = collect_packages(lock, cache)
    aliases = {name: apk_library_name(name) for name in objects.keys() - EXECUTABLES.keys()}
    aliases.update(EXECUTABLES)
    if len(aliases) != len(set(aliases.values())) or set(aliases.values()) & ANDROID_LIBRARIES:
        raise ValueError("Android library basename collision")

    outputs = {}
    binaries = {}
    library_aliases = {key: value for key, value in aliases.items() if key not in EXECUTABLES}
    for name, (original, elf, package) in sorted(objects.items()):
        # Executable filenames are packaging conventions and never appear in DT_NEEDED.
        content = rename_libraries(original, elf, library_aliases)
        if name == "libslirp.so":
            if content.count(TERMUX_RESOLVER) != 1:
                raise ValueError("cannot uniquely locate the locked libslirp resolver path")
            # QEMU runs in a private app directory with resolv.conf from Android LinkProperties.
            replacement = NOEMA_RESOLVER.ljust(len(TERMUX_RESOLVER), b"\0")
            content = content.replace(TERMUX_RESOLVER, replacement)
        filename = aliases[name]
        outputs[filename] = content
        binaries[filename] = {
            **file_metadata(content),
            "upstreamName": name,
            "upstreamSha256": sha256(original),
            "package": package,
            "androidApi": elf.android_api,
            "ndk": elf.ndk,
            "interpreter": elf.interpreter,
            "loadAlignments": elf.load_alignments,
            "needed": [aliases.get(dependency, dependency) for dependency in elf.needed],
        }
        if name == "libslirp.so":
            binaries[filename]["resolverFileRelativeToQemuWorkingDirectory"] = NOEMA_RESOLVER.decode("ascii")

    marker = assets / PROVENANCE
    old_binaries = set()
    old_licenses = set()
    if marker.is_file():
        previous = json.loads(marker.read_text(encoding="utf-8"))
        old_binaries = {name for name in previous["binaries"] if LIBRARY_FILENAME.fullmatch(name)}
        old_licenses = {
            name for name in previous["licenses"]
            if name.startswith("licenses/") and len(PurePosixPath(name).parts) == 4
            and all(re.fullmatch(r"[A-Za-z0-9._+-]+", part) and part not in (".", "..") for part in name.split("/"))
        }
    if libraries.exists():
        unexpected = {path.name for path in libraries.glob("lib*.so")} - binaries.keys() - old_binaries
        if unexpected:
            raise ValueError(f"unexpected preexisting arm64 libraries: {sorted(unexpected)}")

    provenance = {
        "schemaVersion": 1,
        "architecture": "aarch64",
        "index": lock["index"],
        "qemuSource": lock["qemuSource"],
        "packages": packages,
        "binaries": binaries,
        "licenses": {f"licenses/{key}": file_metadata(text) for key, text in sorted(licenses.items())},
    }
    marker_bytes = (json.dumps(provenance, indent=2, sort_keys=True) + "\n").encode("utf-8")
    # Replace only generated paths. The marker is written last so a partial run cannot pass verification.
    marker.unlink(missing_ok=True)
    for filename, content in outputs.items():
        replace_file(libraries / filename, content, executable=True)
    for filename, content in licenses.items():
        replace_file(assets / "licenses" / filename, content)
    for filename in old_binaries - binaries.keys():
        (libraries / filename).unlink(missing_ok=True)
    for filename in old_licenses - provenance["licenses"].keys():
        (assets / filename).unlink(missing_ok=True)
    checksums = "".join(f"{metadata['sha256']}  {filename}\n" for filename, metadata in sorted(binaries.items()))
    replace_file(libraries / "SHA256SUMS.txt", checksums.encode("ascii"))
    replace_file(marker, marker_bytes)
    print(f"Verified and staged {len(binaries)} Android arm64 ELF objects from {len(packages)} locked Termux packages")
    print(f"Libraries {libraries}")
    print(f"Provenance {marker}")


def replace_file(path: Path, content: bytes, executable: bool = False) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temp = Path(stream.name)
        stream.write(content)
    try:
        temp.chmod(0o755 if executable else 0o644)
        temp.replace(path)
    finally:
        temp.unlink(missing_ok=True)


def verify_apk(apk_path: Path) -> None:
    with zipfile.ZipFile(apk_path) as apk:
        marker = f"assets/noema-linux/{PROVENANCE}"
        provenance = json.loads(apk.read(marker))
        known = json.loads((ASSETS / PROVENANCE).read_bytes())
        if provenance != known:
            raise ValueError("APK provenance does not match the freshly verified runtime")
        binaries = provenance["binaries"]
        arm64 = [item for item in apk.infolist() if item.filename.startswith("lib/arm64-v8a/") and not item.is_dir()]
        if not arm64 or len({item.filename for item in arm64}) != len(arm64):
            raise ValueError("Missing or duplicate ARM64 objects")
        for item in arm64:
            try:
                read_elf(apk.read(item))
            except ValueError as failure:
                raise ValueError(f"{item.filename}: {failure}") from failure
        for filename, metadata in binaries.items():
            entry = f"lib/arm64-v8a/{filename}"
            if file_metadata(apk.read(entry)) != {key: metadata[key] for key in ("size", "sha256")}:
                raise ValueError(f"APK changed or truncated {entry}")
        for filename, metadata in provenance["licenses"].items():
            if file_metadata(apk.read(f"assets/noema-linux/{filename}")) != metadata:
                raise ValueError(f"APK changed or truncated {filename}")
    print(f"Verified 16 KiB PT_LOAD alignment for {len(arm64)} ARM64 ELF objects, {len(binaries)} runtime hashes and {len(provenance['licenses'])} license files in {apk_path}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache-dir", type=Path, default=Path(tempfile.gettempdir()) / "noema-termux-qemu")
    parser.add_argument("--jni-dir", type=Path, default=LIBRARIES)
    parser.add_argument("--assets-dir", type=Path, default=ASSETS)
    parser.add_argument("--verify-apk", type=Path, help="Check an APK against the staged, verified runtime")
    args = parser.parse_args()
    if args.verify_apk:
        verify_apk(args.verify_apk)
        return
    args.cache_dir.mkdir(parents=True, exist_ok=True)
    lock = json.loads((HERE / "termux-qemu.lock.json").read_text(encoding="utf-8"))
    stage(lock, args.cache_dir, args.jni_dir, args.assets_dir)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as exc:
        raise SystemExit(f"QEMU runtime verification failed: {exc}") from exc
