package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread

/** Runs the unchanged guest launch command inside an App-owned Droidspaces container. */
class DroidspacesProcess(
    context: Context,
    private val manifest: RuntimeManifest,
    private val rootfs: File,
    private val listener: EngineProcess.Listener,
    private val containerName: String = "dsh-go-${AndroidProcess.myUid()}",
    private val resetOnStart: Boolean = true,
    private val cli: DroidspacesCli = DroidspacesCli(transport = DroidspacesRootTransport.forApp(context)),
) : EngineProcess {
    private val appContext = context.applicationContext
    private val logFile = File(rootfs, LOG_PATH)
    private val exitFile = File(rootfs, EXIT_PATH)
    private val launchFile = File(rootfs, LAUNCH_PATH)

    @Volatile private var active = false
    @Volatile private var stopping = false
    @Volatile private var expectedExit = false
    @Volatile private var readyReported = false
    @Volatile private var cleanupConfirmed = true
    @Volatile private var startedAt = 0L
    @Volatile private var tokenAt = 0L
    @Volatile private var pendingToken: String? = null
    private var waiter: Thread? = null
    private var stopper: Thread? = null
    private var logOffset = 0L
    private var pendingLog = ""
    private val redactor = LogRedactor()

    override var port: Int = DshProcess.DEFAULT_PORT
        private set
    @Volatile override var startupError: String? = null
        private set
    @Volatile override var startupTokenTimedOut: Boolean = false
        private set
    override var phoneMounted: Boolean = false
        private set
    override var direct: Boolean = false
        private set
    override var tawc: Boolean = false
        private set
    override val launchDiagnostics = LaunchDiagnostics()
    override val executionMode: String? get() = launchDiagnostics.currentMode(active)
    override var directFallbackReason: String? = null
        private set

    override fun start(
        guestEnv: Map<String, String>,
        binds: List<String>,
        safe: Boolean,
        phone: Boolean,
        directEngine: Boolean,
        directFailed: Boolean,
        searchOverlay: Boolean,
        authOverlay: Boolean,
        speechOverlay: Boolean,
        tawcEngine: Boolean,
        tawcFailed: Boolean,
        onLaunchMethod: ((Boolean) -> Unit)?,
    ) {
        check(!active) { "already started" }
        launchDiagnostics.selected("droidspaces", null)
        port = DshProcess.pickPort()
        File(rootfs, "tmp/dsh-web.pid").delete()
        logFile.delete()
        exitFile.delete()

        val version = cli.version()
        check(version.status == DroidspacesCli.Status.SUCCESS && DroidspacesCli.isSupportedVersion(version.value.orEmpty())) {
            "Droidspaces v7.2.0 or newer is required"
        }
        val check = cli.check()
        check(check.status == DroidspacesCli.Status.SUCCESS && check.value?.usable == true) {
            "Droidspaces requirements are not available (${check.result.stderr.ifEmpty { "incomplete capability probe" }})"
        }
        writeContainerInit()
        installRootClient()
        val info = cli.info(containerName)
        if (info.value?.state != DroidspacesCli.InfoState.RUNNING) {
            check(info.status == DroidspacesCli.Status.SUCCESS) { "cannot determine Droidspaces container state" }
            val started = cli.start(DroidspacesCli.StartConfig(
                name = containerName,
                rootfs = rootfs.canonicalPath,
                init = "/$INIT_PATH",
                binds = binds.map(::bind),
                reset = resetOnStart,
            ))
            check(started.status == DroidspacesCli.Status.SUCCESS) {
                "Droidspaces container start failed (${started.result.stderr.ifEmpty { started.result.stdout }})"
            }
        }

        val guest = guestCommand(guestEnv, safe, phone, searchOverlay, authOverlay, speechOverlay)
        writeLaunchScript(guest)
        onLaunchMethod?.invoke(false)
        // The run reply can be lost after the guest script already started DSH. Own and watch
        // the possible writer before sending it; a later failure must never leave an orphan.
        startedAt = System.currentTimeMillis()
        active = true
        waiter = thread(name = "dsh-droidspaces-watch", isDaemon = true) { watch() }
        try {
            val launched = cli.run(containerName, listOf("/bin/sh", "/$LAUNCH_PATH"))
            check(launched.status == DroidspacesCli.Status.SUCCESS && launched.value?.exitCode == 0) {
                "Droidspaces engine launch failed (${launched.result.stderr.ifEmpty { launched.result.stdout }})"
            }
        } finally {
            launchFile.delete()
        }
        launchDiagnostics.spawned()
        listener.onLog("[dsh-app] launch method: droidspaces (host network, container $containerName)", "system")
    }

    private fun guestCommand(
        guestEnv: Map<String, String>,
        safe: Boolean,
        phone: Boolean,
        searchOverlay: Boolean,
        authOverlay: Boolean,
        speechOverlay: Boolean,
    ): List<String> {
        val argv = DirectLaunch.prootArguments(rootfs, manifest.launchArgv, false)
        val envAt = argv.indexOf("/usr/bin/env")
        require(envAt >= 0) { "runtime manifest has no guest environment" }
        var searchPending = !safe && searchOverlay && SessionSearchGuest.file(rootfs).isFile
        var authPending = !safe && authOverlay && AppAuthGuest.file(rootfs).isFile
        var speechPending = !safe && speechOverlay && SpeechGuest.file(rootfs).isFile
        var profileSelected = false
        val result = mutableListOf<String>()
        for (original in argv.drop(envAt)) {
            val arg = original.replace("{PORT}", port.toString())
            if (arg == DshProcess.GUEST_ENV) {
                guestEnv.forEach { (key, value) -> result += "$key=$value" }
                continue
            }
            val selected = SafeMode.profileArg(arg, safe)
            if (selected != null) profileSelected = true
            val withPhone = if (phone && !safe && !phoneMounted) PhoneGuest.launchArg(selected ?: arg) else null
            if (withPhone != null) phoneMounted = true
            val withSearch = if (searchPending) SessionSearchGuest.launchArg(withPhone ?: selected ?: arg) else null
            if (withSearch != null) searchPending = false
            val withAuth = if (authPending) AppAuthGuest.launchArg(withSearch ?: withPhone ?: selected ?: arg) else null
            if (withAuth != null) authPending = false
            val withSpeech = if (speechPending) SpeechGuest.launchArg(withAuth ?: withSearch ?: withPhone ?: selected ?: arg) else null
            if (withSpeech != null) speechPending = false
            result += withSpeech ?: withAuth ?: withSearch ?: withPhone ?: selected ?: arg
        }
        require(!safe || profileSelected) { "safe mode: this runtime's launch command has no dsh web to replace" }
        return result
    }

    /** The bundled Ubuntu base has no /sbin/init; this reaps children without requiring systemd. */
    private fun writeContainerInit() {
        val init = File(rootfs, INIT_PATH)
        val uid = AndroidProcess.myUid()
        init.parentFile?.mkdirs()
        init.writeText(
            "#!/bin/bash\n" +
                "umask 002\n" +
                // DSH runs as real root, but App-owned UI/skills/diagnostics still write here.
                "for dir in /root /root/workspace; do\n" +
                "  if [ -d \"\$dir\" ]; then chgrp $uid \"\$dir\" 2>/dev/null || true; chmod 2770 \"\$dir\" 2>/dev/null || true; fi\n" +
                "done\n" +
                "trap 'exit 0' TERM INT\n" +
                "while :; do\n" +
                "  wait -n\n" +
                "  code=\$?\n" +
                "  if [ \"\$code\" -eq 127 ]; then sleep 1; fi\n" +
                "done\n",
        )
        init.setReadable(false, false)
        init.setWritable(false, false)
        init.setExecutable(false, false)
        init.setReadable(true, true)
        init.setWritable(true, true)
        init.setExecutable(true, true)
    }

    /**
     * Container root reaches the host root channel over loopback as UID 0. Ship the
     * guest client so the agent sees the same `dsh-root` command as in proot.
     */
    private fun installRootClient() {
        try {
            val target = File(rootfs, "usr/local/bin/dsh-root")
            target.parentFile?.mkdirs()
            appContext.assets.open("droidspaces/dsh-root").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            target.setWritable(true, true)
            target.setExecutable(true, false)
        } catch (error: Exception) {
            listener.onLog("[dsh-app] dsh-root client install failed: ${error.message}", "system")
        }
    }

    /** Secrets live only in this short-lived owner-only script, never in argv or the launch log. */
    private fun writeLaunchScript(command: List<String>) {
        val engine = command.joinToString(" ") { quote(it) }
        val supervisor = "$engine; code=\$?; printf '%s\\n' \"\$code\" > /$EXIT_PATH; exit \"\$code\""
        val body = "#!/bin/sh\n" +
            "umask 002\n" +
            "rm -f /$EXIT_PATH /$SUPERVISOR_PATH\n" +
            "setsid /bin/sh -c ${quote(supervisor)} >> /$LOG_PATH 2>&1 < /dev/null &\n" +
            "printf '%s\\n' \"\$!\" > /$SUPERVISOR_PATH\n"
        launchFile.parentFile?.mkdirs()
        launchFile.writeText(body)
        launchFile.setReadable(false, false)
        launchFile.setWritable(false, false)
        launchFile.setExecutable(false, false)
        launchFile.setReadable(true, true)
        launchFile.setWritable(true, true)
        launchFile.setExecutable(true, true)
    }

    private fun watch() {
        var lastContainerCheck = 0L
        try {
            while (active) {
                pumpLog()
                val now = System.currentTimeMillis()
                val token = pendingToken
                if (!readyReported && token != null && DshProcess.canConnect(port)) {
                    readyReported = true
                    listener.onReady(this, "http://127.0.0.1:$port", token)
                }
                if (!readyReported && token == null && now - startedAt > TOKEN_TIMEOUT_MS) {
                    startupTokenTimedOut = true
                    failStart("no startup token received within ${TOKEN_TIMEOUT_MS / 1000}s")
                    break
                }
                if (!readyReported && token != null && now - tokenAt > PORT_TIMEOUT_MS) {
                    failStart("token seen but port $port never accepted connections")
                    break
                }
                readExit()?.let { code ->
                    finish(code)
                    break
                }
                if (now - lastContainerCheck > 5_000) {
                    lastContainerCheck = now
                    val info = cli.info(containerName, timeoutMs = 10_000)
                    if (info.value?.state == DroidspacesCli.InfoState.STOPPED) {
                        finish(1)
                        break
                    }
                }
                Thread.sleep(250)
            }
        } catch (error: Throwable) {
            if (active) {
                if (readyReported) finish(1) else failStart(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    @Synchronized private fun pumpLog() {
        if (!logFile.isFile) return
        RandomAccessFile(logFile, "r").use { file ->
            if (file.length() < logOffset) logOffset = 0
            file.seek(logOffset)
            val bytes = ByteArray(16 * 1024)
            while (true) {
                val count = file.read(bytes)
                if (count < 0) break
                if (count == 0) continue
                val text = pendingLog + String(bytes, 0, count, Charsets.UTF_8)
                val lines = text.split('\n')
                pendingLog = lines.last()
                lines.dropLast(1).forEach { line ->
                    val clean = line.removeSuffix("\r")
                    listener.onLog(clean, "stdout", redactor.line(clean))
                    detectToken(clean)
                }
            }
            logOffset = file.filePointer
        }
    }

    @Synchronized private fun detectToken(line: String) {
        if (readyReported || pendingToken != null || stopping) return
        val url = TOKEN_URL.find(line)?.value ?: return
        pendingToken = TOKEN_PARAM.find(url)?.groupValues?.get(1) ?: return
        tokenAt = System.currentTimeMillis()
    }

    private fun readExit(): Int? {
        if (!exitFile.isFile) return null
        return exitFile.readText().trim().toIntOrNull()
    }

    @Synchronized private fun finish(code: Int) {
        if (!active) return
        pumpLog()
        active = false
        if (!expectedExit) stopContainer()
        listener.onExit(this, code, expectedExit)
    }

    override fun awaitExit(millis: Long): Boolean {
        val deadline = if (millis > 0) System.currentTimeMillis() + millis else Long.MAX_VALUE
        for (ending in listOfNotNull(waiter, stopper)) {
            val remaining = if (deadline == Long.MAX_VALUE) 0 else (deadline - System.currentTimeMillis()).coerceAtLeast(1)
            ending.join(remaining)
        }
        return waiter?.isAlive != true && stopper?.isAlive != true && cleanupConfirmed
    }

    @Synchronized override fun failStart(message: String) {
        if (stopping) {
            stop(expected = false)
            return
        }
        startupError = message
        listener.onLog("[dsh-app] start failed: $message", "system")
        listener.onStartupFailure(this)
        stop(expected = false)
    }

    @Synchronized override fun stop(expected: Boolean) {
        stopping = true
        if (expected) expectedExit = true
        if (stopper != null) return
        stopper = thread(name = "dsh-droidspaces-stop", isDaemon = true) {
            if (active) {
                signalEngine("TERM")
                waitForExit(5_000)
                if (active) {
                    signalEngine("KILL")
                    waitForExit(2_000)
                }
                if (active && engineAlive() == false) finish(137)
                if (active) listener.onLog("[dsh-app] Droidspaces engine stop is unconfirmed; checking container cleanup", "system")
            }
            val containerStopped = stopContainer()
            if (!containerStopped) {
                cleanupConfirmed = false
            } else if (active) {
                // The container cannot retain a writer, so this stop is now conclusive.
                finish(137)
            }
        }
    }

    /** Reset/uninstall must not delete a rootfs that this App-owned container still mounts. */
    private fun stopContainer(): Boolean {
        val stopped = cli.stop(containerName, timeoutMs = 30_000)
        val verified = stopped.value?.confirmedStopped == true
        if (!verified) listener.onLog("[dsh-app] Droidspaces container stop is unconfirmed; reset must not delete its rootfs", "system")
        return verified
    }

    private fun signalEngine(signal: String): Boolean {
        val script = "pid=\$(cat /tmp/dsh-web.pid 2>/dev/null) || exit 0; " +
            "[ -n \"\$pid\" ] || exit 0; " +
            "cmd=\$(tr '\\000' ' ' < \"/proc/\$pid/cmdline\" 2>/dev/null) || exit 0; " +
            "case \"\$cmd\" in *\"/opt/node/bin/node\"*|*\"/usr/local/bin/dsh\"*) kill -$signal \"\$pid\" ;; esac"
        val reply = cli.run(containerName, listOf("/bin/sh", "-c", script), timeoutMs = 10_000)
        return reply.status == DroidspacesCli.Status.SUCCESS && reply.value?.exitCode == 0
    }

    private fun engineAlive(): Boolean? {
        val script = "pid=\$(cat /tmp/dsh-web.pid 2>/dev/null) || exit 1; [ -n \"\$pid\" ] && kill -0 \"\$pid\""
        val reply = cli.run(containerName, listOf("/bin/sh", "-c", script), timeoutMs = 10_000)
        if (reply.status != DroidspacesCli.Status.SUCCESS) return null
        return reply.value?.exitCode == 0
    }

    private fun waitForExit(millis: Long) {
        val deadline = System.currentTimeMillis() + millis
        while (active && System.currentTimeMillis() < deadline) Thread.sleep(100)
    }

    private fun bind(value: String): DroidspacesCli.Bind {
        val parts = value.split(':')
        require(parts.size in 1..2 && parts.all { it.startsWith('/') }) { "unsupported Droidspaces bind $value" }
        return DroidspacesCli.Bind(parts[0], parts.getOrElse(1) { parts[0] })
    }

    private fun quote(value: String): String {
        require('\u0000' !in value) { "NUL in guest argument" }
        return "'" + value.replace("'", "'\\''") + "'"
    }

    companion object {
        // /tmp is a tmpfs inside the container and invisible from the host app.
        private const val LOG_PATH = "var/lib/dsh-app/dsh-droidspaces.log"
        private const val EXIT_PATH = "var/lib/dsh-app/dsh-droidspaces.exit"
        private const val SUPERVISOR_PATH = "var/lib/dsh-app/dsh-droidspaces.supervisor"
        private const val LAUNCH_PATH = "var/lib/dsh-app/droidspaces-launch.sh"
        private const val INIT_PATH = "var/lib/dsh-app/droidspaces-init"
        private const val TOKEN_TIMEOUT_MS = 180_000L
        private const val PORT_TIMEOUT_MS = 90_000L
        private val TOKEN_URL = Regex("""https?://[^\s'\"]*[?&#]token=[A-Za-z0-9._~%-]+""")
        private val TOKEN_PARAM = Regex("""[?&#]token=([A-Za-z0-9._~%-]+)""")
    }
}
