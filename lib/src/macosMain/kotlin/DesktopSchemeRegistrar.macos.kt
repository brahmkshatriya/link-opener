@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.linkopener

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.FILE
import platform.posix.fopen
import platform.posix.mkdir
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
    val appDir = "$home/Library/Application Support/${config.macOsAppSupportDirName}/${config.macOsBundleName}.app"
    val contentsDir = "$appDir/Contents"
    val macOsDir = "$contentsDir/MacOS"
    desktopEnsureDirectories(macOsDir)

    val infoPlist = buildMacOsInfoPlist(config, cleanSchemes, associations)
    desktopWriteUtf8Atomic("$contentsDir/Info.plist", infoPlist)

    val exeScript = """
        #!/bin/sh
        open -a ${shellQuote(config.appName)} "$@"
    """.trimIndent() + "\n"
    val scriptPath = "$macOsDir/${config.macOsExecutableName}"
    desktopWriteUtf8Atomic(scriptPath, exeScript)
    system("chmod +x ${shellQuote(scriptPath)} >/dev/null 2>&1")
    val lsregister = "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"
    system("${shellQuote(lsregister)} -f ${shellQuote(appDir)} >/dev/null 2>&1")
}

private fun buildMacOsInfoPlist(
    config: DesktopLinkOpenerConfig,
    schemes: List<String>,
    associations: List<DesktopFileAssociation>,
): String = buildString {
    appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
    appendLine("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""")
    appendLine("""<plist version="1.0">""")
    appendLine("<dict>")
    appendLine("    <key>CFBundleIdentifier</key>")
    appendLine("    <string>${escapeXml(config.macOsBundleId)}</string>")
    appendLine("    <key>CFBundleName</key>")
    appendLine("    <string>${escapeXml(config.macOsBundleName)}</string>")
    appendLine("    <key>CFBundleExecutable</key>")
    appendLine("    <string>${escapeXml(config.macOsExecutableName)}</string>")
    appendLine("    <key>CFBundlePackageType</key>")
    appendLine("    <string>APPL</string>")
    appendLine("    <key>LSBackgroundOnly</key>")
    appendLine("    <true/>")
    if (schemes.isNotEmpty()) {
        appendMacOsUrlTypes(config.macOsBundleId, schemes)
    }
    if (associations.isNotEmpty()) {
        appendMacOsDocumentTypes(associations)
        appendMacOsExportedUtis(associations)
    }
    appendLine("</dict>")
    appendLine("</plist>")
}

private fun StringBuilder.appendMacOsUrlTypes(bundleId: String, schemes: List<String>) {
    appendLine("    <key>CFBundleURLTypes</key>")
    appendLine("    <array>")
    appendLine("        <dict>")
    appendLine("            <key>CFBundleURLName</key>")
    appendLine("            <string>${escapeXml(bundleId)}.links</string>")
    appendLine("            <key>CFBundleURLSchemes</key>")
    appendLine("            <array>")
    for (scheme in schemes) {
        appendLine("                <string>${escapeXml(scheme)}</string>")
    }
    appendLine("            </array>")
    appendLine("        </dict>")
    appendLine("    </array>")
}

private fun StringBuilder.appendMacOsDocumentTypes(associations: List<DesktopFileAssociation>) {
    appendLine("    <key>CFBundleDocumentTypes</key>")
    appendLine("    <array>")
    for (assoc in associations) {
        val rank = if (assoc.setAsDefault) "Owner" else "Alternate"
        appendLine("        <dict>")
        appendLine("            <key>CFBundleTypeName</key>")
        appendLine("            <string>${escapeXml(assoc.description)}</string>")
        appendLine("            <key>LSHandlerRank</key>")
        appendLine("            <string>$rank</string>")
        val uti = assoc.uti?.takeIf(String::isNotBlank)
        if (uti != null) {
            appendLine("            <key>LSItemContentTypes</key>")
            appendLine("            <array>")
            appendLine("                <string>${escapeXml(uti)}</string>")
            appendLine("            </array>")
        } else {
            appendLine("            <key>CFBundleTypeExtensions</key>")
            appendLine("            <array>")
            for (ext in assoc.normalizedExtensions()) {
                appendLine("                <string>${escapeXml(ext)}</string>")
            }
            appendLine("            </array>")
        }
        appendLine("        </dict>")
    }
    appendLine("    </array>")
}

private fun StringBuilder.appendMacOsExportedUtis(associations: List<DesktopFileAssociation>) {
    val exported = associations.filter {
        it.setAsDefault && !it.uti.isNullOrBlank() && it.normalizedExtensions().isNotEmpty()
    }
    if (exported.isEmpty()) return

    appendLine("    <key>UTExportedTypeDeclarations</key>")
    appendLine("    <array>")
    for (assoc in exported) {
        val uti = assoc.uti ?: continue
        appendLine("        <dict>")
        appendLine("            <key>UTTypeIdentifier</key>")
        appendLine("            <string>${escapeXml(uti)}</string>")
        appendLine("            <key>UTTypeDescription</key>")
        appendLine("            <string>${escapeXml(assoc.description)}</string>")
        appendLine("            <key>UTTypeConformsTo</key>")
        appendLine("            <array>")
        for (parent in assoc.utiConformsTo) {
            appendLine("                <string>${escapeXml(parent)}</string>")
        }
        appendLine("            </array>")
        appendLine("            <key>UTTypeTagSpecification</key>")
        appendLine("            <dict>")
        appendLine("                <key>public.filename-extension</key>")
        appendLine("                <array>")
        for (ext in assoc.normalizedExtensions()) {
            appendLine("                    <string>${escapeXml(ext)}</string>")
        }
        appendLine("                </array>")
        appendLine("                <key>public.mime-type</key>")
        appendLine("                <string>${escapeXml(assoc.mimeType.trim().lowercase())}</string>")
        appendLine("            </dict>")
        appendLine("        </dict>")
    }
    appendLine("    </array>")
}

private fun escapeXml(raw: String): String = raw
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

private fun shellQuote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"
