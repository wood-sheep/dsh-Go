package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.R
import org.json.JSONObject
import java.io.File

/** Explicit, one-time privileged setup. Nothing here runs merely because the backend was selected. */
object DroidspacesBrokerInstaller {
    private const val DATA = "/data/adb/dsh-droidspaces"
    private const val MODULE = "/data/adb/modules/dsh_droidspaces_broker"
    private const val DAEMON = "$DATA/bin/dsh-droidspacesd"

    fun install(context: Context): Map<String, Any?> {
        val token = context.getSharedPreferences("dsh_runtime", Context.MODE_PRIVATE)
            .getString(DroidspacesRootTransport.TOKEN_KEY, null)
        require(!token.isNullOrEmpty()) { "Droidspaces broker token is not initialized" }
        val source = File(context.applicationInfo.nativeLibraryDir, "libdroidspacesbroker.so")
        require(source.isFile && source.canExecute()) { "the bundled Droidspaces broker is missing" }
        val config = JSONObject()
            .put("allow_uids", org.json.JSONArray(listOf(android.os.Process.myUid())))
            .put("allow_packages", org.json.JSONArray(listOf(context.packageName)))
            .put("token", token)
            .toString()
        fun raw(resource: Int) = context.resources.openRawResource(resource).bufferedReader().use { it.readText() }
        val postFsData = raw(R.raw.droidspaces_post_fs_data).replace("@DATA@", DATA)
        val service = raw(R.raw.droidspaces_service)
            .replace("@DATA@", DATA)
            .replace("@DAEMON@", DAEMON)
        val script = buildInstallScript(source.absolutePath, config, postFsData, service)
        val root = DroidspacesRootTransport()
        val installed = root.execute(listOf("/system/bin/sh", "-s"), script, 40_000)
        check(installed.complete && installed.exitCode == 0) {
            "broker installation failed (${installed.stderr.ifEmpty { installed.stdout }})"
        }
        var checked = DroidspacesCli.TransportResult(null, complete = false)
        var tries = 0
        while (tries < 15) {
            checked = DroidspacesRootTransport.forApp(context).execute(
                listOf(DroidspacesCli.DEFAULT_EXECUTABLE, "version"), null, 5_000,
            )
            if (checked.complete && checked.exitCode == 0) break
            tries++
            Thread.sleep(200)
        }
        check(checked.complete && checked.exitCode == 0 && DroidspacesCli.isSupportedVersion(checked.stdout)) {
            "broker verification failed (${checked.stderr.ifEmpty { checked.stdout }})"
        }
        return mapOf("installed" to true, "port" to DroidspacesRootTransport.BROKER_PORT, "backendVersion" to checked.stdout.trim())
    }

    internal fun buildInstallScript(
        sourcePath: String,
        config: String,
        postFsData: String,
        service: String,
        data: String = DATA,
        module: String = MODULE,
        daemon: String = DAEMON,
    ): String = """
        set -eu
        umask 077
        mkdir -p '$data/bin' '$module'
        if [ -f '$data/broker.pid' ]; then
          old=${'$'}(cat '$data/broker.pid' 2>/dev/null || true)
          if [ -n "${'$'}old" ] && [ "${'$'}(readlink "/proc/${'$'}old/exe" 2>/dev/null || true)" = '$daemon' ]; then
            kill -TERM "${'$'}old" 2>/dev/null || true
            sleep 1
            if kill -0 "${'$'}old" 2>/dev/null; then
              printf '%s\n' 'previous broker did not stop' >&2
              exit 1
            fi
          fi
        fi
        cp ${quote(sourcePath)} '$daemon'
        chmod 0700 '$daemon'
        cat > '$data/config.json' <<'DSH_CONFIG'
        $config
        DSH_CONFIG
        chmod 0600 '$data/config.json'
        cat > '$module/module.prop' <<'DSH_MODULE'
        id=dsh_droidspaces_broker
        name=DSH Droidspaces Broker
        version=1
        versionCode=1
        author=DSH Go
        description=Restricted argv-only Droidspaces control channel
        DSH_MODULE
        cat > '$module/post-fs-data.sh' <<'DSH_POST'
        __POST_FS_DATA__
        DSH_POST
        cat > '$module/service.sh' <<'DSH_SERVICE'
        __SERVICE_SCRIPT__
        DSH_SERVICE
        chmod 0644 '$module/module.prop'
        chmod 0700 '$module/post-fs-data.sh' '$module/service.sh'
        sh '$module/service.sh' || true
        exit 0
    """.trimIndent()
        .replace("__POST_FS_DATA__", postFsData)
        .replace("__SERVICE_SCRIPT__", service)

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
