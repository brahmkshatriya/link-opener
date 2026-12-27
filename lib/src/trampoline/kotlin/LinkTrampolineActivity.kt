package dev.brahmkshatriya.linkopener.trampoline

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle

private const val META_TARGET_PACKAGE = "linkopener.target.package"
private const val META_TARGET_URI_PREFIX = "linkopener.target.uri_prefix"

/**
 * Zero-stdlib trampoline [Activity] compiled directly into the bundled helper `classes.dex`.
 *
 * Reads the target app package and URI prefix from its own generated `AndroidManifest.xml`
 * `<meta-data>` entries so a single pre-compiled DEX works for any host application.
 */
class LinkTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forwardIntent(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        forwardIntent(intent)
        finish()
    }

    private fun forwardIntent(incoming: Intent?) {
        if (incoming == null) return
        val url = extractUrl(incoming) ?: return
        val metaData = readAppMetaData() ?: return
        val uriPrefix = metaData.getString(META_TARGET_URI_PREFIX)
        if (uriPrefix == null || uriPrefix.isEmpty()) return
        val targetPackage = metaData.getString(META_TARGET_PACKAGE)

        @Suppress("AndroidLintUseKtx")
        val targetUri = Uri.parse(uriPrefix + Uri.encode(url))
        if (targetPackage != null && targetPackage.isNotEmpty()) {
            val targeted = Intent(Intent.ACTION_VIEW, targetUri)
            targeted.setPackage(targetPackage)
            targeted.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (tryStartActivity(targeted)) return
        }

        val fallback = Intent(Intent.ACTION_VIEW, targetUri)
        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        tryStartActivity(fallback)
    }

    private fun extractUrl(incoming: Intent): String? {
        val direct = trimAscii(incoming.dataString)
        if (direct != null && direct.isNotEmpty()) return direct
        val shared = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)
        val trimmed = if (shared != null) trimAscii(shared.toString()) else null
        return if (trimmed != null && trimmed.isNotEmpty()) trimmed else null
    }

    @Suppress("DEPRECATION")
    private fun readAppMetaData(): Bundle? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
                )
            } else {
                packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            }
            info.metaData
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryStartActivity(intent: Intent): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun trimAscii(value: String?): String? {
        if (value == null) return null
        var start = 0
        var end = value.length
        while (start < end && value[start] <= ' ') start++
        while (end > start && value[end - 1] <= ' ') end--
        if (start == 0 && end == value.length) return value
        return StringBuilder(end - start).append(value, start, end).toString()
    }
}
