package dev.brahmkshatriya.linkopener

/** Default asset path where this library bundles the compiled zero-stdlib trampoline `classes.dex`. */
public const val DEFAULT_TRAMPOLINE_DEX_ASSET: String = "link-opener/classes.dex"

/** Fully-qualified activity class name inside the bundled trampoline `classes.dex`. */
public const val DEFAULT_TRAMPOLINE_ACTIVITY: String =
    "dev.brahmkshatriya.linkopener.trampoline.LinkTrampolineActivity"

/** Manifest `<meta-data>` key storing the deterministic SHA-256 rules hash in the helper APK. */
public const val DEFAULT_RULES_HASH_META_KEY: String = "linkopener.rules.hash"

/** Manifest `<meta-data>` key storing the host app package name forwarded to by the trampoline. */
public const val META_TARGET_PACKAGE: String = "linkopener.target.package"

/** Manifest `<meta-data>` key storing the URI prefix (e.g. `"myapp://open?url="`) forwarded to by the trampoline. */
public const val META_TARGET_URI_PREFIX: String = "linkopener.target.uri_prefix"

/**
 * Configuration describing the dynamically generated helper APK and the host app it forwards to.
 *
 * @property helperPackage Unique Android application ID of the generated helper APK (e.g. `"com.example.app.linkopener"`).
 * @property helperLabel User-visible app label shown in Android Settings and the system installer.
 * @property targetPackage Android application ID of the host app receiving forwarded links.
 * @property targetUriPrefix Deep-link URI prefix prepended to the URL-encoded incoming URL (e.g. `"echo://open?url="`).
 * @property reservedSchemes Schemes stripped from dynamic rules (e.g. the host app's own deep-link scheme).
 * @property minSdkVersion Minimum Android SDK version declared in the generated helper APK manifest.
 * @property targetSdkVersion Target Android SDK version declared in the generated helper APK manifest.
 * @property trampolineActivity Fully-qualified activity class name inside the trampoline DEX.
 * @property trampolineDexAssetPath Asset path of the pre-compiled trampoline DEX inside the host app's assets.
 * @property rulesHashMetaKey Manifest `<meta-data>` key storing the canonical rules hash.
 * @property fileProviderAuthority [LinkOpenerFileProvider] authority used to serve the generated APK to Android's package installer.
 * @property storageDirName Subdirectory under `context.filesDir` and `context.cacheDir` used for signing keys and cached APKs.
 * @property apkFileName File name written inside `context.cacheDir/<storageDirName>/` when launching the installer.
 */
public data class LinkOpenerConfig(
    public val helperPackage: String,
    public val helperLabel: String,
    public val targetPackage: String,
    public val targetUriPrefix: String,
    public val reservedSchemes: Set<String> = emptySet(),
    public val minSdkVersion: Int = 24,
    public val targetSdkVersion: Int = 34,
    public val trampolineActivity: String = DEFAULT_TRAMPOLINE_ACTIVITY,
    public val trampolineDexAssetPath: String = DEFAULT_TRAMPOLINE_DEX_ASSET,
    public val rulesHashMetaKey: String = DEFAULT_RULES_HASH_META_KEY,
    public val fileProviderAuthority: String = "$targetPackage.linkopener.fileprovider",
    public val storageDirName: String = "link-opener",
    public val apkFileName: String = "link-opener.apk",
) {
    init {
        require(helperPackage.isNotBlank()) { "helperPackage must not be blank" }
        require(helperLabel.isNotBlank()) { "helperLabel must not be blank" }
        require(targetPackage.isNotBlank()) { "targetPackage must not be blank" }
        require(targetUriPrefix.isNotBlank()) { "targetUriPrefix must not be blank" }
        require(minSdkVersion >= 1) { "minSdkVersion must be >= 1" }
        require(targetSdkVersion >= minSdkVersion) { "targetSdkVersion must be >= minSdkVersion" }
    }
}
