#!/usr/bin/env python3
"""Build Noema's Alpine aarch64 guest in a disposable local QEMU VM."""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import shutil
import stat
import struct
import subprocess
import tarfile
import tempfile
from pathlib import Path, PurePosixPath

from locked_download import read_locked, sha256


HERE = Path(__file__).resolve().parent
ARCHIVE = "noema-alpine-aarch64.tar.gz"
MANIFEST_FILES = ("alpine-base.qcow2", "vmlinuz-virt", "initramfs-virt")
GUEST_SCRIPTS = ("noema-guest", "noema-net", "noema-dhcp", "noema-authorized-key.py", "noema-preview.py")


def file_metadata(path: Path) -> dict:
    with path.open("rb") as stream:
        return {"size": path.stat().st_size, "sha256": hashlib.file_digest(stream, "sha256").hexdigest()}


def json_file(path: Path, payload: dict) -> None:
    path.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8", newline="\n")


def cpio_entry(stream, name: str, mode: int, data: bytes, uid=0, gid=0, dev_major=0, dev_minor=0) -> None:
    path = name.encode("utf-8") + b"\0"
    fields = (0, mode, uid, gid, 1, 0, len(data), 0, 0, dev_major, dev_minor, len(path), 0)
    header = b"070701" + b"".join(f"{field:08x}".encode("ascii") for field in fields)
    stream.write(header + path)
    stream.write(b"\0" * (-(len(header) + len(path)) % 4))
    stream.write(data)
    stream.write(b"\0" * (-len(data) % 4))


def copy_minirootfs(stream, minirootfs: bytes) -> set[str]:
    directories = {"."}
    with tarfile.open(fileobj=io.BytesIO(minirootfs), mode="r:gz") as archive:
        for entry in archive:
            name = entry.name.removeprefix("./")
            if name == ".":
                continue
            path = PurePosixPath(name)
            if path.is_absolute() or ".." in path.parts or str(path) != name:
                raise ValueError(f"unexpected minirootfs path {name!r}")
            if entry.isdir():
                directories.add(name)
                mode, content = stat.S_IFDIR, b""
            elif entry.isfile():
                mode, content = stat.S_IFREG, archive.extractfile(entry).read()
            elif entry.issym():
                mode, content = stat.S_IFLNK, entry.linkname.encode("utf-8")
            else:
                raise ValueError(f"unsupported minirootfs entry {name!r}")
            cpio_entry(stream, name, mode | entry.mode, content, entry.uid, entry.gid)
    return directories


def extract_boot_kernel(compressed: bytes) -> bytes:
    if compressed[:8] != b"MZ\x00\x00zimg" or compressed[24:29] != b"gzip\0":
        raise ValueError("expected Alpine's gzip-compressed arm64 EFI zboot image")
    offset, size = struct.unpack_from("<II", compressed, 8)
    if offset < 64 or size <= 0 or offset + size > len(compressed):
        raise ValueError("invalid EFI zboot payload bounds")
    image = gzip.decompress(compressed[offset : offset + size])
    if image[56:60] != b"ARM\x64":
        raise ValueError("EFI zboot payload is not an AArch64 Linux Image")
    return image


def installer_modules(archive: tarfile.TarFile, release: str) -> dict[str, bytes]:
    prefix = f"lib/modules/{release}/"
    module_list = archive.extractfile(prefix + "modules.dep").read().decode("ascii")
    dependency_map = {}
    for line in module_list.splitlines():
        module, deps = line.split(":", 1)
        dependency_map[module] = deps.split()
    required = {"virtio_blk.ko.gz", "virtio_net.ko.gz", "ext4.ko.gz", "af_packet.ko.gz"}
    pending = [name for name in dependency_map if PurePosixPath(name).name in required]
    if {PurePosixPath(name).name for name in pending} != required:
        raise ValueError("Alpine's kernel APK is missing installer drivers")
    selected = set()
    while pending:
        name = pending.pop()
        if name not in selected:
            selected.add(name)
            pending.extend(dependency_map[name])
    output = {}
    metadata = []
    for name in sorted(selected):
        stripped = name.removesuffix(".gz")
        output[prefix + stripped] = gzip.decompress(archive.extractfile(prefix + name).read())
        dependencies = " ".join(dep.removesuffix(".gz") for dep in dependency_map[name])
        metadata.append(f"{stripped}: {dependencies}\n")
    output[prefix + "modules.dep"] = "".join(metadata).encode("ascii")
    return output


