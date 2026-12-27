@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.linkopener

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getenv

internal expect fun createSingleDirectory(path: String)

internal expect fun desktopOpenFile(path: String, mode: String): CPointer<FILE>?

internal expect fun desktopRemoveFile(path: String)

internal expect fun desktopReplaceFile(
    sourcePath: String,
    destinationPath: String,
    replaceExisting: Boolean,
): Boolean

internal fun desktopEnv(name: String): String? =
    getenv(name)?.toKString()?.takeIf(String::isNotBlank)

internal fun desktopEnsureDirectories(path: String) {
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty()) return
    val isWindowsDrive = trimmed.length >= 2 && trimmed[1] == ':'
    val leadingSlash = trimmed.startsWith('/')
    val parts = trimmed.split('/', '\\').filter(String::isNotEmpty)
    if (parts.isEmpty()) return

    var current = ""
    for ((index, part) in parts.withIndex()) {
        current = when {
            index == 0 && isWindowsDrive -> part
            index == 0 && leadingSlash -> "/$part"
            index == 0 -> part
            else -> "$current/$part"
        }
        if (index == 0 && isWindowsDrive) continue
        createSingleDirectory(current)
    }
}

internal fun desktopReadUtf8OrNull(path: String): String? {
    val file = desktopOpenFile(path, "rb") ?: return null
    try {
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        val buf = ByteArray(4096)
        while (true) {
            val read = buf.usePinned { pinned ->
                fread(pinned.addressOf(0), 1u, buf.size.toULong(), file).toInt()
            }
            if (read <= 0) break
            chunks += buf.copyOf(read)
            total += read
        }
        if (total == 0) return ""
        val result = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result.decodeToString()
    } finally {
        fclose(file)
    }
}

internal fun desktopWriteUtf8Atomic(path: String, content: String, replaceExisting: Boolean = false) {
    val parent = path.substringBeforeLast('/', "").ifEmpty { path.substringBeforeLast('\\', "") }
    if (parent.isNotEmpty() && parent != path) {
        desktopEnsureDirectories(parent)
    }
    val tmpPath = "$path.tmp"
    val bytes = content.encodeToByteArray()
    val file = desktopOpenFile(tmpPath, "wb") ?: return
    val wroteAll = try {
        if (bytes.isEmpty()) {
            true
        } else {
            val written = bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), file).toInt()
            }
            written == bytes.size
        }
    } finally {
        fclose(file)
    }
    if (!wroteAll) {
        desktopRemoveFile(tmpPath)
        return
    }
    if (!desktopReplaceFile(tmpPath, path, replaceExisting)) {
        desktopRemoveFile(tmpPath)
    }
}
