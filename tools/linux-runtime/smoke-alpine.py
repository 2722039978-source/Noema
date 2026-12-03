#!/usr/bin/env python3
"""Boot the exact release artifact and exercise the Noema SSH and workspace contract."""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import tarfile
import tempfile
import time
from pathlib import Path


ARCHIVE = "noema-alpine-aarch64.tar.gz"
FILES = {"alpine-base.qcow2", "vmlinuz-virt", "initramfs-virt"}
HOST_MAC = "52:54:00:12:34:50"
EGRESS_MAC = "52:54:00:12:34:51"


def sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def unpack_release(directory: Path, work: Path) -> None:
    archive = directory / ARCHIVE
    digest_line = (directory / (ARCHIVE + ".sha256")).read_text(encoding="ascii").strip()
    if digest_line != f"{sha256(archive)}  {ARCHIVE}":
        raise ValueError("release archive SHA-256 mismatch")
    extracted = set()
    with tarfile.open(archive, mode="r|gz") as bundle:
        for member in bundle:
            if member.name not in FILES | {"manifest.json"} or member.name in extracted or not member.isfile():
                raise ValueError(f"unexpected release archive member {member.name!r}")
            extracted.add(member.name)
            with (work / member.name).open("xb") as output:
                shutil.copyfileobj(bundle.extractfile(member), output)
    manifest = json.loads((work / "manifest.json").read_bytes())
    if extracted != FILES | {"manifest.json"} or set(manifest) != {
        "schemaVersion", "architecture", "distribution", "version", "files",
    }:
        raise ValueError("release archive or manifest is incomplete")
    locked_version = json.loads(Path(__file__).with_name("alpine.lock.json").read_bytes())["version"]
    if manifest["schemaVersion"] != 1 or manifest["architecture"] != "aarch64" or manifest["distribution"] != "alpine" or manifest["version"] != locked_version:
        raise ValueError("unsupported manifest identity")
    if set(manifest["files"]) != FILES:
        raise ValueError("unexpected manifest file list")
    for filename in FILES:
        path = work / filename
        if manifest["files"][filename] != {"size": path.stat().st_size, "sha256": sha256(path)}:
            raise ValueError(f"release payload {filename} differs from manifest")


def wait_for(callback, timeout: float, label: str):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if result := callback():
            return result
        time.sleep(0.25)
    raise TimeoutError(f"timed out waiting for {label}")


def reserve_ports() -> tuple[int, int]:
    with socket.socket() as ssh, socket.socket() as qmp:
        ssh.bind(("127.0.0.1", 0))
        qmp.bind(("127.0.0.1", 0))
        return ssh.getsockname()[1], qmp.getsockname()[1]


def connect_qmp(port: int, process: subprocess.Popen):
    def connect():
        if process.poll() is not None:
            raise ValueError(f"QEMU exited with status {process.returncode}")
        try:
            return socket.create_connection(("127.0.0.1", port), timeout=3)
        except ConnectionRefusedError:
            return None

    return wait_for(connect, 15, "QMP socket")


def qmp_call(stream, command: str, **arguments):
    request = {"execute": command, "id": command}
    if arguments:
        request["arguments"] = arguments
    stream.write(json.dumps(request).encode("ascii") + b"\n")
    stream.flush()
    while line := stream.readline():
        reply = json.loads(line)
        if reply.get("id") == command:
            if "error" in reply:
                raise ValueError(f"QMP {command} failed: {reply['error']}")
            return reply["return"]
    raise ValueError("QMP connection closed")