def make_installer(work: Path, lock: dict, cache: Path) -> bytes:
    repository = lock["repository"]
    minirootfs = read_locked(f"{repository}/{lock['minirootfs']['path']}", lock["minirootfs"], cache)
    kernel_apk = read_locked(f"{repository}/{lock['kernel']['path']}", lock["kernel"], cache)
    with tarfile.open(fileobj=io.BytesIO(gzip.decompress(kernel_apk)), mode="r:", ignore_zeros=True) as archive:
        boot_image = extract_boot_kernel(archive.extractfile("boot/vmlinuz-virt").read())
        modules = installer_modules(archive, lock["kernel"]["release"])
    (work / "vmlinuz-virt").write_bytes(boot_image)

    payload = {
        **modules,
        "noema/minirootfs.tar.gz": minirootfs,
        "noema/linux-virt.apk": kernel_apk,
        "noema/repositories": f"{repository}/main\n{repository}/community\n".encode("ascii"),
    }
    for filename in GUEST_SCRIPTS:
        payload[f"noema/{filename}"] = (HERE / "guest" / filename).read_text(encoding="utf-8").encode("utf-8")

    with (work / "installer.gz").open("wb") as destination, gzip.GzipFile(fileobj=destination, mode="wb", mtime=0) as out:
        directories = copy_minirootfs(out, minirootfs)
        for name, content in payload.items():
            for parent in reversed(PurePosixPath(name).parents):
                dirname = str(parent)
                if dirname not in directories:
                    cpio_entry(out, dirname, stat.S_IFDIR | 0o755, b"")
                    directories.add(dirname)
            cpio_entry(out, name, stat.S_IFREG | 0o644, content)
        cpio_entry(out, "init", stat.S_IFREG | 0o755, (HERE / "guest" / "install-alpine.sh").read_text(encoding="utf-8").encode("utf-8"))
        cpio_entry(out, "dev/console", stat.S_IFCHR | 0o600, b"", dev_major=5, dev_minor=1)
        cpio_entry(out, "TRAILER!!!", 0, b"")
    return boot_image


def installed_packages(database: bytes) -> list[dict]:
    packages = []
    for paragraph in database.decode("utf-8").split("\n\n"):
        fields = {line[0]: line[2:] for line in paragraph.splitlines() if len(line) > 2 and line[1] == ":"}
        if "P" not in fields:
            continue
        packages.append({
            "name": fields["P"],
            "version": fields["V"],
            "license": fields.get("L"),
            "origin": fields.get("o"),
            "packageChecksum": fields.get("C"),
            "sourceCommit": f"https://gitlab.alpinelinux.org/alpine/aports/-/commit/{fields['c']}" if fields.get("c") else None,
        })
    return sorted(packages, key=lambda package: package["name"])


def run_installer(work: Path, qemu: str, qemu_img: str, timeout: int) -> list[dict]:
    subprocess.run([qemu_img, "create", "-f", "qcow2", "-o", "compat=1.1", "alpine-base.qcow2", "4G"], cwd=work, check=True)
    with (work / "transfer.raw").open("wb") as transfer:
        transfer.truncate(64 * 1024 * 1024)
    command = [
        qemu, "-machine", "virt", "-cpu", "max", "-accel", "tcg,thread=multi", "-smp", "2", "-m", "2048",
        "-nodefaults", "-display", "none", "-monitor", "none", "-serial", "stdio", "-no-reboot",
        "-kernel", "vmlinuz-virt", "-initrd", "installer.gz", "-append", "console=ttyAMA0 rdinit=/init panic=5 quiet",
        "-drive", "if=none,id=disk,format=qcow2,file=alpine-base.qcow2", "-device", "virtio-blk-pci,drive=disk",
        "-drive", "if=none,id=transfer,format=raw,file=transfer.raw", "-device", "virtio-blk-pci,drive=transfer",
        "-netdev", "user,id=builder", "-device", "virtio-net-pci,netdev=builder,romfile=",
        "-device", "virtio-rng-pci",
    ]
    with (work / "alpine-build.log").open("wb") as log:
        result = subprocess.run(command, cwd=work, stdout=log, stderr=subprocess.STDOUT, timeout=timeout)
    log = (work / "alpine-build.log").read_text(encoding="utf-8", errors="replace")
    print(log, end="", flush=True)
    if result.returncode or "NOEMA_BUILD_OK=1" not in log.splitlines():
        raise ValueError("Alpine installer did not finish")
    subprocess.run([qemu_img, "check", "-f", "qcow2", "alpine-base.qcow2"], cwd=work, check=True)

    with tarfile.open(work / "transfer.raw", mode="r:") as transfer:
        entries = transfer.getmembers()
        if {entry.name for entry in entries} != {"boot/initramfs-virt", "lib/apk/db/installed"} or len(entries) != 2:
            raise ValueError("unexpected files in Alpine installer transfer")
        if any(not entry.isfile() or not 0 < entry.size <= 32 * 1024 * 1024 for entry in entries):
            raise ValueError("invalid Alpine installer file type or size")
        (work / "initramfs-virt").write_bytes(transfer.extractfile("boot/initramfs-virt").read())
        return installed_packages(transfer.extractfile("lib/apk/db/installed").read())


