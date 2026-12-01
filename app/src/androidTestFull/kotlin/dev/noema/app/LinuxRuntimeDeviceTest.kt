package dev.noema.app

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LinuxRuntimeDeviceTest {
    @Test fun arm64EngineExecutesFromExtractedNativeLibraryDirectory() {
        assertTrue("Use an arm64 Android acceptance device", "arm64-v8a" in Build.SUPPORTED_ABIS)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        for (name in listOf("libqemu-system-aarch64.so", "libqemu-img.so")) {
            val binary = nativeDir.resolve(name)
            assertTrue("Missing extracted executable $name", binary.canExecute())
            val process = ProcessBuilder(binary.path, "--version").redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = nativeDir.path
            }.start()
            try {
                assertTrue("$name did not exit", process.waitFor(20, TimeUnit.SECONDS))
                val output = process.inputStream.bufferedReader().use { it.readText() }
                assertEquals(output, 0, process.exitValue())
                assertTrue(output, output.contains("version", ignoreCase = true))
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
