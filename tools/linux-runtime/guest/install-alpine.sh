#!/bin/sh
set -eu

export PATH=/usr/sbin:/usr/bin:/sbin:/bin
trap 'status=$?; if [ "$status" -ne 0 ]; then echo "NOEMA_BUILD_FAILED=$status"; fi; sync; poweroff -f' EXIT

mount -t devtmpfs devtmpfs /dev
mount -t proc proc /proc
mount -t sysfs sysfs /sys
modprobe -a virtio_blk virtio_net ext4 af_packet
ip link set lo up
ip link set eth0 up
udhcpc -n -q -t 8 -i eth0

cat /noema/repositories > /etc/apk/repositories
apk add --no-cache --no-progress e2fsprogs
mkfs.ext4 -q -F -L noema-alpine /dev/vda
mkdir -p /target
mount -t ext4 /dev/vda /target
tar -xzf /noema/minirootfs.tar.gz -C /target
mount -o bind /dev /target/dev
mount -t proc proc /target/proc
mount -t sysfs sysfs /target/sys
mount -t tmpfs tmpfs /target/run
cp /etc/resolv.conf /target/etc/resolv.conf
cp /noema/repositories /target/etc/apk/repositories
cp /noema/linux-virt.apk /target/tmp/noema-linux-virt.apk

chroot /target apk verify /tmp/noema-linux-virt.apk
chroot /target apk add --no-cache --no-progress \
    /tmp/noema-linux-virt.apk alpine-base mkinitfs linux-firmware-none \
    dropbear openssh-sftp-server acpid acpid-openrc iproute2 iproute2-ss e2fsprogs \
    bash coreutils git curl jq sqlite python3 py3-pip py3-virtualenv py3-pillow \
    py3-openpyxl py3-matplotlib font-dejavu gcc musl-dev make ripgrep poppler-utils

rm /target/tmp/noema-linux-virt.apk
mkdir -p /target/workspace /target/usr/libexec /target/etc/dropbear
cp /noema/noema-guest /target/etc/init.d/noema-guest
cp /noema/noema-net /target/usr/libexec/noema-net
cp /noema/noema-dhcp /target/usr/libexec/noema-dhcp
cp /noema/noema-preview.py /target/usr/libexec/noema-preview.py
cp /noema/noema-authorized-key.py /target/usr/libexec/noema-authorized-key.py
chmod 0755 /target/etc/init.d/noema-guest /target/usr/libexec/noema-*
chmod 0700 /target/etc/dropbear
chmod 0755 /target/workspace
cat > /target/etc/inittab <<'EOF'
::sysinit:/sbin/openrc sysinit
::sysinit:/sbin/openrc boot
::wait:/sbin/openrc default
::shutdown:/sbin/openrc shutdown
::shutdown:/bin/umount -a -r
::ctrlaltdel:/sbin/reboot
EOF
cat > /target/etc/fstab <<'EOF'
/dev/vda / ext4 defaults 0 1
EOF
echo noema > /target/etc/hostname
cat > /target/etc/hosts <<'EOF'
127.0.0.1 localhost
127.0.1.1 noema
::1 localhost
EOF
: > /target/etc/resolv.conf
for service in devfs dmesg mdev; do
    chroot /target rc-update add "$service" sysinit
done
for service in modules sysctl hostname bootmisc localmount; do
    chroot /target rc-update add "$service" boot
done
chroot /target rc-update add noema-guest default
chroot /target rc-update add acpid default

chroot /target mkinitfs -F 'base virtio ext4' -C gzip -o /boot/initramfs-virt "$(uname -r)"
test -s /target/boot/initramfs-virt
test -x /target/usr/lib/ssh/sftp-server
test ! -e /target/etc/dropbear/noema_ecdsa_host_key
test ! -e /target/root/.ssh/authorized_keys

tar -C /target -cf /noema/transfer.tar boot/initramfs-virt lib/apk/db/installed
dd if=/noema/transfer.tar of=/dev/vdb bs=1M
umount /target/run /target/sys /target/proc /target/dev
sync
umount /target
echo NOEMA_BUILD_OK=1
