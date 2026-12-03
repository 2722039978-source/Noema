set -eu
test "$(readlink -f /workspace)" = /workspace
# Nested mounts are not part of this snapshot. Never recursively delete through them.
if grep -q ' /workspace/' /proc/self/mountinfo; then exit 1; fi
if [ "$1" = reset ]; then
    grep -q '^noema-workspace /workspace tmpfs ' /proc/mounts
    umount /workspace
fi
if grep -q ' /workspace ' /proc/self/mountinfo; then exit 1; fi
# Pre-release builds kept w-* mirrors in the writable disk.
find /workspace -mindepth 1 -maxdepth 1 -name 'w-*' -exec rm -rf -- {} +
test -z "$(find /workspace -mindepth 1 -maxdepth 1 -name 'w-*' -print -quit)"
if grep -q '^workspace /mnt/noema-exchange 9p ' /proc/mounts; then
    test "$(readlink -f /mnt/noema-exchange)" = /mnt/noema-exchange
    if grep -q ' /mnt/noema-exchange/' /proc/self/mountinfo; then exit 1; fi
    find /mnt/noema-exchange -mindepth 1 -maxdepth 1 -exec rm -rf -- {} +
    test -z "$(find /mnt/noema-exchange -mindepth 1 -maxdepth 1 -print -quit)"
fi
mount -t tmpfs -o size=96m,mode=0700,nodev,nosuid noema-workspace /workspace
grep -q '^noema-workspace /workspace tmpfs ' /proc/mounts
test -z "$(find /workspace -mindepth 1 -maxdepth 1 -print -quit)"