def pinned_host_key(port: int, fingerprint: str, work: Path) -> None:
    def observe_key():
        # Use an unauthenticated exchange and verify the observed key before using any client identity.
        result = subprocess.run(
            ["ssh", "-F", "empty-ssh-config", "-o", "KexAlgorithms=ecdh-sha2-nistp256",
             "-o", "HostKeyAlgorithms=ecdsa-sha2-nistp256", "-o", "ConnectTimeout=5",
             "-o", "BatchMode=yes", "-o", "PubkeyAuthentication=no", "-o", "PasswordAuthentication=no",
             "-o", "KbdInteractiveAuthentication=no", "-o", "IdentityFile=none", "-o", "HashKnownHosts=no",
             "-o", "StrictHostKeyChecking=accept-new", "-o", "UserKnownHostsFile=observed_hosts",
             "-o", "GlobalKnownHostsFile=none", "-p", str(port), "root@127.0.0.1", "true"],
            cwd=work, text=True, capture_output=True, timeout=10,
        )
        candidate = work / "observed_hosts"
        if result.returncode == 0:
            raise ValueError("Dropbear accepted a connection without authentication")
        if not candidate.is_file():
            return None
        if result.returncode != 255 or "Permission denied (publickey)" not in result.stderr:
            raise ValueError(f"unauthenticated SSH did not fail with key-only authentication: {result.stderr}")
        return candidate.read_text(encoding="ascii").strip()

    entry = wait_for(observe_key, 15, "Dropbear host key")
    host, kind, encoded = entry.split()
    if host != f"[127.0.0.1]:{port}" or kind != "ecdsa-sha2-nistp256":
        raise ValueError("unexpected SSH host key")
    expected = base64.b64encode(hashlib.sha256(base64.b64decode(encoded, validate=True)).digest()).decode().rstrip("=")
    if fingerprint != f"SHA256:{expected}":
        raise ValueError("SSH host key does not match boot serial")
    (work / "known_hosts").write_text(entry + "\n", encoding="ascii", newline="\n")


