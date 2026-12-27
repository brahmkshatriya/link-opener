package dev.brahmkshatriya.linkopener

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Describes a file type association to register with the host desktop OS.
 *
 * @property extensions Lowercase file extensions without leading dots (e.g., `listOf("ewasm", "eso")`).
 * @property mimeType Primary MIME type (e.g., `"application/x-echo-extension"`).
 * @property description Human-readable type description shown by the OS.
 * @property additionalMimeTypes Extra MIME types to advertise in Linux `.desktop` files (e.g., `"audio/flac"`).
 * @property uti Uniform Type Identifier for macOS (e.g., `"dev.brahmkshatriya.echo.extension"` or `"public.audio"`).
 * @property utiConformsTo Parent UTIs exported on macOS when [setAsDefault] is `true`.
 * @property setAsDefault Whether to register this app as the default owner/handler (true for app-owned formats like `.ewasm`; false for general formats like audio files so the user's default player is not hijacked).
 */
public data class DesktopFileAssociation(
    public val extensions: List<String>,
    public val mimeType: String,
    public val description: String,
    public val additionalMimeTypes: List<String> = emptyList(),
    public val uti: String? = null,
    public val utiConformsTo: List<String> = listOf("public.data", "public.zip-archive"),
    public val setAsDefault: Boolean = true,
) {
    init {
        require(mimeType.isNotBlank()) { "mimeType must not be blank" }
        require(description.isNotBlank()) { "description must not be blank" }
    }

    /** Normalized lowercase extensions without leading dots. */
    public fun normalizedExtensions(): List<String> =
        extensions
            .map { it.trim().trimStart('.').lowercase() }
            .filter { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '_' } }
            .distinct()

    /** Normalized primary + additional MIME types. */
    public fun allMimeTypes(): List<String> =
        (listOf(mimeType) + additionalMimeTypes)
            .map { it.trim().lowercase() }
            .filter(String::isNotEmpty)
            .distinct()
}

/**
 * Configuration describing how custom URL schemes and file associations are registered on desktop
 * operating systems (Linux `.desktop` + `xdg-mime` + shared-mime-info, macOS LaunchServices helper `.app`,
 * Windows Registry `HKCU\Software\Classes`).
 */
public data class DesktopLinkOpenerConfig(
    public val appName: String,
    public val appId: String,
    public val appComment: String = "",
    public val desktopCategories: String = "Utility;",
    public val macOsBundleId: String = "dev.brahmkshatriya.$appId.linkopener",
    public val macOsBundleName: String = "$appName Link Opener",
    public val macOsExecutableName: String = "$appId-link-opener",
    public val macOsAppSupportDirName: String = appName,
    public val alwaysRegisteredSchemes: List<String> = emptyList(),
    public val reservedSchemes: Set<String> = emptySet(),
    public val fileAssociations: List<DesktopFileAssociation> = emptyList(),
    public val stateFilePath: String? = null,
) {
    init {
        require(appName.isNotBlank()) { "appName must not be blank" }
        require(appId.isNotBlank()) { "appId must not be blank" }
    }
}

/**
 * Desktop manager that registers custom URL schemes (`scheme://`) and file associations
 * with the host desktop OS (Linux, macOS, Windows) and publishes live registration [status].
 *
 * Desktop OS integration only registers non-HTTP custom schemes (never `http`/`https`).
 */
public class DesktopLinkOpener(
    public val config: DesktopLinkOpenerConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val initialSchemes = sanitizeCustomSchemes(config.alwaysRegisteredSchemes)
    private val _status = MutableStateFlow(
        LinkOpenerStatus(
            installed = true,
            needsUpdate = false,
            customSchemes = initialSchemes,
        ),
    )

    /** Live status of the active desktop scheme registrations. */
    public val status: StateFlow<LinkOpenerStatus> = _status.asStateFlow()

    @Volatile
    private var lastSyncedSchemes: List<String>? = null

    /**
     * Canonicalizes [rules], registers any non-HTTP custom schemes alongside
     * [DesktopLinkOpenerConfig.alwaysRegisteredSchemes] and [DesktopLinkOpenerConfig.fileAssociations],
     * and updates [status].
     */
    public suspend fun syncRules(rules: List<LinkRule>) {
        val canonical = canonicalizeLinkRules(rules, config.reservedSchemes)
        val customSchemes = canonical
            .filter { !it.isHttpOrHttps }
            .map { it.scheme }
        val schemesToRegister = sanitizeCustomSchemes(config.alwaysRegisteredSchemes + customSchemes)

        if (schemesToRegister != lastSyncedSchemes) {
            withContext(ioDispatcher) {
                registerDesktopSchemes(config, schemesToRegister)
            }
            lastSyncedSchemes = schemesToRegister
        }

        _status.value = LinkOpenerStatus(
            installed = true,
            needsUpdate = false,
            ruleCount = canonical.size,
            httpHosts = emptyList(),
            customSchemes = schemesToRegister,
        )
    }

    /**
     * Registers [schemes] directly (merged with [DesktopLinkOpenerConfig.alwaysRegisteredSchemes])
     * and updates [status].
     */
    public suspend fun registerSchemes(schemes: Iterable<String>) {
        val rules = sanitizeCustomSchemes(schemes)
            .filter { it != "http" && it != "https" }
            .map { LinkRule(scheme = it) }
        syncRules(rules)
    }
}

internal expect fun registerDesktopSchemes(
    config: DesktopLinkOpenerConfig,
    schemes: List<String>,
)
