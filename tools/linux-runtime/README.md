# Noema Linux 运行时构建

## Android QEMU

在仓库根目录用 Python 3.11 或更高版本运行。

```powershell
python -B tools/linux-runtime/fetch-termux-qemu.py
```

脚本从 Termux 官方仓库下载 `termux-qemu.lock.json` 中的精确版本，逐包核对大小和 SHA-256。锁文件记录了已验证的 `InRelease` 签名公钥指纹、软件包索引散列及对应构建配方。Termux 软件包滚动更新，旧版本从源站移除时，可以使用曾下载并通过同一散列校验的缓存。[Termux 软件包与构建配方](https://github.com/termux/termux-packages)

脚本从两个入口沿 `DT_NEEDED` 逐级核验 AArch64 ELF、Android ABI 注记与每个 `PT_LOAD` 的 16 KiB 对齐。输出到 `toolpack-linux/src/main/jniLibs/arm64-v8a`，生成的 `SHA256SUMS.txt` 供 Gradle 校验。版本化 SONAME 改成等长的 `lib*.so` 名称，引用它的动态表和符号版本记录随之调整。`libslirp.so` 从 QEMU 私有工作目录读取 `resolv.conf`，其中的地址来自 Android 活跃网络的 `LinkProperties`。许可文本、原始与重写后的 ELF 散列及源码链接进入 `toolpack-linux/src/main/assets/noema-linux`。

两张 virtio 网卡都用 `romfile=`，AArch64 `virt` 机器用 `-nodefaults` 直接引导内核。该启动路径不需要将 QEMU 的 UEFI 固件或其他机型 ROM 装入 APK。原生运行仍需在 Android 设备上验收。[Android 16 KiB 页兼容要求](https://developer.android.com/guide/practices/page-sizes)

```powershell
.\gradlew.bat -Pnoema.linux.requireBinaries=true :app:verifyFlavorIsolation :app:verifyReleaseFlavorIsolation :app:lintFullDebug :app:lintPlayDebug
python -B tools/linux-runtime/fetch-termux-qemu.py --verify-apk app/build/outputs/apk/full/debug/app-full-debug.apk
```

## Alpine aarch64

构建工具需要宿主的 `qemu-system-aarch64`、`qemu-img` 和 Python 3.11 或更高版本。Linux 或 Windows 均可运行构建器。Windows 可通过 `--qemu` 和 `--qemu-img` 指定现有程序的完整路径。[QEMU 下载](https://www.qemu.org/download/)

```bash
bash tools/linux-runtime/build-alpine-image.sh
python -B tools/linux-runtime/smoke-alpine.py build/linux-runtime --workspace 9p --check-egress
python -B tools/linux-runtime/smoke-alpine.py build/linux-runtime --workspace sftp
```

构建器核对 `alpine.lock.json` 中官方 minirootfs 与 `linux-virt` APK 的 SHA-256，在一次性 aarch64 VM 中把系统安装到 4 GiB 虚拟容量的 ext4 QCOW2 磁盘。构建客体验证 Alpine APK 签名并从固定发行分支安装软件包。构建输出记录每个已安装包的版本、许可证与 aports 提交。其他 Alpine 包在该发行分支内解析，输出归档的散列每次构建均以实际产物为准。[Alpine aarch64 发行文件](https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/)

`build/linux-runtime` 中的 `noema-alpine-aarch64.tar.gz` 是平铺 USTAR gzip 归档，包含 `alpine-base.qcow2`、`vmlinuz-virt`、`initramfs-virt` 与 `manifest.json`。`vmlinuz-virt` 是从同一已锁定 APK 的 EFI zboot 解出的 AArch64 Linux Image。旁边的 `.tar.gz.sha256` 是整个归档的校验值，`noema-alpine-aarch64.provenance.json` 记录构建输入和镜像内包清单。

运行时把 QCOW2 overlay 作为 `/dev/vda`，把 4096 字节的只读 SSH 公钥种子作为 `/dev/vdb`。Dropbear 只监听主机回环转发对应的 `10.0.2.15:22`。每个 overlay 持有自己的主机密钥，PIN 使用客体串口发出的 SHA-256 指纹。9p 设备标签为 `workspace`。无 9p 设备时，SSH 客户端可通过 SFTP 读写客体自己的 `/workspace`。外网网卡由 QMP 单独控制，默认断链，接通后才请求 `10.0.3.0/24` 的 DHCP 租约。

Windows 可直接用 `python -B tools/linux-runtime/build-alpine.py`。QEMU 如未编译 `fsdev`，可运行 `--workspace sftp --check-egress` 测试。GitHub workflow 核对 Full APK 内的本机代码。目标 Git 标签与应用配置的镜像发布标签相同时，工作流在 Linux 宿主运行 9p 与 SFTP 检查，并将三份发行文件保存为 `noema-alpine-aarch64` artifact。同名 Release 已存在时，工作流校验标签提交和现有文件散列。文件齐全时还会校验归档 manifest 和构建来源。沿用旧镜像的应用标签仅运行 APK 门禁。手动在分支上启动且不指定标签时，可构建和验证 Alpine artifact。

工作流在 Ubuntu runner 上安装并校验 Google Android 命令行工具，使用 SDK Platform 36、Build Tools 36.0.0 和 JDK 21。手动指定 `release_tag` 时，Alpine 使用该标签的源码，APK 门禁使用启动工作流的 Git 提交。`v*` 标签推送触发时，两项检查均使用该标签的提交。 [Android 命令行工具](https://developer.android.com/studio#command-line-tools-only)

```powershell
gh workflow run build-linux-runtime.yml --repo 2722039978-source/Noema --ref main -f release_tag=v0.1.6
```

新镜像安装 /usr/libexec/noema-preview.py。可见的人工终端可逐次开启指定来宾回环端口的只读 HTTP 预览。Dropbear 继续以 -j -k 禁用 SSH 转发。镜像中的助手支持 probe 能力检查和有界 read，不启动常驻服务。
