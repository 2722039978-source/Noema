package dev.noema.linux

import kotlinx.serialization.Serializable

const val LINUX_PYTHON_MAX_CODE_BYTES = 32 * 1024

sealed interface LinuxJob {
    val timeoutSec: Int
    val network: Boolean
    val syncWorkspace: Boolean
    val exportPaths: List<String>
}

@Serializable
data class LinuxExecArgs(
    val command: String,
    override val timeoutSec: Int = 60,
    override val network: Boolean = false,
    override val syncWorkspace: Boolean = true,
    override val exportPaths: List<String> = emptyList(),
) : LinuxJob {
    init {
        require(command.isNotBlank() && '\u0000' !in command && command.encodeToByteArray().size <= 4096)
        validateJob()
    }
}

@Serializable
data class LinuxPythonArgs(
    val code: String,
    val arguments: List<String> = emptyList(),
    override val timeoutSec: Int = 60,
    override val network: Boolean = false,
    override val syncWorkspace: Boolean = true,
    override val exportPaths: List<String> = emptyList(),
) : LinuxJob {
    init {
        require(code.isNotBlank() && '\u0000' !in code && code.encodeToByteArray().size <= LINUX_PYTHON_MAX_CODE_BYTES)
        require(arguments.size <= 24 && arguments.all { '\u0000' !in it && it.length <= 256 })
        validateJob()
    }

    fun command(scriptPath: String): String =
        pythonInterpreter + " " + (listOf(scriptPath) + arguments).joinToString(" ", transform = ::linuxQuote)
}

@Serializable
data class LinuxPackagesArgs(
    val action: String,
    val manager: String = "auto",
    val packages: List<String> = emptyList(),
    override val timeoutSec: Int = 180,
) : LinuxJob {
    override val network: Boolean get() = action == "install"
    override val syncWorkspace: Boolean get() = false
    override val exportPaths: List<String> get() = emptyList()

    init {
        require(action in setOf("list", "install") && manager in setOf("auto", "apk", "apt", "pip"))
        require(if (network) packages.size in 1..24 else packages.isEmpty())
        require(packages.distinct() == packages && packages.all { packageName.matches(it) })
        validateJob()
    }

    fun command(): String {
        val names = packages.joinToString(" ", transform = ::linuxQuote)
        val apk = if (network) "apk add -- $names" else "apk list --installed"
        val apt = if (network) "DEBIAN_FRONTEND=noninteractive apt-get install -y -- $names" else "dpkg-query -W"
        return when (manager) {
            "apk" -> apk
            "apt" -> apt
            "pip" -> if (network) createPythonEnv + " && " + pythonInterpreter + " -m pip install -- $names"
                else "$pythonInterpreter -m pip list --format=json"
            else -> "if command -v apk >/dev/null 2>&1; then $apk; " +
                "elif command -v apt-get >/dev/null 2>&1; then $apt; " +
                "else printf '%s\\n' 'No supported system package manager' >&2; exit 127; fi"
        }
    }
}

fun linuxQuote(literal: String): String {
    require('\u0000' !in literal)
    return "'" + literal.replace("'", "'\"'\"'") + "'"
}

fun linuxRelativePath(path: String): Boolean =
    path.length in 1..512 && path.split('/').let { parts ->
        parts.size <= 16 && parts.all { part ->
            part.isNotBlank() && part.length <= 160 && part.trim() == part && part != "." && part != ".." &&
                part.none { it == '\\' || it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
        }
    }

private fun LinuxJob.validateJob() {
    require(timeoutSec in 1..300 && exportPaths.size <= 8 && exportPaths.distinct() == exportPaths)
    require(exportPaths.all(::linuxRelativePath))
}

private val packageName = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}")
private const val pythonInterpreter = "\"$(if [ -x \"\$HOME/.noema-python/bin/python\" ]; then " +
    "printf '%s' \"\$HOME/.noema-python/bin/python\"; else printf '%s' python3; fi)\""
private const val createPythonEnv = "[ -x \"\$HOME/.noema-python/bin/python\" ] || " +
    "python3 -m venv --system-site-packages \"\$HOME/.noema-python\""
