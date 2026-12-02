package io.github.ccch1mneyyy.dsh_app.runtime

import org.json.JSONObject

/** A small, JVM-friendly model of the Droidspaces v7.2.0 command-line contract. */
class DroidspacesCli(
    private val executable: String = DEFAULT_EXECUTABLE,
    private val transport: Transport,
) {
    interface Transport {
        fun execute(argv: List<String>, stdin: String?, timeoutMs: Long): TransportResult
    }

    data class TransportResult(
        val exitCode: Int?,
        val stdout: String = "",
        val stderr: String = "",
        val timedOut: Boolean = false,
        val complete: Boolean = true,
    )

    enum class Status { SUCCESS, FAILURE, UNKNOWN }

    /** SUCCESS means the requested operation was determined, not that DSH is ready. */
    data class Reply<out T>(
        val status: Status,
        val value: T?,
        val result: TransportResult,
    )

    enum class Mode { DAEMON, DIRECT }

    data class Check(val requirementsMet: Boolean, val root: Boolean) {
        val usable: Boolean get() = requirementsMet && root
    }

    data class Show(val total: Int, val runningNames: List<String>)

    enum class InfoState { RUNNING, STOPPED, UNKNOWN }
    data class Info(val state: InfoState, val name: String)

    data class Pid(val pid: Int?)
    data class Run(val exitCode: Int)

    data class Bind(val source: String, val destination: String, val readOnly: Boolean = false)

    /** There are deliberately no arbitrary args, privileged, SELinux or hardware switches. */
    data class StartConfig(
        val name: String,
        val rootfs: String,
        val init: String? = null,
        val binds: List<Bind> = emptyList(),
        val enableAndroidStorage: Boolean = false,
        val reset: Boolean = false,
    )

    data class StopVerification(val pidCheck: Reply<Pid>) {
        val confirmedStopped: Boolean get() = pidCheck.status == Status.SUCCESS && pidCheck.value?.pid == null
        val pidAfter: Int? get() = pidCheck.value?.pid
    }

    fun version(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<String> {
        val result = call(listOf("version"), timeoutMs = timeoutMs)
        return completed(result) {
            result.stdout.trim().takeIf { it.isNotEmpty() }
        }
    }

    fun mode(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<Mode> {
        val result = call(listOf("mode"), timeoutMs = timeoutMs)
        return completed(result) {
            when (result.stdout.trim()) {
                "daemon" -> Mode.DAEMON
                "direct" -> Mode.DIRECT
                else -> null
            }
        }
    }

    fun check(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<Check> {
        val result = call(listOf("--json", "check"), timeoutMs = timeoutMs)
        return completed(result) {
            val json = firstJsonObject(result.stdout) ?: return@completed null
            val requirements = jsonFlag(json, "requirements_met") ?: return@completed null
            val root = jsonFlag(json, "root") ?: return@completed null
            Check(requirements, root)
        }
    }

    fun show(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<Show> {
        val result = call(listOf("--json", "show"), timeoutMs = timeoutMs)
        return completed(result) {
            val json = firstJsonObject(result.stdout) ?: return@completed null
            val total = jsonNonNegativeInt(json, "total") ?: return@completed null
            val running = json.optJSONArray("running") ?: return@completed null
            val names = mutableListOf<String>()
            for (index in 0 until running.length()) {
                val item = running.optJSONObject(index) ?: return@completed null
                val name = item.optString("name", null)?.takeIf { validName(it) } ?: return@completed null
                names += name
            }
            Show(total, names)
        }
    }

    fun info(name: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<Info> {
        validateName(name)
        val result = call(listOf("--name=$name", "--json", "info"), timeoutMs = timeoutMs)
        if (unknownTransport(result)) return unknown(result)
        if (result.exitCode == 0) {
            val running = firstJsonObject(result.stdout)?.let { Info(InfoState.RUNNING, name) }
            return if (running == null) unknown(result) else Reply(Status.SUCCESS, running, result)
        }
        // A stopped info has no stable JSON error object. Other errors remain unknown.
        val output = "${result.stdout}\n${result.stderr}".lowercase()
        return if ("not running" in output) Reply(Status.SUCCESS, Info(InfoState.STOPPED, name), result)
        else Reply(Status.UNKNOWN, Info(InfoState.UNKNOWN, name), result)
    }

    fun pid(name: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<Pid> {
        validateName(name)
        val result = call(listOf("--name=$name", "pid"), timeoutMs = timeoutMs)
        if (unknownTransport(result)) return unknown(result)
        val output = result.stdout.trim()
        if (output == "NONE") return Reply(Status.SUCCESS, Pid(null), result)
        if (result.exitCode != 0) return Reply(Status.FAILURE, null, result)
        val pid = output.toIntOrNull()?.takeIf { it > 0 } ?: return unknown(result)
        return Reply(Status.SUCCESS, Pid(pid), result)
    }

    /** Success only confirms the start command; it never asserts DSH readiness. */
    fun start(config: StartConfig, timeoutMs: Long = START_TIMEOUT_MS): Reply<Unit> {
        validateName(config.name)
        validateRootfs(config.rootfs)
        val args = mutableListOf("--name=${config.name}", "--rootfs=${config.rootfs}", "--net=host")
        config.init?.let {
            validateInit(it)
            args += "--init=$it"
        }
        config.binds.forEach { bind ->
            validateBind(bind)
            args += "--bind=${bind.source}:${bind.destination}${if (bind.readOnly) ":ro" else ""}"
        }
        if (config.enableAndroidStorage) args += "--enable-android-storage"
        if (config.reset) args += "--reset"
        args += "start"
        return completed(call(args, timeoutMs = timeoutMs)) { Unit }
    }

    /** A stop is successful only after pid confirms NONE; a repeated stop may still fail. */
    fun stop(name: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Reply<StopVerification> {
        validateName(name)
        val stopped = call(listOf("--name=$name", "stop"), timeoutMs = timeoutMs)
        val stopStatus = when {
            unknownTransport(stopped) -> Status.UNKNOWN
            stopped.exitCode != 0 -> Status.FAILURE
            else -> Status.SUCCESS
        }
        val verification = StopVerification(pid(name, timeoutMs))
        val status = when (stopStatus) {
            Status.FAILURE -> Status.FAILURE
            Status.UNKNOWN -> Status.UNKNOWN
            Status.SUCCESS -> if (verification.confirmedStopped) Status.SUCCESS else Status.UNKNOWN
        }
        return Reply(status, verification, stopped)
    }

    /** Guest exit codes such as 7 and 127 are observed command results, not transport failures. */
    fun run(
        name: String,
        command: List<String>,
        stdin: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Reply<Run> {
        validateName(name)
        require(command.isNotEmpty() && command[0].isNotEmpty()) { "command must not be empty" }
        require(command.all { '\u0000' !in it }) { "command contains NUL" }
        val args = mutableListOf<String>()
        if (stdin != null) args += "--stdin"
        args += "--name=$name"
        args += "run"
        args += "--"
        args += command
        val result = call(args, stdin, timeoutMs)
        if (unknownTransport(result)) return unknown(result)
        return Reply(Status.SUCCESS, Run(result.exitCode!!), result)
    }

    private fun call(args: List<String>, stdin: String? = null, timeoutMs: Long): TransportResult {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        return transport.execute(listOf(executable) + args, stdin, timeoutMs)
    }

    private fun <T> completed(result: TransportResult, parse: () -> T?): Reply<T> {
        if (unknownTransport(result)) return unknown(result)
        if (result.exitCode != 0) return Reply(Status.FAILURE, null, result)
        val value = parse() ?: return unknown(result)
        return Reply(Status.SUCCESS, value, result)
    }

    private fun <T> unknown(result: TransportResult) = Reply<T>(Status.UNKNOWN, null, result)

    private fun unknownTransport(result: TransportResult) =
        !result.complete || result.timedOut || result.exitCode == null

    private fun firstJsonObject(stdout: String): JSONObject? {
        val first = stdout.lineSequence().firstOrNull()?.trim().orEmpty()
        if (first.isEmpty()) return null
        return try { JSONObject(first) } catch (_: Exception) { null }
    }

    private fun jsonFlag(json: JSONObject, key: String): Boolean? {
        val number = json.opt(key) as? Number ?: return null
        val value = number.toInt()
        if (value !in 0..1 || number.toDouble() != value.toDouble()) return null
        return value == 1
    }

    private fun jsonNonNegativeInt(json: JSONObject, key: String): Int? {
        val number = json.opt(key) as? Number ?: return null
        val value = number.toInt()
        if (value < 0 || number.toDouble() != value.toDouble()) return null
        return value
    }

    private fun validateName(name: String) {
        require(validName(name)) { "invalid Droidspaces container name" }
    }

    private fun validName(name: String) = name.length <= 63 && NAME.matches(name) && name != "." && name != ".."

    private fun validateRootfs(path: String) {
        require(path.startsWith('/') && path != "/" && '\u0000' !in path) { "rootfs must be a non-root absolute path" }
    }

    private fun validateInit(path: String) {
        require(path.startsWith('/') && path != "/" && '\u0000' !in path && ':' !in path && ',' !in path) {
            "init must be a non-root absolute path without colon, comma or NUL"
        }
    }

    private fun validateBind(bind: Bind) {
        for (path in listOf(bind.source, bind.destination)) {
            require(path.startsWith('/') && path != "/" && '\u0000' !in path && ':' !in path && ',' !in path) {
                "bind paths must be non-root absolute paths without colon, comma or NUL"
            }
        }
    }

    companion object {
        const val DEFAULT_EXECUTABLE = "/data/local/Droidspaces/bin/droidspaces"
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val START_TIMEOUT_MS = 120_000L
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        private val VERSION = Regex("v?(\\d+)\\.(\\d+)\\.(\\d+)")

        /** The stable v7.2 CLI contract is the minimum; newer versions still require runtime probes. */
        fun isSupportedVersion(text: String): Boolean {
            val match = VERSION.find(text) ?: return false
            val (major, minor, patch) = match.destructured
            return major.toInt() > 7 || major.toInt() == 7 && (minor.toInt() > 2 || minor.toInt() == 2 && patch.toInt() >= 0)
        }
    }
}
