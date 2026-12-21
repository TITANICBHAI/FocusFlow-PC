package com.focusflow.services

import com.focusflow.enforcement.ElevationManager
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Yes/no facts about a file FocusFlow could not open, for the startup report.
 *
 * v2.0.8 reported "LOCK_FILE_OPEN_FAILED (AccessDeniedException)" 17 times from one machine and
 * nothing in the report could tell a read-only flag from a permission entry from antivirus blocking
 * the whole folder. The answers differ in what to do next, so the report now carries them.
 *
 * Flags, sizes and kinds only. It never returns a path, a file name or a user name, it never throws,
 * and the writability probe removes the file it creates:
 *
 * `file=file sz=0 ro=0 w=1 own=me; folder=dir w=1 make=1`
 *
 * - `file`   missing | file | dir | other | ?
 * - `sz`     size in bytes (an empty lock file is the normal case)
 * - `ro`     the DOS read-only attribute
 * - `w`      the current token may write it (false for a read-only flag or a deny entry)
 * - `own`    me when the owner is the signed-in user; other for anyone else, which includes
 *            the Administrators group that owns files created by an elevated process
 * - `folder` the lock folder: missing | dir | other | ?
 * - `make`   a probe file could be created in the folder (false when antivirus or a permission blocks it)
 */
internal object FileAccessDiagnostics {
    fun describe(file: File): String {
        val path = try {
            file.absoluteFile.toPath()
        } catch (_: Exception) {
            return "file=?; folder=?"
        }
        return "${describeFile(path)}; ${describeFolder(path.parent)}"
    }

    private fun describeFile(path: Path): String = try {
        when {
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ->
                "file=dir w=${flag { Files.isWritable(path) }}"
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ->
                "file=file sz=${sizeOf(path)} ro=${readOnlyFlag(path)} w=${flag { Files.isWritable(path) }} own=${ownerFlag(path)}"
            Files.exists(path, LinkOption.NOFOLLOW_LINKS) -> "file=other"
            else -> "file=missing"
        }
    } catch (_: Exception) {
        "file=?"
    }

    private fun describeFolder(folder: Path?): String {
        if (folder == null) return "folder=?"
        return try {
            when {
                Files.isDirectory(folder) ->
                    "folder=dir w=${flag { Files.isWritable(folder) }} make=${canCreateIn(folder)}"
                Files.exists(folder) -> "folder=other"
                else -> "folder=missing"
            }
        } catch (_: Exception) {
            "folder=?"
        }
    }

    private fun flag(check: () -> Boolean): String = try {
        if (check()) "1" else "0"
    } catch (_: Exception) {
        "?"
    }

    private fun sizeOf(path: Path): String = try {
        Files.size(path).toString()
    } catch (_: Exception) {
        "?"
    }

    private fun readOnlyFlag(path: Path): String = try {
        if (Files.getAttribute(path, "dos:readonly", LinkOption.NOFOLLOW_LINKS) as Boolean) "1" else "0"
    } catch (_: Exception) {
        "?"
    }

    private fun ownerFlag(path: Path): String = try {
        val owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name.substringAfterLast('\\')
        val me = System.getProperty("user.name").orEmpty()
        if (me.isNotEmpty() && owner.equals(me, ignoreCase = true)) "me" else "other"
    } catch (_: Exception) {
        "?"
    }

    /** Creates and removes one empty file, the same thing the lock file open needs the folder to allow. */
    private fun canCreateIn(folder: Path): String = try {
        val probe = Files.createTempFile(folder, ".fflock-", ".probe")
        try {
            "1"
        } finally {
            runCatching { Files.deleteIfExists(probe) }
        }
    } catch (_: Exception) {
        "0"
    }
}

/**
 * The state around a startup-lock failure that is not about the lock file itself: whether this
 * process is elevated, how many other FocusFlow processes exist, and how old the holder's port file
 * is (about how long the holder has been running). Counts, flags and seconds only.
 */
internal data class InstanceEnvironment(
    val elevated: Boolean?,
    val otherFocusFlowProcesses: Int?,
    val portFileAgeSeconds: Long?
) {
    /** "elev=0 others=1 portAge=412s"; "?" for a fact that could not be read, "none" for no port file. */
    val summary: String
        get() = "elev=${elevated?.let { if (it) "1" else "0" } ?: "?"} " +
            "others=${otherFocusFlowProcesses ?: "?"} " +
            "portAge=${portFileAgeSeconds?.let { "${it}s" } ?: "none"}"

    companion object {
        /** Reads the process list: call it off the UI thread, and only when a report is about to be sent. */
        fun capture(portFile: File = SingleInstanceGuard.defaultPortFile()): InstanceEnvironment =
            InstanceEnvironment(
                elevated = runCatching { ElevationManager.isElevated }.getOrNull(),
                otherFocusFlowProcesses = runCatching { countOtherFocusFlowProcesses() }.getOrNull(),
                portFileAgeSeconds = runCatching { ageSeconds(portFile) }.getOrNull()
            )

        private fun ageSeconds(file: File): Long? {
            val modifiedAt = file.lastModified()
            if (modifiedAt <= 0L) return null
            return ((System.currentTimeMillis() - modifiedAt) / 1_000L).coerceAtLeast(0L)
        }

        private fun countOtherFocusFlowProcesses(): Int {
            val self = ProcessHandle.current()
            val selfImage = self.info().command().orElse(null)
                ?.substringAfterLast('\\')
                ?.substringAfterLast('/')
                ?.takeIf(String::isNotBlank)
                ?: "FocusFlow.exe"
            return countOtherInstances(ProcessSnapshot.snapshotProcesses(forceRefresh = true), self.pid(), selfImage)
        }
    }
}

/**
 * How many processes other than [selfPid] run the same program. A process whose image name cannot
 * be read (an elevated one, seen from a normal one) is looked up with [resolveImagePath].
 */
internal fun countOtherInstances(
    entries: List<ProcessSnapshotEntry>,
    selfPid: Long,
    selfImageName: String,
    resolveImagePath: (ProcessSnapshotEntry) -> String? = ProcessSnapshot::resolveExecutablePath
): Int {
    val expected = selfImageName.lowercase()
    return entries.count { entry ->
        if (entry.pid == selfPid) return@count false
        val name = entry.processName.ifBlank {
            resolveImagePath(entry)?.substringAfterLast('\\')?.substringAfterLast('/').orEmpty()
        }
        name.lowercase() == expected
    }
}
