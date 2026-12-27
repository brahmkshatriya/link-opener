@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.linkopener

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.posix.FILE
import platform.posix._wfopen
import platform.windows.BYTEVar
import platform.windows.CreateDirectoryW
import platform.windows.DeleteFileW
import platform.windows.ERROR_SUCCESS
import platform.windows.GetModuleFileNameW
import platform.windows.HKEY
import platform.windows.HKEYVar
import platform.windows.HKEY_CURRENT_USER
import platform.windows.KEY_WRITE
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import platform.windows.REG_OPTION_NON_VOLATILE
import platform.windows.REG_SZ
import platform.windows.RegCloseKey
import platform.windows.RegCreateKeyExW
import platform.windows.RegDeleteTreeW
import platform.windows.RegSetValueExW
import platform.windows.SHCNE_ASSOCCHANGED
import platform.windows.SHCNF_IDLIST
import platform.windows.SHChangeNotify
import platform.windows.WCHARVar

internal actual fun createSingleDirectory(path: String) {
    CreateDirectoryW(path.replace('/', '\\'), null)
}

internal actual fun desktopOpenFile(path: String, mode: String): CPointer<FILE>? = memScoped {
    _wfopen(path.replace('/', '\\').wcstr, mode.wcstr)
}

internal actual fun desktopRemoveFile(path: String) {
    DeleteFileW(path.replace('/', '\\'))
}

internal actual fun desktopReplaceFile(
    sourcePath: String,
    destinationPath: String,
    replaceExisting: Boolean,
): Boolean {
    val flags = if (replaceExisting) MOVEFILE_REPLACE_EXISTING.toUInt() else 0u
    return MoveFileExW(
        lpExistingFileName = sourcePath.replace('/', '\\'),
        lpNewFileName = destinationPath.replace('/', '\\'),
        dwFlags = flags,
    ) != 0
}

internal actual fun registerDesktopSchemes(
    config: DesktopLinkOpenerConfig,
    schemes: List<String>,
) {
    val cleanSchemes = sanitizeCustomSchemes(schemes)
    val associations = config.fileAssociations
    if (cleanSchemes.isEmpty() && associations.isEmpty()) return

    val statePath = config.stateFilePath?.takeIf(String::isNotBlank)
    val alwaysKeep = sanitizeCustomSchemes(config.alwaysRegisteredSchemes).toSet()
    val previous = statePath?.let(::desktopReadUtf8OrNull)
        ?.lineSequence()
        ?.let { seq -> sanitizeCustomSchemes(seq.asIterable()) }
        ?.toSet()
        ?: emptySet()

    val desired = cleanSchemes.toSet()
    for (removed in previous - desired) {
        if (removed in alwaysKeep) continue
        RegDeleteTreeW(HKEY_CURRENT_USER, "Software\\Classes\\$removed")
    }

    val exePath = readWindowsSelfExe() ?: "${config.appId}.exe"
    val openCmd = "\"$exePath\" \"%1\""
    for (scheme in cleanSchemes) {
        registerWindowsScheme(config.appName, scheme, openCmd)
    }

    associations.forEachIndexed { index, assoc ->
        registerWindowsFileAssociation(config.appId, index, assoc, openCmd)
    }

    if (cleanSchemes.isNotEmpty() || associations.isNotEmpty()) {
        SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST.toUInt(), null, null)
    }

    if (statePath != null && cleanSchemes.isNotEmpty()) {
        desktopWriteUtf8Atomic(statePath, cleanSchemes.joinToString("\n"), replaceExisting = true)
    }
}

private fun registerWindowsScheme(appName: String, scheme: String, openCmd: String) {
    val baseSubKey = "Software\\Classes\\$scheme"
    withRegistryKey(baseSubKey) { key ->
        setRegistryStringValue(key, null, "URL:$appName Protocol")
        setRegistryStringValue(key, "URL Protocol", "")
    }
    withRegistryKey("$baseSubKey\\shell\\open\\command") { key ->
        setRegistryStringValue(key, null, openCmd)
    }
}

private fun registerWindowsFileAssociation(
    appId: String,
    index: Int,
    assoc: DesktopFileAssociation,
    openCmd: String,
) {
    val extensions = assoc.normalizedExtensions()
    if (extensions.isEmpty()) return

    val progId = "$appId.file.$index"
    withRegistryKey("Software\\Classes\\$progId") { key ->
        setRegistryStringValue(key, null, assoc.description)
    }
    withRegistryKey("Software\\Classes\\$progId\\shell\\open\\command") { key ->
        setRegistryStringValue(key, null, openCmd)
    }

    val mime = assoc.mimeType.trim().lowercase()
    for (ext in extensions) {
        val extKey = "Software\\Classes\\.$ext"
        if (assoc.setAsDefault) {
            withRegistryKey(extKey) { key ->
                setRegistryStringValue(key, null, progId)
                setRegistryStringValue(key, "Content Type", mime)
            }
        }
        withRegistryKey("$extKey\\OpenWithProgids") { key ->
            setRegistryStringValue(key, progId, "")
        }
    }
}

private inline fun withRegistryKey(subKey: String, block: (HKEY) -> Unit) = memScoped {
    val keyVar = alloc<HKEYVar>()
    val status = RegCreateKeyExW(
        hKey = HKEY_CURRENT_USER,
        lpSubKey = subKey,
        Reserved = 0u,
        lpClass = null,
        dwOptions = REG_OPTION_NON_VOLATILE.toUInt(),
        samDesired = KEY_WRITE.toUInt(),
        lpSecurityAttributes = null,
        phkResult = keyVar.ptr,
        lpdwDisposition = null,
    )
    if (status != ERROR_SUCCESS) return@memScoped
    val key = keyVar.value ?: return@memScoped
    try {
        block(key)
    } finally {
        RegCloseKey(key)
    }
}

private fun setRegistryStringValue(key: HKEY, name: String?, value: String) = memScoped {
    val wide = value.wcstr
    val data = wide.getPointer(this).reinterpret<BYTEVar>()
    RegSetValueExW(
        hKey = key,
        lpValueName = name,
        Reserved = 0u,
        dwType = REG_SZ.toUInt(),
        lpData = data,
        cbData = wide.size.toUInt(),
    )
}

private fun readWindowsSelfExe(): String? = memScoped {
    val capacity = 32768
    val buffer = allocArray<WCHARVar>(capacity)
    val length = GetModuleFileNameW(null, buffer, capacity.toUInt())
    if (length == 0u || length >= capacity.toUInt()) {
        null
    } else {
        stripExtendedWindowsPrefix(buffer.toKString()).takeIf(String::isNotBlank)
    }
}

private fun stripExtendedWindowsPrefix(path: String): String =
    when {
        path.startsWith("\\\\?\\UNC\\", ignoreCase = true) -> "\\\\${path.substring(8)}"
        path.startsWith("\\\\?\\") -> path.substring(4)
        else -> path
    }
