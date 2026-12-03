package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** One App-managed Droidspaces container. The proot runtime is not a profile. */
data class DroidspacesProfile(
    val id: String,
    val name: String,
    val containerName: String,
    val storage: String,
    val external: Boolean = false,
    val rootfsPath: String? = null,
) {
    val owned: Boolean get() = !external
}

/**
 * The list lives in one SharedPreferences string, so an app update never moves
 * a container rootfs. `default` is the pre-profile container
 * (`dsh-go-<uid>` / `runtime-droidspaces`) and is seeded on first use.
 */
class DroidspacesProfiles(private val context: Context) {
    private val prefs = context.getSharedPreferences("dsh_runtime", Context.MODE_PRIVATE)

    fun all(): MutableList<DroidspacesProfile> {
        val raw = prefs.getString(KEY_PROFILES, null)
        if (raw.isNullOrBlank()) return seedDefault()
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<DroidspacesProfile>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id").ifBlank { continue }
                val storage = item.optString("storage").ifBlank { continue }
                val container = item.optString("container").ifBlank { continue }
                val name = item.optString("name").ifBlank { id }
                val external = item.optBoolean("external", false)
                val rootfs = item.optString("rootfs").takeIf { it.isNotBlank() }
                list += DroidspacesProfile(id, name, container, storage, external, rootfs)
            }
            if (list.none { it.id == DEFAULT_ID }) {
                list.add(0, defaultProfile())
                save(list)
            }
            list
        } catch (_: Exception) {
            seedDefault()
        }
    }

    fun activeId(): String {
        val stored = prefs.getString(KEY_ACTIVE, null)
        if (stored != null && all().any { it.id == stored }) return stored
        val fallback = DEFAULT_ID
        prefs.edit().putString(KEY_ACTIVE, fallback).apply()
        return fallback
    }

    fun active(): DroidspacesProfile = all().first { it.id == activeId() }

    fun find(id: String): DroidspacesProfile? = all().firstOrNull { it.id == id }

    fun setActive(id: String) {
        require(all().any { it.id == id }) { "unknown container" }
        prefs.edit().putString(KEY_ACTIVE, id).apply()
    }

    fun adopt(name: String, containerName: String, rootfsPath: String): DroidspacesProfile {
        val trimmed = validName(name)
        var id: String
        do {
            id = UUID.randomUUID().toString().replace("-", "").take(6)
        } while (all().any { it.id == id })
        val profile = DroidspacesProfile(
            id = id,
            name = trimmed,
            containerName = validContainer(containerName),
            storage = "runtime-ext-$id",
            external = true,
            rootfsPath = rootfsPath,
        )
        val list = all().also { it += profile }
        save(list)
        return profile
    }

    fun create(name: String): DroidspacesProfile {
        val trimmed = validName(name)
        var id: String
        do {
            id = UUID.randomUUID().toString().replace("-", "").take(6)
        } while (all().any { it.id == id })
        val profile = DroidspacesProfile(
            id = id,
            name = trimmed,
            containerName = containerName(id),
            storage = "runtime-ds-$id",
        )
        val list = all().also { it += profile }
        save(list)
        return profile
    }

    fun rename(id: String, name: String): DroidspacesProfile {
        val list = all()
        val index = list.indexOfFirst { it.id == id }
        require(index >= 0) { "unknown container" }
        val next = list[index].copy(name = validName(name))
        list[index] = next
        save(list)
        return next
    }

    fun remove(id: String) {
        require(id != DEFAULT_ID) { "the default container cannot be removed" }
        val list = all()
        require(list.removeAll { it.id == id }) { "unknown container" }
        save(list)
        if (activeId() == id) prefs.edit().putString(KEY_ACTIVE, DEFAULT_ID).apply()
        val profile = list.firstOrNull { it.id == id }
        // Delete every directory RuntimeInstaller may have made for this profile.
        if (profile == null) {
            File(context.filesDir, "runtime-ds-$id").deleteRecursively()
            File(context.filesDir, "runtime-ds-$id.reset").deleteRecursively()
            File(context.filesDir, "runtime-ds-$id-keep").deleteRecursively()
        }
    }

    fun deleteFiles(profile: DroidspacesProfile) {
        File(context.filesDir, profile.storage).deleteRecursively()
        File(context.filesDir, "${profile.storage}.reset").deleteRecursively()
        File(context.filesDir, "${profile.storage}-keep").deleteRecursively()
    }

    private fun seedDefault(): MutableList<DroidspacesProfile> {
        val list = mutableListOf(defaultProfile())
        save(list)
        prefs.edit().putString(KEY_ACTIVE, DEFAULT_ID).apply()
        return list
    }

    private fun defaultProfile() = DroidspacesProfile(
        id = DEFAULT_ID,
        name = "Droidspaces",
        containerName = "dsh-go-${android.os.Process.myUid()}",
        storage = "runtime-droidspaces",
    )

    private fun containerName(id: String) =
        "dsh-go-${android.os.Process.myUid()}-$id".take(63)

    private fun save(list: List<DroidspacesProfile>) {
        val array = JSONArray()
        for (profile in list) {
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("container", profile.containerName)
                    .put("storage", profile.storage)
                    .put("external", profile.external)
                    .put("rootfs", profile.rootfsPath.orEmpty()),
            )
        }
        prefs.edit().putString(KEY_PROFILES, array.toString()).apply()
    }

    private fun validContainer(value: String): String {
        val name = value.trim()
        require(name.length in 1..63 && name.matches(Regex("[A-Za-z0-9_.-]+")) && name != "." && name != "..") {
            "invalid container name"
        }
        return name
    }

    private fun validName(value: String): String {
        val name = value.trim()
        require(name.length in 1..32 && name.none { it == '\n' || it == '\r' || it.code < 0x20 }) {
            "container name must be 1-32 printable characters"
        }
        return name
    }

    companion object {
        const val DEFAULT_ID = "default"
        private const val KEY_PROFILES = "droidspacesProfiles"
        private const val KEY_ACTIVE = "droidspacesActiveProfile"
    }
}
