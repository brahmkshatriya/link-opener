package dev.brahmkshatriya.linkopener

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.Volatile

/**
 * Another installed Android app currently claiming one or more web link hosts in system link
 * handling (for example, a verified official app with "Open supported links" enabled).
 *
 * @property packageName Android package name of the conflicting app.
 * @property label Human-readable application label of the conflicting app.
 */
public data class ConflictingLinkApp(
    public val packageName: String,
    public val label: String,
)

/**
 * Snapshot describing the current state of the dynamically generated Android helper APK.
 *
 * @property installed Whether the helper APK (`config.helperPackage`) is currently installed on device.
 * @property needsUpdate Whether installing or updating the helper APK is needed to match the active rules.
 * @property ruleCount Number of canonicalized rules currently synced.
 * @property httpHosts Distinct `http`/`https` hosts declared in the active rules.
 * @property approvedHttpHosts Subset of [httpHosts] currently approved in Android's "Open by default" settings.
 * @property claimedHttpHosts Subset of unapproved [httpHosts] currently claimed by another non-browser app.
 * @property customSchemes Distinct non-HTTP custom schemes declared in the active rules.
 */
public data class LinkOpenerStatus(
    public val installed: Boolean = false,
    public val needsUpdate: Boolean = false,
    public val ruleCount: Int = 0,
    public val httpHosts: List<String> = emptyList(),
    public val approvedHttpHosts: Set<String> = emptySet(),
    public val claimedHttpHosts: Map<String, ConflictingLinkApp> = emptyMap(),
    public val customSchemes: List<String> = emptyList(),
)

/**
 * High-level Android manager that tracks dynamic [LinkRule]s, builds and signs the on-device
 * helper APK using the library's bundled trampoline DEX, launches Android's package installer,
 * and opens Android's "Open by default" settings page for the helper package.
 */
