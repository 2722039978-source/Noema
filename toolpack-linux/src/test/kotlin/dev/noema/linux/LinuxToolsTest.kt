package dev.noema.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxToolsTest {
    @Test fun shellAndPythonQuoteEveryLiteral() {
        assertEquals("'a'\"'\"'b'", linuxQuote("a'b"))
        val request = LinuxPythonArgs("print('hello')", listOf("a' b", "\$(literal)"))
        val command = request.command("./script.py")
        assertTrue(command.endsWith(" './script.py' 'a'\"'\"' b' '\$(literal)'"))
        assertFalse(command.contains(request.code))
    }

    @Test fun pythonLimitCountsUtf8Bytes() {
        val code = "界".repeat(10_922) + "xy"
        assertEquals(32_768, code.encodeToByteArray().size)
        assertEquals(code, LinuxPythonArgs(code).code)
        assertThrows(IllegalArgumentException::class.java) { LinuxPythonArgs(code + "z") }
    }

    @Test fun packageActionsBoundApprovalAndRejectFlagsAndSources() {
        val list = LinuxPackagesArgs("list")
        assertFalse(list.network)
        assertTrue(list.command().contains("dpkg-query"))
        val install = LinuxPackagesArgs("install", "pip", listOf("openpyxl", "pillow"))
        assertTrue(install.network)
        assertTrue(install.command().endsWith("'openpyxl' 'pillow'"))
        for (invalid in listOf("--root", "https://example.com/a", "a;pwd", "../local.whl", "a==")) {
            assertThrows(IllegalArgumentException::class.java) { LinuxPackagesArgs("install", "apk", listOf(invalid)) }
        }
    }

    @Test fun versionedPackagesAndRequirementsRemainBoundedAndLiteral() {
        assertTrue(LinuxPackagesArgs("install", "apk", listOf("a==1")).command().contains("'a=1'"))
        assertTrue(LinuxPackagesArgs("update", "pip", listOf("data[csv,json]>=2.0")).command().contains("'data[csv,json]>=2.0'"))
        val req = LinuxPackagesArgs("install", "pip", requirementsFile = "deps/requirements.txt", requirementsSha256 = "1".repeat(64))
        assertEquals(listOf("a[x]==1.0", "b>=2"), req.readRequirements("# header\na[x]==1.0 # pin\nb>=2".encodeToByteArray()))
        for (invalid in listOf("-r other.txt", "-i https://example.org", "pkg @ https://example.org", "../local.whl", "a;rm")) {
            assertThrows(IllegalArgumentException::class.java) { req.readRequirements(invalid.encodeToByteArray()) }
        }
        val remove = LinuxPackagesArgs("uninstall", "pip", listOf("pillow"))
        assertFalse(remove.network)
        assertTrue(remove.command().contains("pip uninstall -y -- 'pillow'"))
        assertThrows(IllegalArgumentException::class.java) { LinuxPackagesArgs("uninstall", "apk", listOf("a>=2")) }
        assertThrows(IllegalArgumentException::class.java) { LinuxPackagesArgs("install", "pip", requirementsFile = "../requirements.txt") }
    }

    @Test fun relativeExportsAndTimeoutsAreBounded() {
        assertEquals(listOf("charts/output.png"), LinuxExecArgs("pwd", timeoutSec = 300,
            exportPaths = listOf("charts/output.png")).exportPaths)
        for (invalid in listOf("/tmp/a", "dir/../a", "a\\b", "a//b", "a\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { LinuxExecArgs("pwd", exportPaths = listOf(invalid)) }
        }
        assertThrows(IllegalArgumentException::class.java) { LinuxExecArgs("pwd", timeoutSec = 301) }
    }
}
