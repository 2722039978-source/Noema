package dev.noema.linux

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuCommandBuilderTest {
    @Test
    fun `launch uses paused isolated TCG and explicit block formats`() {
        val arguments = buildCommand()
        assertEquals("/app/lib/libqemu-system-aarch64.so", arguments.first())
        assertTrue("-S" in arguments)
        assertEquals("virt,accel=tcg", arguments.valueAfter("-machine"))
        assertEquals("none", arguments.valueAfter("-monitor"))
        assertEquals("unix:/app/vm/run/qmp.sock,server=on,wait=off", arguments.valueAfter("-qmp"))
        val netdevs = arguments.valuesAfter("-netdev")
        assertEquals("user,id=net0,restrict=on,ipv6=off,hostfwd=tcp:127.0.0.1:0-10.0.2.15:22", netdevs[0])
        assertEquals("user,id=net1,net=10.0.3.0/24,ipv6=off", netdevs[1])
        val drives = arguments.valuesAfter("-blockdev").map { Json.parseToJsonElement(it).jsonObject }
        val base = drives.single { it["node-name"]?.jsonPrimitive?.content == "base" }
        val seed = drives.single { it["node-name"]?.jsonPrimitive?.content == "seed" }
        assertEquals("null", base.getValue("backing").toString())
        assertEquals("true", base.getValue("read-only").jsonPrimitive.content)
        assertEquals("raw", seed.getValue("driver").jsonPrimitive.content)
        assertEquals("true", seed.getValue("read-only").jsonPrimitive.content)
    }

    @Test
    fun `workspace is the only host share and can be disabled`() {
        val share = buildCommand().valueAfter("-virtfs")
        assertEquals("local,path=/app/vm/exchange,, isolated,security_model=mapped-xattr,mount_tag=workspace,multidevs=forbid", share)
        assertFalse("-virtfs" in buildCommand(workspace = null))
    }

    private fun buildCommand(
        workspace: File? = File("/app/vm/exchange, isolated"),
    ): List<String> = QemuCommandBuilder(File("/app/lib/libqemu-system-aarch64.so"), null).build(
        paths = QemuLaunchPaths(
            kernel = File("/app/vm/image/vmlinuz-virt"),
            initramfs = File("/app/vm/image/initramfs-virt"),
            baseDisk = File("/app/vm/image/alpine-base.qcow2"),
            overlay = File("/app/vm/image/overlay.qcow2"),
            publicKeySeed = File("/app/vm/run/ssh-seed.raw"),
            monitorSocket = File("/app/vm/run/qmp.sock"),
            exchangeDirectory = workspace,
        ),
        settings = QemuVmSettings(),
    ).map { it.replace('\\', '/') }

    private fun List<String>.valueAfter(option: String) = valuesAfter(option).single()

    private fun List<String>.valuesAfter(option: String): List<String> =
        zipWithNext().filter { (flag, _) -> flag == option }.map { (_, value) -> value }
}
