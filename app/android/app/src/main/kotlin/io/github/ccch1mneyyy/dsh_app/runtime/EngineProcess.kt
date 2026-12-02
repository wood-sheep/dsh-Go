package io.github.ccch1mneyyy.dsh_app.runtime

/** One locally managed DSH engine, independent of the Linux execution backend. */
interface EngineProcess {
    interface Listener {
        /** Raw display line and a separate copy with streamed private-key bodies removed. */
        fun onLog(line: String, stream: String, storageLine: String = line)
        fun onReady(source: EngineProcess, baseUrl: String, token: String)
        fun onExit(source: EngineProcess, code: Int, expected: Boolean)
        /** Called under the process monitor: enqueue owner updates without waiting for its lock. */
        fun onStartupFailure(source: EngineProcess)
        fun onTidying(active: Boolean) {}
    }

    val port: Int
    val startupError: String?
    val startupTokenTimedOut: Boolean
    val phoneMounted: Boolean
    val direct: Boolean
    val tawc: Boolean
    val launchDiagnostics: LaunchDiagnostics
    val executionMode: String?
    val directFallbackReason: String?

    fun start(
        guestEnv: Map<String, String>,
        binds: List<String> = emptyList(),
        safe: Boolean = false,
        phone: Boolean = false,
        directEngine: Boolean = false,
        directFailed: Boolean = false,
        searchOverlay: Boolean = false,
        authOverlay: Boolean = false,
        speechOverlay: Boolean = false,
        tawcEngine: Boolean = false,
        tawcFailed: Boolean = false,
        onLaunchMethod: ((Boolean) -> Unit)? = null,
    )

    fun awaitExit(millis: Long = 0): Boolean
    fun failStart(message: String)
    fun stop(expected: Boolean = true)
}
