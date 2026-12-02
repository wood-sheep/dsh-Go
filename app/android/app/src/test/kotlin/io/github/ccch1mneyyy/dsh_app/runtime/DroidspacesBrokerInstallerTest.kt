package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class DroidspacesBrokerInstallerTest {
    @Test fun installScriptEmbedsRawModulesWithoutLeavingPlaceholders() {
        val post = "#!/system/bin/sh\nDATA=\"/data/adb/dsh-droidspaces\"\nchmod 0700 \"\$DATA\"\n"
        val service = "#!/system/bin/sh\nDATA=\"/data/adb/dsh-droidspaces\"\nBIN=\"/data/adb/dsh-droidspaces/bin/dsh-droidspacesd\"\n"
        val script = DroidspacesBrokerInstaller.buildInstallScript(
            "/data/app/base/lib/arm64/libdroidspacesbroker.so",
            "{\"allow_uids\":[10175],\"token\":\"test\"}",
            post,
            service,
        )

        assertTrue(script.startsWith("set -eu\n"))
        assertFalse(script.contains("__POST_FS_DATA__"))
        assertFalse(script.contains("__SERVICE_SCRIPT__"))
        assertTrue(script.contains("\nDSH_POST\n"))
        assertTrue(script.contains("\nDSH_SERVICE\n"))
        assertTrue(script.contains(
            "chmod 0700 '/data/adb/modules/dsh_droidspaces_broker/post-fs-data.sh' " +
                "'/data/adb/modules/dsh_droidspaces_broker/service.sh'",
        ))
        assertTrue(script.contains("sh '/data/adb/modules/dsh_droidspaces_broker/service.sh'"))
        assertTrue(script.contains("\"token\":\"test\""))
        // Replacing a running binary fails with ETXTBSY: stop the old broker first.
        assertTrue(script.indexOf("kill -TERM") in 0 until script.indexOf("\ncp "))
    }

    @Test fun sourcePathIsQuotedAsOneShellArgument() {
        val script = DroidspacesBrokerInstaller.buildInstallScript(
            "/data/app/it's here/lib.so",
            "{}",
            "post",
            "service",
        )
        assertTrue(script.contains("cp '/data/app/it'\\''s here/lib.so'"))
    }
}
