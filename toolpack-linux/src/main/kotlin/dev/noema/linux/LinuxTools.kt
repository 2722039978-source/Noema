package dev.noema.linux

import kotlinx.serialization.Serializable

const val LINUX_PYTHON_MAX_CODE_BYTES = 32 * 1024

sealed interface LinuxJob {
    val timeoutSec: Int
    val network: Boolean
    val syncWorkspace: Boolean
    val exportPaths: List<String>
    val deletePaths: List<String> get() = emptyList()
}

@Serializable
data class LinuxExecArgs(
    val command: String,
    override val timeoutSec: Int = 60,
    override val network: Boolean = false,
    override val syncWorkspace: Boolean = true,
    override val exportPaths: List<String> = emptyList(),
    override val deletePaths: List<String> = emptyList(),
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
    override val deletePaths: List<String> = emptyList(),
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
    val requirementsFile: String? = null,
    val requirementsSha256: String? = null,
) : LinuxJob {
    override val network: Boolean get() = action in setOf("install", "update")
    override val syncWorkspace: Boolean get() = requirementsFile != null
    override val exportPaths: List<String> get() = emptyList()

    init {
        require(action in setOf("list", "install", "update", "uninstall") && manager in setOf("auto", "apk", "apt", "pip"))
        require((requirementsFile == null) == (requirementsSha256 == null))
        require(requirementsFile == null || (manager == "pip" && network && linuxRelativePath(requirementsFile) &&
            requirementsFile.substringAfterLast('/') == "requirements.txt" && requirementsSha256!!.matches(Regex("[a-f0-9]{64}"))))
        require(if (action == "list" || requirementsFile != null) packages.isEmpty() else packages.size in 1..24)
        require(packages.distinct() == packages && packages.all { validPackage(it, manager, action) })
        validateJob()
    }

    fun readRequirements(bytes: ByteArray): List<String> {
        require(requirementsFile != null && bytes.size in 1..16384)
        val lines = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence().map { it.substringBefore('#').trim() }
            .filter(String::isNotEmpty).toList()
        require(lines.size in 1..128 && lines.distinct() == lines && lines.all { validPackage(it, manager, action) })
        return lines
    }

    fun command(resolved: List<String> = packages): String {
        require(resolved.all { validPackage(it, manager, action) } && (action == "list" || resolved.isNotEmpty()))
        val names = resolved.joinToString(" ", transform = ::linuxQuote)
        val apkNames = resolved.joinToString(" ") { linuxQuote(it.replace("==", "=")) }
        val aptNames = resolved.joinToString(" ") { linuxQuote(it.replace("==", "=")) }
        val aptConditions = resolved.joinToString(" ") {
            val spec = packageSpec.matchEntire(it)!!
            val (name, _, op, version) = spec.destructured
            linuxQuote(if (op.isEmpty()) name else "$name (" + (if (op == "==") "=" else op) + " $version)")
        }
        val apk = when (action) {
            "list" -> "apk list --installed"
            "uninstall" -> "apk --no-network del -- $apkNames"
            "update" -> "apk upgrade -- $apkNames"
            else -> "apk add -- $apkNames"
        }
        val apt = when {
            action == "list" -> "dpkg-query -W"
            action == "uninstall" -> "DEBIAN_FRONTEND=noninteractive apt-get --no-download remove -y -- $aptNames"
            resolved.any { ">=" in it } -> "DEBIAN_FRONTEND=noninteractive apt-get satisfy -y -- $aptConditions"
            action == "update" -> "DEBIAN_FRONTEND=noninteractive apt-get install --only-upgrade -y -- $aptNames"
            else -> "DEBIAN_FRONTEND=noninteractive apt-get install -y -- $aptNames"
        }
        return when (manager) {
            "apk" -> apk
            "apt" -> apt
            "pip" -> when (action) {
                "list" -> "$pythonInterpreter -m pip list --format=json"
                "uninstall" -> "$pythonInterpreter -m pip uninstall -y -- $names"
                "update" -> "$createPythonEnv && $pythonInterpreter -m pip install --upgrade -- $names"
                else -> "$createPythonEnv && $pythonInterpreter -m pip install -- $names"
            }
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
    require(deletePaths.size <= 8 && deletePaths.distinct() == deletePaths && deletePaths.all(::linuxRelativePath))
    require(deletePaths.isEmpty() || syncWorkspace)
}

private val packageSpec = Regex("""([A-Za-z0-9][A-Za-z0-9._+-]{0,99})(\[[A-Za-z0-9][A-Za-z0-9._-]*(?:,[A-Za-z0-9][A-Za-z0-9._-]*)*])?(?:(==|>=)([0-9A-Za-z][0-9A-Za-z.+_~-]*))?""")
private fun validPackage(value: String, manager: String, action: String): Boolean {
    if (value.length !in 1..180) return false
    val match = packageSpec.matchEntire(value) ?: return false
    val extras = match.groupValues[2]
    val constraint = match.groupValues[3]
    return (extras.isEmpty() || manager == "pip") && (action != "uninstall" || (extras.isEmpty() && constraint.isEmpty()))
}
private const val pythonInterpreter = "\"$(if [ -x \"\$HOME/.noema-python/bin/python\" ]; then " +
    "printf '%s' \"\$HOME/.noema-python/bin/python\"; else printf '%s' python3; fi)\""
private const val createPythonEnv = "[ -x \"\$HOME/.noema-python/bin/python\" ] || " +
    "python3 -m venv --system-site-packages \"\$HOME/.noema-python\""
