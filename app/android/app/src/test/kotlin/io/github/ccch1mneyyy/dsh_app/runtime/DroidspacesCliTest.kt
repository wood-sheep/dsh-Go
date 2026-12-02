package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class DroidspacesCliTest {
    private data class Call(val argv: List<String>, val stdin: String?, val timeoutMs: Long)

    private class FakeTransport(vararg results: DroidspacesCli.TransportResult) : DroidspacesCli.Transport {
        val calls = mutableListOf<Call>()
        private val results = ArrayDeque(results.toList())

        override fun execute(argv: List<String>, stdin: String?, timeoutMs: Long): DroidspacesCli.TransportResult {
            calls += Call(argv, stdin, timeoutMs)
            return results.removeFirst()
        }
    }

    private fun cli(transport: DroidspacesCli.Transport) = DroidspacesCli("/ds", transport)

    private fun result(
        exitCode: Int?,
        stdout: String = "",
        stderr: String = "",
        complete: Boolean = true,
        timedOut: Boolean = false,
    ) = DroidspacesCli.TransportResult(exitCode, stdout, stderr, timedOut, complete)

    @Test fun versionAndModeReadDirectAndDaemon() {
        val transport = FakeTransport(result(0, "v7.2.0\n"), result(0, "direct\n"), result(0, "daemon\n"))
        val cli = cli(transport)

        assertEquals("v7.2.0", cli.version().value)
        assertEquals(DroidspacesCli.Mode.DIRECT, cli.mode().value)
        assertEquals(DroidspacesCli.Mode.DAEMON, cli.mode().value)
        assertEquals(listOf("/ds", "version"), transport.calls[0].argv)
        assertEquals(listOf("/ds", "mode"), transport.calls[1].argv)
    }

    @Test fun compatibilityUsesMinimumVersionWithoutCappingNewerReleases() {
        assertFalse(DroidspacesCli.isSupportedVersion("v7.1.9"))
        assertTrue(DroidspacesCli.isSupportedVersion("v7.2.0"))
        assertTrue(DroidspacesCli.isSupportedVersion("Droidspaces v8.0.0"))
        assertFalse(DroidspacesCli.isSupportedVersion("unknown"))
    }

    @Test fun incompleteTimeoutAndNullExitAreUnknown() {
        val transport = FakeTransport(
            result(0, "v7.2.0", complete = false),
            result(0, timedOut = true),
            result(null),
        )
        val cli = cli(transport)

        assertEquals(DroidspacesCli.Status.UNKNOWN, cli.version().status)
        assertEquals(DroidspacesCli.Status.UNKNOWN, cli.start(DroidspacesCli.StartConfig("dsh", "/rootfs")).status)
        assertEquals(DroidspacesCli.Status.UNKNOWN, cli.run("dsh", listOf("true")).status)
    }

    @Test fun checkUsesRequirementsAndRootInsteadOfExitCodeAlone() {
        val transport = FakeTransport(
            result(0, "{\"root\":1,\"requirements_met\":0,\"future\":true}\nignored"),
            result(0, "{\"root\":0,\"requirements_met\":1}"),
            result(0, "{\"root\":1,\"requirements_met\":1}"),
        )
        val cli = cli(transport)

        val missing = cli.check()
        assertEquals(DroidspacesCli.Status.SUCCESS, missing.status)
        assertFalse(missing.value!!.usable)
        assertFalse(cli.check().value!!.usable)
        assertTrue(cli.check().value!!.usable)
        assertEquals(listOf("/ds", "--json", "check"), transport.calls[0].argv)
    }

    @Test fun checkRejectsNonNumericOrMissingFlags() {
        val transport = FakeTransport(
            result(0, "{\"root\":true,\"requirements_met\":1}"),
            result(0, "{\"root\":1}"),
        )
        val cli = cli(transport)

        assertEquals(DroidspacesCli.Status.UNKNOWN, cli.check().status)
        assertEquals(DroidspacesCli.Status.UNKNOWN, cli.check().status)
    }

    @Test fun showAndInfoConservativelyParseOnlyFirstJsonLine() {
        val transport = FakeTransport(
            result(0, "{\"total\":2,\"running\":[{\"name\":\"dsh\",\"newField\":9}],\"other\":1}\nnot-json"),
            result(0, "{\"name\":\"dsh\",\"networking_mode\":\"host\",\"newField\":0}\nhuman text"),
        )
        val cli = cli(transport)

        val show = cli.show()
        assertEquals(2, show.value!!.total)
        assertEquals(listOf("dsh"), show.value.runningNames)
        assertEquals(DroidspacesCli.InfoState.RUNNING, cli.info("dsh").value!!.state)
    }

    @Test fun infoDistinguishesStoppedFromOtherErrors() {
        val transport = FakeTransport(
            result(255, stderr = "Container 'dsh' is not running or invalid."),
            result(1, stderr = "permission denied"),
        )
        val cli = cli(transport)

        val stopped = cli.info("dsh")
        assertEquals(DroidspacesCli.Status.SUCCESS, stopped.status)
        assertEquals(DroidspacesCli.InfoState.STOPPED, stopped.value!!.state)
        val unknown = cli.info("dsh")
        assertEquals(DroidspacesCli.Status.UNKNOWN, unknown.status)
        assertEquals(DroidspacesCli.InfoState.UNKNOWN, unknown.value!!.state)
    }

    @Test fun startBuildsOnlySafeHostNetworkConfiguration() {
        val transport = FakeTransport(result(0))
        val config = DroidspacesCli.StartConfig(
            name = "dsh-go",
            rootfs = "/data/local/Droidspaces/Containers/dsh/rootfs",
            binds = listOf(
                DroidspacesCli.Bind("/sdcard", "/sdcard"),
                DroidspacesCli.Bind("/data/user/0/app/payload", "/payload", readOnly = true),
            ),
            enableAndroidStorage = true,
            reset = true,
        )

        val started = cli(transport).start(config)
        assertEquals(DroidspacesCli.Status.SUCCESS, started.status)
        assertEquals(listOf(
            "/ds",
            "--name=dsh-go",
            "--rootfs=/data/local/Droidspaces/Containers/dsh/rootfs",
            "--net=host",
            "--bind=/sdcard:/sdcard",
            "--bind=/data/user/0/app/payload:/payload:ro",
            "--enable-android-storage",
            "--reset",
            "start",
        ), transport.calls[0].argv)
        assertEquals(DroidspacesCli.START_TIMEOUT_MS, transport.calls[0].timeoutMs)
        // This assertion is deliberately only about the container command, never DSH readiness.
        assertEquals(Unit, started.value)
    }

    @Test fun startPassesOnlyAnAbsoluteCustomInit() {
        val accepted = FakeTransport(result(0))
        assertEquals(DroidspacesCli.Status.SUCCESS, cli(accepted).start(DroidspacesCli.StartConfig(
            name = "dsh", rootfs = "/rootfs", init = "/var/lib/dsh-app/droidspaces-init",
        )).status)
        assertTrue(accepted.calls.single().argv.contains("--init=/var/lib/dsh-app/droidspaces-init"))

        val rejected = FakeTransport()
        assertThrows(IllegalArgumentException::class.java) {
            cli(rejected).start(DroidspacesCli.StartConfig("dsh", "/rootfs", init = "relative/init"))
        }
        assertTrue(rejected.calls.isEmpty())
    }

    @Test fun invalidNamesAndUnsafePathsFailBeforeTransport() {
        val transport = FakeTransport()
        val cli = cli(transport)
        for (name in listOf("", ".", "..", "-bad", "bad/name", "bad name", "bad:name", "a".repeat(64))) {
            assertThrows(name, IllegalArgumentException::class.java) { cli.info(name) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            cli.start(DroidspacesCli.StartConfig("dsh", "relative/rootfs"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            cli.start(DroidspacesCli.StartConfig("dsh", "/rootfs", binds = listOf(DroidspacesCli.Bind("/", "/host"))))
        }
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun pidAcceptsRunningAndNoneEvenWhenNoneHasNonzeroExit() {
        val transport = FakeTransport(result(0, "1234\n"), result(255, "NONE\n"))
        val cli = cli(transport)

        assertEquals(1234, cli.pid("dsh").value!!.pid)
        assertNull(cli.pid("dsh").value!!.pid)
    }

    @Test fun runPreservesGuestExitCodesAndUsesStdinFlag() {
        val transport = FakeTransport(result(7, "seven", "err"), result(127, stderr = "not found"))
        val cli = cli(transport)

        val seven = cli.run("dsh", listOf("sh", "-c", "exit 7"), stdin = "input")
        assertEquals(DroidspacesCli.Status.SUCCESS, seven.status)
        assertEquals(7, seven.value!!.exitCode)
        assertEquals(listOf("/ds", "--stdin", "--name=dsh", "run", "--", "sh", "-c", "exit 7"), transport.calls[0].argv)
        assertEquals("input", transport.calls[0].stdin)

        val missing = cli.run("dsh", listOf("missing-binary"))
        assertEquals(127, missing.value!!.exitCode)
        assertFalse("--stdin" in transport.calls[1].argv)
        assertNull(transport.calls[1].stdin)
    }

    @Test fun stopRequiresPidVerification() {
        val transport = FakeTransport(result(0), result(0, "NONE\n"))
        val stopped = cli(transport).stop("dsh")

        assertEquals(DroidspacesCli.Status.SUCCESS, stopped.status)
        assertTrue(stopped.value!!.confirmedStopped)
        assertEquals(2, transport.calls.size)
        assertEquals(listOf("/ds", "--name=dsh", "pid"), transport.calls[1].argv)
    }

    @Test fun stopWithLiveOrUnknownPidIsUnknown() {
        val transport = FakeTransport(
            result(0), result(0, "1234\n"),
            result(0), result(1, stderr = "permission denied"),
        )
        val cli = cli(transport)

        val live = cli.stop("dsh")
        assertEquals(DroidspacesCli.Status.UNKNOWN, live.status)
        assertEquals(1234, live.value!!.pidAfter)
        assertEquals(DroidspacesCli.Status.UNKNOWN, cli.stop("dsh").status)
    }

    @Test fun repeatedStopIsNotPromotedToIdempotentSuccess() {
        val transport = FakeTransport(result(1, stderr = "not running"), result(255, "NONE\n"))
        val repeated = cli(transport).stop("dsh")

        assertEquals(DroidspacesCli.Status.FAILURE, repeated.status)
        assertTrue(repeated.value!!.confirmedStopped)
        assertEquals(2, transport.calls.size)
    }

    @Test fun timedOutStopIsReconciledButRemainsUnknown() {
        val transport = FakeTransport(result(0, timedOut = true), result(0, "NONE\n"))
        val stopped = cli(transport).stop("dsh")

        assertEquals(DroidspacesCli.Status.UNKNOWN, stopped.status)
        assertTrue(stopped.value!!.confirmedStopped)
        assertEquals(2, transport.calls.size)
    }
}