def package_guest(work: Path, lock: dict, packages: list[dict], output: Path) -> None:
    files = {filename: file_metadata(work / filename) for filename in MANIFEST_FILES}
    json_file(work / "manifest.json", {
        "schemaVersion": 1, "architecture": "aarch64", "distribution": "alpine",
        "version": lock["version"], "files": files,
    })
    with (work / ARCHIVE).open("wb") as target:
        with gzip.GzipFile(fileobj=target, filename="", mode="wb", compresslevel=6, mtime=0) as compressed:
            with tarfile.open(fileobj=compressed, mode="w|", format=tarfile.USTAR_FORMAT) as archive:
                for filename in ("manifest.json", *MANIFEST_FILES):
                    source = work / filename
                    member = tarfile.TarInfo(filename)
                    member.mode = 0o644
                    member.size = source.stat().st_size
                    with source.open("rb") as stream:
                        archive.addfile(member, stream)
    artifact = file_metadata(work / ARCHIVE)
    (work / (ARCHIVE + ".sha256")).write_text(f"{artifact['sha256']}  {ARCHIVE}\n", encoding="ascii", newline="\n")
    provenance = "noema-alpine-aarch64.provenance.json"
    json_file(work / provenance, {"schemaVersion": 1, "inputs": lock, "releaseAsset": artifact, "packages": packages})
    for name in (ARCHIVE, ARCHIVE + ".sha256", provenance):
        (work / name).replace(output / name)
    print(f"Built {output / ARCHIVE} ({artifact['size']} bytes, SHA-256 {artifact['sha256']})")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, default=HERE.parent.parent / "build" / "linux-runtime")
    parser.add_argument("--cache-dir", type=Path, default=Path(tempfile.gettempdir()) / "noema-alpine-sources")
    parser.add_argument("--qemu", default=shutil.which("qemu-system-aarch64"))
    parser.add_argument("--qemu-img", default=shutil.which("qemu-img"))
    parser.add_argument("--timeout", type=int, default=1200)
    args = parser.parse_args()
    if not args.qemu or not args.qemu_img:
        parser.error("qemu-system-aarch64 and qemu-img are required")
    qemu, qemu_img = (str(Path(tool).resolve()) for tool in (args.qemu, args.qemu_img))
    args.cache_dir.mkdir(parents=True, exist_ok=True)
    output = args.output_dir.resolve()
    output.mkdir(parents=True, exist_ok=True)
    lock = json.loads((HERE / "alpine.lock.json").read_bytes())
    with tempfile.TemporaryDirectory(prefix="alpine-build-", dir=output) as directory:
        work = Path(directory)
        make_installer(work, lock, args.cache_dir)
        try:
            packages = run_installer(work, qemu, qemu_img, args.timeout)
            package_guest(work, lock, packages, output)
        finally:
            if (work / "alpine-build.log").is_file():
                shutil.copyfile(work / "alpine-build.log", output / "alpine-build.log")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.SubprocessError, tarfile.TarError) as exc:
        raise SystemExit(f"Alpine image build failed: {exc}") from exc
