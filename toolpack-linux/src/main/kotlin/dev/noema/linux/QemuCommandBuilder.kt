package dev.noema.linux

import java.io.File
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class QemuVmSettings(val memoryMiB: Int = 1024, val cores: Int = 2) {
    init {
        require(memoryMiB in 512..4096) { "Linux guest memory must be between 512 and 4096 MiB" }
        require(cores in 1..4) { "Linux guest must use between one and four CPU cores" }
    }
}

internal data class QemuLaunchPaths(
    val kernel: File,
    val initramfs: File,
    val baseDisk: File,
    val overlay: File,
    val publicKeySeed: File,
    val monitorSocket: File,
    val exchangeDirectory: File?,
    val installedBacking: File? = null,
)

internal class QemuCommandBuilder(private val executable: File, private val dataDirectory: File?) {
    fun build(paths: QemuLaunchPaths, settings: QemuVmSettings): List<String> = buildList {
        require(paths.monitorSocket.path.toByteArray(Charsets.UTF_8).size < 108) { "QMP socket path is too long" }
        add(executable.path)
        dataDirectory?.let { addAll(listOf("-L", it.path)) }
        require(paths.installedBacking == null || paths.exchangeDirectory == null)
        addAll(listOf(
            "-no-user-config", "-nodefaults", "-S", "-no-reboot",
            "-machine", "virt,accel=tcg", "-cpu", "max",
            "-m", settings.memoryMiB.toString(), "-smp", settings.cores.toString(),
            "-monitor", "none", "-display", "none",
            "-chardev", "stdio,id=console,mux=off,signal=off", "-serial", "chardev:console",
            "-qmp", "unix:${qemuOption(paths.monitorSocket)},server=on,wait=off",
            "-kernel", paths.kernel.path, "-initrd", paths.initramfs.path,
            "-append", "root=/dev/vda rootfstype=ext4 rw console=ttyAMA0",
            "-blockdev", diskNode("base", "qcow2", paths.baseDisk, true),
        ))
        paths.installedBacking?.let { addAll(listOf("-blockdev", diskNode("installed", "qcow2", it, true, "base"))) }
        addAll(listOf(
            "-blockdev", diskNode(OVERLAY_NODE, "qcow2", paths.overlay, false, if (paths.installedBacking == null) "base" else "installed"),
            "-device", "virtio-blk-pci,id=disk0,drive=$OVERLAY_NODE",
            "-blockdev", diskNode("seed", "raw", paths.publicKeySeed, true),
            "-device", "virtio-blk-pci,id=seed0,drive=seed",
            "-netdev", "user,id=net0,restrict=on,ipv6=off,hostfwd=tcp:127.0.0.1:0-10.0.2.15:22",
            "-device", "virtio-net-pci,id=noema-host,netdev=net0,mac=52:54:00:12:34:50,romfile=",
            "-netdev", "user,id=$NETWORK_NETDEV,net=10.0.3.0/24,ipv6=on,ipv6-prefix=fd42:4e6f:656d:6100::,ipv6-prefixlen=64,ipv6-dns=fd42:4e6f:656d:6100::3",
            "-device", "virtio-net-pci,id=noema-network,netdev=$NETWORK_NETDEV,mac=52:54:00:12:34:51,romfile=",
        ))
        paths.exchangeDirectory?.let {
            addAll(listOf("-virtfs", "local,path=${qemuOption(it)},security_model=mapped-xattr,mount_tag=workspace,multidevs=forbid"))
        }
    }

    private fun diskNode(name: String, format: String, file: File, readOnly: Boolean, backing: String? = null) =
        buildJsonObject {
            put("driver", format)
            put("node-name", name)
            put("read-only", readOnly)
            put("file", buildJsonObject {
                put("driver", "file")
                put("filename", file.path)
                put("read-only", readOnly)
            })
            if (format == "qcow2") {
                if (backing == null) put("backing", JsonNull) else put("backing", backing)
            }
        }.toString()

    private fun qemuOption(file: File): String = file.path.replace(",", ",,")

    companion object {
        const val NETWORK_NETDEV = "net1"
        const val OVERLAY_NODE = "overlay"
    }
}