def assert_guest(work: Path, port: int, qmp, share: bool, check_egress: bool) -> None:
    ssh_options = [
        "-F", "empty-ssh-config", "-i", "client", "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes",
        "-o", "StrictHostKeyChecking=yes", "-o", "UserKnownHostsFile=known_hosts",
        "-o", "GlobalKnownHostsFile=none", "-o", "ConnectTimeout=5", "-o", "KexAlgorithms=ecdh-sha2-nistp256",
    ]

    def ssh(command: str, check=True, timeout=30):
        return subprocess.run(
            ["ssh", *ssh_options, "-p", str(port), "root@127.0.0.1", command], cwd=work,
            stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout, check=check,
        )

    offline = ('test -z "$(ip -4 route show default)" && test -z "$(ip -6 route show default)" '
               '&& ! ip -6 addr show scope global | grep -q fd42:4e6f:656d:6100: '
               '&& test ! -s /etc/resolv.conf')
    ssh(offline + " && "
        "test \"$(ss -H -ltn 'sport = :22' | awk '{print $4}')\" = 10.0.2.15:22")
    (work / "from-host.txt").write_text("noema-smoke\n", encoding="ascii", newline="\n")
    if share:
        shutil.copyfile(work / "from-host.txt", work / "shared" / "from-host.txt")
        ssh("test \"$(cat /workspace/from-host.txt)\" = 'noema-smoke' && printf '%s\\n' guest > /workspace/back.txt")
        if (work / "shared" / "back.txt").read_bytes() != b"guest\n":
            raise ValueError("9p did not expose the guest workspace write to the host")
    else:
        ssh("test -d /workspace && ! mountpoint -q /workspace && grep -qw 9p /proc/filesystems")

    (work / "guest-smoke.sh").write_text(r"""set -eux
cd /workspace
test "$(uname -m)" = aarch64
for tool in bash git curl jq sqlite3 python3 gcc make rg pdfinfo; do command -v "$tool" >/dev/null; done
python3 -m virtualenv --quiet --no-download --no-periodic-update /tmp/noema-smoke-venv
/tmp/noema-smoke-venv/bin/python -m pip --version >/dev/null
python3 - <<'PY'
import matplotlib
matplotlib.use('Agg')
from matplotlib import pyplot as plt
import openpyxl
from PIL import Image
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Thread
import subprocess
class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/plain")
        self.end_headers()
        self.wfile.write(b"preview")
with HTTPServer(("127.0.0.1", 0), Fixture) as preview:
    thread = Thread(target=preview.serve_forever, daemon=True)
    thread.start()
    helper = ["/usr/bin/python3", "-I", "/usr/libexec/noema-preview.py"]
    port = str(preview.server_address[1])
    assert subprocess.check_output(helper + ["probe", port]) == b"NOEMA_HTTP_PREVIEW_1\n"
    assert subprocess.check_output(helper + ["read", port], input=b"GET /\n") == b"text/plain 7\npreview"
    assert subprocess.run(helper + ["read", port], input=b"CONNECT /other\n").returncode != 0
    preview.shutdown()
    thread.join()
Image.new('RGB', (8, 8), 'blue').save('smoke.png')
assert Image.open('smoke.png').size == (8, 8)
book = openpyxl.Workbook()
book.active['A1'] = '=2+2'
book.save('smoke.xlsx')
assert openpyxl.load_workbook('smoke.xlsx').active['A1'].value == '=2+2'
plt.plot([1, 2], [3, 4])
plt.savefig('smoke.pdf')
PY
pdfinfo smoke.pdf | grep -Eq '^Pages:[[:space:]]+1$'
printf 'int main(void) { return 0; }\n' > /tmp/noema-test.c
gcc /tmp/noema-test.c -o /tmp/noema-test
/tmp/noema-test
printf 'NOEMA_TOOLS_OK\n'
""", encoding="utf-8", newline="\n")
    # Exercise SFTP even with 9p enabled so fallback availability stays independently verified.
    batch = ("put from-host.txt /workspace/from-sftp.txt\nget /workspace/from-sftp.txt back-sftp.txt\n"
             "put guest-smoke.sh /workspace/guest-smoke.sh\n")
    subprocess.run(
        ["sftp", *ssh_options, "-P", str(port), "-b", "-", "root@127.0.0.1"],
        cwd=work, input=batch, text=True, timeout=30, check=True,
    )
    if (work / "back-sftp.txt").read_bytes() != (work / "from-host.txt").read_bytes():
        raise ValueError("SFTP round trip changed the workspace bytes")
    print("Verified pinned SSH and SFTP workspace round trip", flush=True)

    if check_egress:
        ssh("printf '%s\\n' 'nameserver 10.0.3.3' 'nameserver fd42:4e6f:656d:6100::3' > /run/noema-lease-resolv")
        qmp_call(qmp, "set_link", name="noema-network", up=True)
        wait_for(lambda: ssh("ip -4 route show default | grep -q '^default via 10.0.3.2 '"
                             " && grep -qx 'nameserver 10.0.3.3' /etc/resolv.conf",
                             check=False).returncode == 0, 30, "guest DHCP lease")
        wait_for(lambda: ssh("ip -6 route show default | grep -q '^default' "
                             "&& ip -6 addr show scope global | grep -q fd42:4e6f:656d:6100: "
                             "&& grep -qx 'nameserver fd42:4e6f:656d:6100::3' /etc/resolv.conf",
                             check=False).returncode == 0, 30, "IPv6 route, address and resolver")
        # Exercise the guest IPv6 data plane even on IPv4-only CI hosts. The slirp
        # virtual resolver forwards the query over the host's available upstream.
        probe = Path(__file__).with_name("ipv6_dns_probe.py").read_text(encoding="ascii")
        ssh("python3 - <<'PY'\n" + probe + "\nPY")
        ssh("set -e; curl --fail --silent --show-error --max-time 20 "
            "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/"
            "alpine-minirootfs-3.24.4-aarch64.tar.gz.sha256 -o /tmp/minirootfs.sha256; "
            "grep -q alpine-minirootfs /tmp/minirootfs.sha256")
        qmp_call(qmp, "set_link", name="noema-network", up=False)
        wait_for(lambda: ssh(offline, check=False).returncode == 0, 20, "route, IPv6 address and resolver removal")
        print("Verified IPv6 DNS, DHCP and HTTPS on the approved link, then offline state", flush=True)

    result = ssh("sh /workspace/guest-smoke.sh", timeout=180)
    if result.stdout.strip() != b"NOEMA_TOOLS_OK":
        raise ValueError(f"guest tool test did not finish: {result.stdout} {result.stderr}")
    print("Verified guest venv, image, workbook, PDF and C executable", flush=True)
    # Exercise the actual external-SSH cleanup on Linux. A temporary HOME contains
    # both the private run and an unrelated file reached by a symlink inside it.
    cleanup = (Path(__file__).resolve().parents[2] /
               "app/src/full/resources/dev/noema/app/retire-ssh-workspace.sh").read_text()
    ssh(r"""set -eu
home=$(mktemp -d)
HOME="$home/test home"
export HOME
workspace=w-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
run=run-bbbbbbbbbbbbbbbb
scope="$HOME/.noema-workspace/$workspace"
mkdir -p "$scope/$run" "$scope/another-run"
touch "$HOME/keep" "$scope/another-run/keep"
ln -s "$HOME" "$scope/$run/outside"
touch "$scope/$run/name*?"
i=0
while [ "$i" -lt 1026 ]; do touch "$scope/$run/f$i"; i=$((i+1)); done
set -- "$scope" "$workspace" "$run"
(""" + cleanup + r""")
test ! -e "$scope/$run" && test -f "$HOME/keep" && test -f "$scope/another-run/keep"
set -- "$HOME" "$workspace" "$run"
if (""" + cleanup + r"""); then exit 1; fi
test -f "$HOME/keep"
""", timeout=90)
    print("Verified external workspace cleanup with oversized listings, special names and symlinks", flush=True)
    # Exercise the app's actual guest fences, including a prior release mirror and an
    # invalid, oversized tree which cannot be enumerated with the bounded SFTP parser.
    if share:
        ssh("mkdir -p /mnt/noema-exchange && mount -o move /workspace /mnt/noema-exchange")
    lease = (Path(__file__).resolve().parents[2] / "toolpack-linux/src/main/resources/dev/noema/linux/workspace-lease.sh").read_text()
    ssh("mkdir -p /workspace/w-old && touch /workspace/w-old/secret")
    ssh("set -- prepare\n" + lease)
    ssh("test ! -e /workspace/w-old && mkdir /workspace/w-current && "
        "cd /workspace/w-current && ln -s /etc/passwd link && touch 'invalid:name' && "
        "i=0; while [ $i -lt 1025 ]; do touch f$i; i=$((i+1)); done")
    ssh("cp /workspace/w-current/invalid:name /root/lease-private && test -f /root/lease-private && sync")
    qmp_call(qmp, "stop")
    if qmp_call(qmp, "query-status").get("status") != "paused":
        raise ValueError("guest did not enter standby")
    qmp_call(qmp, "cont")
    if qmp_call(qmp, "query-status").get("status") != "running":
        raise ValueError("guest did not resume before shutdown")
    ssh("set -- reset\n" + lease)
    ssh("test ! -e /workspace/w-current && test -f /etc/passwd && "
        "umount /workspace && test ! -e /workspace/w-old && test ! -e /workspace/w-current")
    ssh("sync && poweroff", check=False)


