package io.github.ccch1mneyyy.dsh_app.runtime

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

class DroidspacesRootTransportTest {
    @Test fun sendsQuotedArgvAndParsesResponseWithoutTrustingTruncation() {
        val server = ServerSocket(0)
        var request: JSONObject? = null
        val worker = thread {
            server.accept().use { socket ->
                request = JSONObject(socket.getInputStream().bufferedReader().readLine())
                socket.getOutputStream().write((JSONObject()
                    .put("ok", true).put("exit_code", 0).put("stdout", "v7.2.0\n")
                    .put("stderr", "").put("truncated", false).put("timed_out", false)
                    .toString() + "\n").toByteArray())
            }
        }
        val result = DroidspacesRootTransport(port = server.localPort, token = "secret")
            .execute(listOf("/ds", "run", "arg with space", "it's"), null, 1_000)
        worker.join()
        server.close()

        assertEquals(0, result.exitCode)
        assertTrue(result.complete)
        val received = requireNotNull(request)
        assertEquals("exec", received.getString("op"))
        assertEquals("/", received.getString("cwd"))
        assertEquals("secret", received.getString("token"))
        assertEquals("'/ds' 'run' 'arg with space' 'it'\\''s'", received.getString("cmd"))
    }

    @Test fun restrictedBrokerReceivesArgvInsteadOfShellText() {
        val server = ServerSocket(0)
        var request: JSONObject? = null
        val worker = thread {
            server.accept().use { socket ->
                request = JSONObject(socket.getInputStream().bufferedReader().readLine())
                socket.getOutputStream().write((JSONObject().put("exit_code", 0).put("truncated", false).toString() + "\n").toByteArray())
            }
        }
        val result = DroidspacesRootTransport(port = server.localPort, token = "secret", directArgv = true)
            .execute(listOf("/data/local/Droidspaces/bin/droidspaces", "--json", "check"), null, 1_000)
        worker.join()
        server.close()

        assertTrue(result.complete)
        val received = requireNotNull(request)
        assertFalse(received.has("cmd"))
        assertEquals("/data/local/Droidspaces/bin/droidspaces", received.getJSONArray("argv").getString(0))
        assertEquals("check", received.getJSONArray("argv").getString(2))
    }

    @Test fun eofAndTruncatedOutputAreIncomplete() {
        assertFalse(DroidspacesRootTransport(port = 1).execute(listOf("/ds", "version"), null, 100).complete)
        val server = ServerSocket(0)
        val worker = thread {
            server.accept().use { socket ->
                socket.getInputStream().bufferedReader().readLine()
                socket.getOutputStream().write((JSONObject()
                    .put("exit_code", 0).put("truncated", true)
                    .toString() + "\n").toByteArray())
            }
        }
        val result = DroidspacesRootTransport(port = server.localPort).execute(listOf("/ds", "version"), null, 1_000)
        worker.join()
        server.close()
        assertFalse(result.complete)
    }
}
