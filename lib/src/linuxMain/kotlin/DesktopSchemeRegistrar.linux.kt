@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.linkopener

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.FILE
import platform.posix.fopen
import platform.posix.mkdir
import platform.posix.readlink
import platform.posix.remove
import platform.posix.rename
import platform.posix.system

internal actual fun createSingleDirectory(path: String) {
    mkdir(path, 0x1EDu)
}

internal actual fun desktopOpenFile(path: String, mode: String): CPointer<FILE>? =
    fopen(path, mode)

internal actual fun desktopRemoveFile(path: String) {
    remove(path)
}

internal actual fun desktopReplaceFile(
    sourcePath: String,
    destinationPath: String,
    replaceExisting: Boolean,
): Boolean {
    if (replaceExisting) {
        remove(destinationPath)
    }
    return rename(sourcePath, destinationPath) == 0
}

internal actual fun registerDesktopSchemes(
    config: DesktopLinkOpenerConfig,
    schemes: List<String>,
) {
    val cleanSchemes = sanitizeCustomSchemes(schemes)
    val associations = config.fileAssociations
    if (cleanSchemes.isEmpty() && associations.isEmpty()) return

    val home = desktopEnv("HOME")?.trimEnd('/') ?: return
    val xdgDataHome = desktopEnv("XDG_DATA_HOME")?.trimEnd('/') ?: "$home/.local/share"
    val appsDir = "$xdgDataHome/applications"
    desktopEnsureDirectories(appsDir)

    registerLinuxCustomMimeTypes(xdgDataHome, config.appId, associations)

    val exePath = readLinuxSelfExe() ?: config.appId
    val desktopName = "${config.appId}-link-opener.desktop"
    val schemeMimes = cleanSchemes.map { "x-scheme-handler/$it" }
    val fileMimes = associations.flatMap { it.allMimeTypes() }
    val allMimes = (schemeMimes + fileMimes).distinct()
    val desktopContent = buildDesktopEntryContent(config, exePath, allMimes)
    desktopWriteUtf8Atomic("$appsDir/$desktopName", desktopContent)

    system("update-desktop-database ${shellQuote(appsDir)} >/dev/null 2>&1")
    val defaultMimes = (schemeMimes + associations.filter { it.setAsDefault }.flatMap { it.allMimeTypes() }).distinct()
    for (mime in defaultMimes) {
        system("xdg-mime default ${shellQuote(desktopName)} ${shellQuote(mime)} >/dev/null 2>&1")
    }
}

private fun registerLinuxCustomMimeTypes(
    xdgDataHome: String,
    appId: String,
    associations: List<DesktopFileAssociation>,
) {
    val customAssociations = associations.filter { it.setAsDefault && it.normalizedExtensions().isNotEmpty() }
    if (customAssociations.isEmpty()) return

    val mimeDir = "$xdgDataHome/mime"
    val packagesDir = "$mimeDir/packages"
    desktopEnsureDirectories(packagesDir)

    val xml = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<mime-info xmlns="http://www.freedesktop.org/standards/shared-mime-info">""")
        for (assoc in customAssociations) {
            appendLine("""    <mime-type type="${escapeXml(assoc.mimeType.trim().lowercase())}">""")
            appendLine("""        <comment>${escapeXml(assoc.description)}</comment>""")
            for (ext in assoc.normalizedExtensions()) {
                appendLine("""        <glob pattern="*.$ext"/>""")
            }
            appendLine("""    </mime-type>""")
        }
        appendLine("</mime-info>")
    }
    desktopWriteUtf8Atomic("$packagesDir/$appId-file-types.xml", xml)
    system("update-mime-database ${shellQuote(mimeDir)} >/dev/null 2>&1")
}

private fun buildDesktopEntryContent(
    config: DesktopLinkOpenerConfig,
    exePath: String,
    mimeTypes: List<String>,
): String = buildString {
    appendLine("[Desktop Entry]")
    appendLine("Type=Application")
    appendLine("Name=${config.appName}")
    if (config.appComment.isNotBlank()) {
        appendLine("Comment=${config.appComment}")
    }
    appendLine("Exec=${escapeDesktopExecArg(exePath)} %U")
    appendLine("Terminal=false")
    if (config.fileAssociations.isEmpty()) {
        appendLine("NoDisplay=true")
    }
    if (config.desktopCategories.isNotBlank()) {
        appendLine("Categories=${config.desktopCategories}")
    }
    if (mimeTypes.isNotEmpty()) {
        appendLine("MimeType=${mimeTypes.joinToString(";")};")
    }
}

private fun readLinuxSelfExe(): String? = memScoped {
    val capacity = 4096
    val buf = allocArray<ByteVar>(capacity)
    val len = readlink("/proc/self/exe", buf, (capacity - 1).toULong()).toInt()
    if (len <= 0) return@memScoped null
    buf[len] = 0.toByte()
    buf.toKString().takeIf(String::isNotBlank)
}

private fun escapeXml(raw: String): String = raw
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

private fun shellQuote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

private fun escapeDesktopExecArg(arg: String): String =
    if (arg.any { it.isWhitespace() || it == '"' || it == '\\' }) {
        "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    } else {
        arg
    }
