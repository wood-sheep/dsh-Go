package io.github.ccch1mneyyy.dsh_app.runtime

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DroidspacesProcessTest {
    private class Listener : EngineProcess.Listener {
        val ready = CountDownLatch(1)
        val exited = CountDownLatch(1)
        var code: Int? = null
        override fun onLog(line: String, stream: String, storageLine: String) {}
        override fun onReady(source: EngineProcess, baseUrl: String, token: String) { ready.countDown() }
        override fun onExit(source: EngineProcess, code: Int, expected: Boolean) {
            this.code = code
            exited.countDown()
        }
        override fun onStartupFailure(source: EngineProcess) {}
    }

    private class FakeTransport(private val root: File) : DroidspacesCli.Transport {
        private val callLog = mutableListOf<List<String>>()
        val calls: List<List<String>> get() = synchronized(this) { callLog.toList() }
        @Volatile var launchScript: String? = null
        @Volatile var launchReply: DroidspacesCli.TransportResult? = null
        @Volatile var writeExitOnSignal = true
        private var containerRunning = false
        @Synchronized override fun execute(argv: List<String>, stdin: String?, timeoutMs: Long): DroidspacesCli.TransportResult {
            callLog += argv
            return when {
                "version" in argv -> result(0, "v7.2.0\n")
                "check" in argv -> result(0, "{\"root\":1,\"requirements_met\":1}")
                "info" in argv -> if (containerRunning) result(0, "{\"name\":\"dsh\"}")
                    else result(255, stderr = "Container 'dsh' is not running or invalid.")
                "start" in argv -> { containerRunning = true; result(0) }
                "stop" in argv -> { containerRunning = false; result(0) }
                "pid" in argv -> result(0, "NONE\n")
                "run" in argv && "/var/lib/dsh-app/droidspaces-launch.sh" in argv -> {
                    launchScript = File(root, "var/lib/dsh-app/droidspaces-launch.sh").readText()
                    File(root, "var/lib/dsh-app/dsh-droidspaces.log").writeText("listening at http://127.0.0.1:3080?token=test-token\n")
                    launchReply ?: result(0)
                }
                "run" in argv -> {
                    if (writeExitOnSignal && "TERM" in argv.joinToString(" ")) {
                        File(root, "var/lib/dsh-app/dsh-droidspaces.exit").writeText("143\n")
                    }
                    result(0)
                }
                else -> result(1, stderr = "unexpected $argv")
            }
        }
    }

    @Test fun tokenPortAndExitDriveLifecycleWithoutLeakingEnvironmentToArgv() {
        val root = Files.createTempDirectory("droidspaces-process").toFile()
        File(root, "tmp").mkdirs()
        val transport = FakeTransport(root)
        val cli = DroidspacesCli("/ds", transport)
        val listener = Listener()
        val manifest = RuntimeManifest(listOf(
            "/proot", "/usr/bin/env", "-i", "HOME=/root", "{GUEST_ENV}", "/bin/sh", "-c",
            "echo $$ > /tmp/dsh-web.pid; exec /usr/local/bin/dsh web --host 127.0.0.1 --port {PORT} --no-open",
        ))
        val process = DroidspacesProcess(ApplicationProvider.getApplicationContext(), manifest, root, listener, cli)
        process.start(
            guestEnv = mapOf("SECRET_VALUE" to "not-in-argv"), binds = emptyList(), safe = false, phone = false,
            directEngine = false, directFailed = false, searchOverlay = false, authOverlay = false,
            speechOverlay = false, tawcEngine = false, tawcFailed = false, onLaunchMethod = null,
        )
        val server = ServerSocket(process.port)
        try {
            assertTrue(listener.ready.await(2, TimeUnit.SECONDS))
            assertTrue(transport.launchScript!!.contains("SECRET_VALUE"))
            assertFalse(transport.calls.flatten().any { it.contains("not-in-argv") })
            assertFalse(File(root, "var/lib/dsh-app/droidspaces-launch.sh").exists())
            assertFalse(transport.launchScript!!.contains("proot-dns"))
            val init = File(root, "var/lib/dsh-app/droidspaces-init")
            assertTrue(init.isFile)
            assertTrue(init.readText().contains("chgrp 10175"))
            assertTrue(init.readText().contains("chmod 2770"))
            assertTrue(transport.calls.first { "start" in it }.contains("--init=/var/lib/dsh-app/droidspaces-init"))
            assertTrue(transport.calls.first { "start" in it }.contains("--reset"))

            File(root, "var/lib/dsh-app/dsh-droidspaces.exit").writeText("0\n")
            assertTrue(listener.exited.await(2, TimeUnit.SECONDS))
            assertEquals(0, listener.code)
            assertTrue(process.awaitExit(2_000))
            assertTrue(transport.calls.any { "stop" in it })
        } finally {
            process.stop()
            server.close()
            root.deleteRecursively()
        }
    }

    @Test fun stopSignalsOnlyTheValidatedGuestProcess() {
        val root = Files.createTempDirectory("droidspaces-stop").toFile()
        File(root, "tmp").mkdirs()
        val transport = FakeTransport(root)
        val listener = Listener()
        val process = DroidspacesProcess(
            ApplicationProvider.getApplicationContext(), RuntimeManifest(listOf("/usr/bin/env", "/bin/sh", "-c", "dsh web --port {PORT}")),
            root, listener, DroidspacesCli("/ds", transport),
        )
        process.start(emptyMap(), emptyList(), false, false, false, false, false, false, false, false, false, null)
        val server = ServerSocket(process.port)
        try {
            File(root, "tmp/dsh-web.pid").writeText("1234\n")
            process.stop()
            val deadline = System.currentTimeMillis() + 2_000
            while (transport.calls.none { "TERM" in it.joinToString(" ") } && System.currentTimeMillis() < deadline) Thread.sleep(10)
            File(root, "var/lib/dsh-app/dsh-droidspaces.exit").writeText("143\n")
            assertTrue(listener.exited.await(2, TimeUnit.SECONDS))
            assertEquals(143, listener.code)
            val signal = transport.calls.last { "run" in it }.joinToString(" ")
            assertTrue(signal.contains("/opt/node/bin/node"))
            assertTrue(signal.contains("TERM"))
        } finally {
            process.stop()
            server.close()
            root.deleteRecursively()
        }
    }

    @Test fun confirmedContainerStopConcludesAnUnresponsiveEngine() {
        val root = Files.createTempDirectory("droidspaces-stop-container").toFile()
        File(root, "tmp").mkdirs()
        val transport = FakeTransport(root).apply { writeExitOnSignal = false }
        val listener = Listener()
        val process = DroidspacesProcess(
            ApplicationProvider.getApplicationContext(),
            RuntimeManifest(listOf("/usr/bin/env", "/bin/sh", "-c", "dsh web --port {PORT}")),
            root, listener, DroidspacesCli("/ds", transport),
        )
        try {
            process.start(emptyMap(), emptyList(), false, false, false, false, false, false, false, false, false, null)
            process.stop()
            assertTrue(listener.exited.await(10, TimeUnit.SECONDS))
            assertEquals(137, listener.code)
            assertTrue(process.awaitExit(2_000))
            assertTrue(transport.calls.any { "stop" in it })
        } finally {
            process.stop()
            root.deleteRecursively()
        }
    }

    @Test fun lostLaunchReplyStillOwnsAndStopsThePossibleWriter() {
        val root = Files.createTempDirectory("droidspaces-unknown-launch").toFile()
        File(root, "tmp").mkdirs()
        val transport = FakeTransport(root)
        transport.launchReply = DroidspacesCli.TransportResult(null, complete = false, stderr = "connection closed")
        val listener = Listener()
        val process = DroidspacesProcess(
            ApplicationProvider.getApplicationContext(),
            RuntimeManifest(listOf("/usr/bin/env", "/bin/sh", "-c", "dsh web --port {PORT}")),
            root, listener, DroidspacesCli("/ds", transport),
        )
        try {
            assertThrows(IllegalStateException::class.java) {
                process.start(emptyMap(), emptyList(), false, false, false, false, false, false, false, false, false, null)
            }
            process.failStart("launch reply unknown")
            assertTrue(listener.exited.await(2, TimeUnit.SECONDS))
            assertTrue(process.awaitExit(2_000))
        } finally {
            process.stop()
            root.deleteRecursively()
        }
    }
}

private fun result(exitCode: Int, stdout: String = "", stderr: String = "") =
    DroidspacesCli.TransportResult(exitCode, stdout, stderr)