def smoke(work: Path, qemu: str, qemu_img: str, share: bool, check_egress: bool, timeout: int) -> None:
    subprocess.run([qemu_img, "check", "-f", "qcow2", "alpine-base.qcow2"], cwd=work, check=True)
    subprocess.run([qemu_img, "create", "-f", "qcow2", "-F", "qcow2", "-b", "alpine-base.qcow2", "overlay.qcow2"], cwd=work, check=True)
    installed_digest = sha256(work / "overlay.qcow2")
    writable = "overlay.qcow2"
    if not share:
        writable = "lease.qcow2"
        subprocess.run([qemu_img, "create", "-f", "qcow2", "-F", "qcow2", "-b", "overlay.qcow2", writable], cwd=work, check=True)
    subprocess.run(["ssh-keygen", "-q", "-t", "ecdsa", "-b", "256", "-N", "", "-f", "client"], cwd=work, check=True)
    key = (work / "client.pub").read_text(encoding="ascii").split()
    seed = f"NOEMA-SSH-PUBKEY-v1\n{key[0]} {key[1]}\n".encode("ascii").ljust(4096, b"\0")
    (work / "seed.raw").write_bytes(seed)
    (work / "empty-ssh-config").touch()
    (work / "shared").mkdir()
    ssh_port, qmp_port = reserve_ports()
    command = [
        qemu, "-machine", "virt", "-cpu", "max", "-accel", "tcg,thread=multi", "-smp", "2", "-m", "1024",
        "-no-user-config", "-nodefaults", "-display", "none", "-monitor", "none", "-serial", "stdio", "-no-reboot", "-S",
        "-qmp", f"tcp:127.0.0.1:{qmp_port},server=on,wait=off",
        "-kernel", "vmlinuz-virt", "-initrd", "initramfs-virt",
        "-append", "root=/dev/vda rootfstype=ext4 rw console=ttyAMA0",
        "-drive", f"if=none,id=disk0,format=qcow2,file={writable}", "-device", "virtio-blk-pci,drive=disk0",
        "-drive", "if=none,id=seed0,format=raw,file=seed.raw,readonly=on", "-device", "virtio-blk-pci,drive=seed0",
        "-netdev", f"user,id=net0,restrict=on,ipv6=off,hostfwd=tcp:127.0.0.1:{ssh_port}-10.0.2.15:22",
        "-device", f"virtio-net-pci,netdev=net0,id=noema-host,mac={HOST_MAC},romfile=",
        "-netdev", "user,id=net1,net=10.0.3.0/24,ipv6=on,ipv6-prefix=fd42:4e6f:656d:6100::,ipv6-prefixlen=64,ipv6-dns=fd42:4e6f:656d:6100::3,dhcpstart=10.0.3.15",
        "-device", f"virtio-net-pci,netdev=net1,id=noema-network,mac={EGRESS_MAC},romfile=",
    ]
    if share:
        command += ["-virtfs", "local,path=shared,security_model=mapped-xattr,mount_tag=workspace,multidevs=forbid"]
    serial = work / "serial.log"
    with serial.open("wb") as log:
        process = subprocess.Popen(command, cwd=work, stdout=log, stderr=subprocess.STDOUT)
        try:
            with connect_qmp(qmp_port, process) as qmp_socket, qmp_socket.makefile("rwb") as qmp:
                if "QMP" not in json.loads(qmp.readline()):
                    raise ValueError("missing QMP greeting")
                qmp_call(qmp, "qmp_capabilities")
                if qmp_call(qmp, "query-status")["running"]:
                    raise ValueError("guest started before its network policy was set")
                if not share and os.name == "posix":
                    (work / writable).unlink()
                qmp_call(qmp, "set_link", name="noema-network", up=False)
                qmp_call(qmp, "cont")

                def ready():
                    if process.poll() is not None:
                        raise ValueError(f"guest exited before ready ({process.returncode})")
                    snapshot = serial.read_bytes()
                    return snapshot.decode("utf-8", errors="replace") if b"NOEMA_GUEST_READY=1" in snapshot else None

                boot_log = wait_for(ready, timeout, "guest readiness on serial")
                if ("NOEMA_WORKSPACE_9P=1" in boot_log.splitlines()) != share:
                    raise ValueError("workspace mount differs from host export configuration")
                pattern = re.compile(r"NOEMA_SSH_HOST_KEY_SHA256=(SHA256:[A-Za-z0-9+/]{43})")
                matches = [match[1] for line in boot_log.splitlines() if (match := pattern.fullmatch(line))]
                if len(matches) != 1:
                    raise ValueError("expected exactly one trusted host key fingerprint on serial")
                pinned_host_key(ssh_port, matches[0], work)
                assert_guest(work, ssh_port, qmp, share, check_egress)
                if process.wait(timeout=30) != 0:
                    raise ValueError("guest poweroff failed")
        except Exception:
            print("\n".join(serial.read_text(encoding="utf-8", errors="replace").splitlines()[-100:]), flush=True)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=10)
    if not share and installed_digest != sha256(work / "overlay.qcow2"):
        raise ValueError("workspace guest modified the persistent system disk")
    print(f"Guest smoke passed with {'9p and SFTP' if share else 'SFTP fallback'}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--qemu", default=shutil.which("qemu-system-aarch64"))
    parser.add_argument("--qemu-img", default=shutil.which("qemu-img"))
    parser.add_argument("--workspace", choices=("9p", "sftp"))
    parser.add_argument("--verify-only", action="store_true", help="Verify archive checksums and manifest without booting")
    parser.add_argument("--check-egress", action="store_true")
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args()
    if not args.verify_only and not (args.qemu and args.qemu_img and args.workspace):
        parser.error("qemu-system-aarch64, qemu-img and --workspace are required to boot the archive")
    with tempfile.TemporaryDirectory(prefix="noema-alpine-smoke-") as directory:
        work = Path(directory)
        unpack_release(args.directory, work)
        if args.verify_only:
            print(f"Verified Alpine archive and manifest in {args.directory}")
            return
        smoke(work, str(Path(args.qemu).resolve()), str(Path(args.qemu_img).resolve()),
              args.workspace == "9p", args.check_egress, args.timeout)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as exc:
        raise SystemExit(f"Guest smoke command failed ({exc.returncode}): {exc.stderr or exc.stdout or exc.cmd}") from exc
    except subprocess.TimeoutExpired as exc:
        raise SystemExit(f"Guest smoke command timed out: {exc}. Guest output: {exc.stderr or exc.stdout or ''}") from exc
    except (OSError, ValueError, KeyError, tarfile.TarError) as exc:
        raise SystemExit(f"Guest smoke failed: {exc}") from exc