@Suppress("unused")
public class AndroidLinkOpener(
    context: Context,
    public val config: LinkOpenerConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val appContext: Context = context.applicationContext
    private val job = SupervisorJob()
    private val openerScope = CoroutineScope(job + ioDispatcher)
    private val installMutex = Mutex()
    private val _status = MutableStateFlow(LinkOpenerStatus())

    /** Live status of the installed helper APK and approved web link hosts. */
    public val status: StateFlow<LinkOpenerStatus> = _status.asStateFlow()

    @Volatile
    private var currentRules: List<LinkRule>? = null

    /**
     * Canonicalizes [rules] and refreshes [status] against the currently installed helper APK.
     */
    public suspend fun syncRules(rules: List<LinkRule>) {
        val canonical = canonicalizeLinkRules(rules, config.reservedSchemes)
        currentRules = canonical
        withContext(ioDispatcher) {
            refreshInstalledStateInternal(canonical)
        }
    }

    /**
     * Re-queries [PackageManager] for the helper APK and approved web hosts using the last synced rules.
     */
    public fun refreshInstalledState() {
        val rules = currentRules ?: return
        refreshInstalledStateInternal(rules)
    }

    /**
     * Convenience hook for a `BroadcastReceiver` observing `ACTION_PACKAGE_ADDED`/`REPLACED`/`REMOVED`.
     */
    public fun onPackageChanged(packageName: String?) {
        if (packageName == null) return
        val affectsClaimed = _status.value.claimedHttpHosts.values.any { it.packageName == packageName }
        if (packageName == config.helperPackage || affectsClaimed || currentRules?.isNotEmpty() == true) {
            refreshInstalledState()
        }
    }

    /**
     * Generates a freshly v2-signed helper APK matching the last synced rules and launches
     * Android's system package installer to install or update it.
     */
    public suspend fun installOrUpdate(): Result<Unit> = openerScope.async {
        installMutex.withLock {
            try {
                val apkFile = buildAndWriteSignedApk()
                val apkUri = FileProvider.getUriForFile(
                    appContext,
                    config.fileProviderAuthority,
                    apkFile,
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                withContext(Dispatchers.Main) {
                    appContext.startActivity(installIntent)
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }.await()

    /**
     * Opens Android's "Open by default" settings page (API 31+) or App Details page (API < 31)
     * for [LinkOpenerConfig.helperPackage].
     */
    public fun openDefaultLinkSettings(): Result<Unit> =
        openDefaultLinkSettings(config.helperPackage)

    /**
     * Opens Android's "Open by default" settings page (API 31+) or App Details page (API < 31)
     * for [packageName].
     */
    public fun openDefaultLinkSettings(packageName: String): Result<Unit> = runCatching {
        val uri = "package:$packageName".toUri()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, uri)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            appContext.startActivity(intent)
        } catch (_: Throwable) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(fallback)
        }
    }

    /** Cancels pending background installation work. */
    public fun close() {
        job.cancel()
    }

    private fun buildAndWriteSignedApk(): File {
        val rules = currentRules ?: emptyList()
        val installed = readInstalledOpenerState(appContext.packageManager)

        val filesDir = File(appContext.filesDir, config.storageDirName).apply { mkdirs() }
        val keyFile = File(filesDir, "signing.pk8")
        val certFile = File(filesDir, "signing.der")
        val versionFile = File(filesDir, "version.txt")

        val storedVersion = versionFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0
        val nextVersionCode = maxOf((installed?.versionCode ?: 0) + 1, storedVersion + 1, 1)

        val signingKey = LinkOpenerSigningKey.loadOrCreate(
            privateKeyFile = keyFile,
            certFile = certFile,
            commonName = config.helperLabel,
        )
        val dexBytes = appContext.assets.open(config.trampolineDexAssetPath).use { it.readBytes() }
        val apkBytes = LinkOpenerApkBuilder.buildSignedApk(
            config = config,
            rules = rules,
            versionCode = nextVersionCode,
            trampolineDexBytes = dexBytes,
            signingKey = signingKey,
        )

        val cacheDir = File(appContext.cacheDir, config.storageDirName).apply { mkdirs() }
        val apkFile = File(cacheDir, config.apkFileName)
        apkFile.writeBytes(apkBytes)
        versionFile.writeText(nextVersionCode.toString())
        return apkFile
    }

    private fun refreshInstalledStateInternal(rules: List<LinkRule>) {
        val desiredHash = computeLinkRulesHash(rules, config.reservedSchemes)
        val installed = readInstalledOpenerState(appContext.packageManager)

        val httpHosts = rules
            .filter { it.isHttpOrHttps && !it.host.isNullOrBlank() }
            .mapNotNull { it.host }
            .distinct()
        val customSchemes = rules
            .filter { !it.isHttpOrHttps }
            .map { it.scheme }
            .distinct()
        val hostStates = queryHttpHostStates(
            pm = appContext.packageManager,
            rules = rules,
            helperInstalled = installed != null,
        )
        val needsUpdate = if (rules.isEmpty()) {
            installed != null && installed.rulesHash != desiredHash
        } else {
            installed == null || installed.rulesHash != desiredHash
        }

        _status.value = LinkOpenerStatus(
            installed = installed != null,
            needsUpdate = needsUpdate,
            ruleCount = rules.size,
            httpHosts = httpHosts,
            approvedHttpHosts = hostStates.approved,
            claimedHttpHosts = hostStates.claimed,
            customSchemes = customSchemes,
        )
    }

    private data class HttpHostStates(
        val approved: Set<String>,
        val claimed: Map<String, ConflictingLinkApp>,
    )

    private fun queryHttpHostStates(
        pm: PackageManager,
        rules: List<LinkRule>,
        helperInstalled: Boolean,
    ): HttpHostStates {
        val httpRules = rules.filter { it.isHttpOrHttps && !it.host.isNullOrBlank() }
        if (httpRules.isEmpty()) return HttpHostStates(emptySet(), emptyMap())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val approved = if (helperInstalled) {
                httpRules.mapTo(linkedSetOf()) { it.host!!.lowercase() }
            } else {
                emptySet()
            }
            return HttpHostStates(approved = approved, claimed = emptyMap())
        }

        val browserPackages = queryBrowserPackages(pm)
        val labelCache = hashMapOf<String, String>()
        val approved = linkedSetOf<String>()
        val claimed = linkedMapOf<String, ConflictingLinkApp>()

        for ((host, hostRules) in httpRules.groupBy { it.host!!.lowercase() }) {
            val matches = queryHostActivities(pm, host, hostRules)
            if (helperInstalled && matches.any { it.activityInfo?.packageName == config.helperPackage }) {
                approved += host
                continue
            }
            val conflictPkg = findConflictingPackage(matches, browserPackages) ?: continue
            val label = labelCache.getOrPut(conflictPkg) { loadAppLabel(pm, conflictPkg) }
            claimed[host] = ConflictingLinkApp(packageName = conflictPkg, label = label)
        }
        return HttpHostStates(approved = approved, claimed = claimed)
    }

    private fun findConflictingPackage(
        matches: List<ResolveInfo>,
        browserPackages: Set<String>,
    ): String? {
        for (info in matches) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == config.helperPackage || pkg == config.targetPackage || pkg in browserPackages) {
                continue
            }
            val matchCategory = info.match and IntentFilter.MATCH_CATEGORY_MASK
            if (matchCategory >= IntentFilter.MATCH_CATEGORY_HOST) {
                return pkg
            }
        }
        return null
    }

    private fun queryBrowserPackages(pm: PackageManager): Set<String> {
        val probe = Intent(Intent.ACTION_VIEW, "https://example.invalid/".toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return queryDefaultActivities(pm, probe)
            .mapNotNullTo(hashSetOf()) { it.activityInfo?.packageName }
    }

    private fun queryHostActivities(
        pm: PackageManager,
        host: String,
        hostRules: List<LinkRule>,
    ): List<ResolveInfo> {
        val probeHost = if (host.startsWith("*.")) "www.${host.removePrefix("*.")}" else host
        val probeRule = hostRules.firstOrNull { it.scheme.equals("https", ignoreCase = true) }
            ?: hostRules.first()
        val uri = Uri.Builder()
            .scheme(probeRule.scheme)
            .authority(probeHost)
            .path(probeRule.pathPrefix ?: "/")
            .build()
        val probeIntent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        return queryDefaultActivities(pm, probeIntent)
    }

    @Suppress("DEPRECATION")
    private fun queryDefaultActivities(
        pm: PackageManager,
        intent: Intent,
    ): List<ResolveInfo> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION")
    private fun loadAppLabel(pm: PackageManager, packageName: String): String = runCatching {
        val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            pm.getApplicationInfo(packageName, 0)
        }
        pm.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() } ?: packageName
    }.getOrDefault(packageName)

    private data class InstalledOpenerInfo(
        val versionCode: Int,
        val rulesHash: String?,
    )

    @Suppress("DEPRECATION")
    private fun readInstalledOpenerState(pm: PackageManager): InstalledOpenerInfo? = runCatching {
        val flags = PackageManager.GET_META_DATA.toLong()
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(config.helperPackage, PackageManager.PackageInfoFlags.of(flags))
        } else {
            pm.getPackageInfo(config.helperPackage, PackageManager.GET_META_DATA)
        }
        val versionCode = PackageInfoCompat.getLongVersionCode(info).toInt()
        val hash = info.applicationInfo?.metaData?.getString(config.rulesHashMetaKey)
        InstalledOpenerInfo(versionCode = versionCode, rulesHash = hash)
    }.getOrNull()
}
