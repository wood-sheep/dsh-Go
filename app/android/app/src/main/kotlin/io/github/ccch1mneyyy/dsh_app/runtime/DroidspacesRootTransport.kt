package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/** Host-side root-channel transport. The fixed Droidspaces CLI is never exposed as a guest API. */
class DroidspacesRootTransport(
    private val host: String = "127.0.0.1",
    private val port: Int = 18787,
    private val token: String? = null,
    private val directArgv: Boolean = false,
) : DroidspacesCli.Transport {
    override fun execute(argv: List<String>, stdin: String?, timeoutMs: Long): DroidspacesCli.TransportResult {
        require(argv.isNotEmpty() && argv.all { '\u0000' !in it }) { "invalid root command" }
        val command = argv.joinToString(" ") { shellQuote(it) }
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 5_000)
                socket.soTimeout = (timeoutMs + 10_000).coerceAtMost(610_000L).toInt()
                val request = JSONObject()
                    .put("op", "exec")
                    .put("cwd", "/")
                    .put("timeout_ms", timeoutMs)
                if (directArgv) request.put("argv", JSONArray(argv)) else request.put("cmd", command)
                if (stdin != null) request.put("stdin", stdin)
                if (!token.isNullOrEmpty()) request.put("token", token)
                socket.getOutputStream().write((request.toString() + "\n").toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                val line = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readLine()
                    ?: return DroidspacesCli.TransportResult(null, complete = false, stderr = "root channel closed without a response")
                val response = try { JSONObject(line) } catch (error: Exception) {
                    return DroidspacesCli.TransportResult(null, complete = false, stderr = "invalid root channel response: ${error.message}")
                }
                val exit = ((response.opt("exit_code") ?: response.opt("exit")) as? Number)?.toInt()
                val stderr = buildList {
                    response.optString("stderr").takeIf { it.isNotEmpty() }?.let(::add)
                    response.optString("error").takeIf { it.isNotEmpty() }?.let(::add)
                }.joinToString("\n")
                DroidspacesCli.TransportResult(
                    exitCode = exit,
                    stdout = response.optString("stdout"),
                    stderr = stderr,
                    timedOut = response.optBoolean("timed_out", false),
                    // The root daemon omits "truncated" when the output was complete.
                    complete = exit != null && !response.optBoolean("truncated", false),
                )
            }
        } catch (error: Exception) {
            DroidspacesCli.TransportResult(null, complete = false, stderr = error.message ?: error.javaClass.simpleName)
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {
        const val BROKER_PORT = 18788
        const val TOKEN_KEY = "droidspacesBrokerToken"

        fun forApp(context: Context): DroidspacesRootTransport {
            val token = context.getSharedPreferences("dsh_runtime", Context.MODE_PRIVATE).getString(TOKEN_KEY, null)
            return DroidspacesRootTransport(port = BROKER_PORT, token = token, directArgv = true)
        }
    }
}
