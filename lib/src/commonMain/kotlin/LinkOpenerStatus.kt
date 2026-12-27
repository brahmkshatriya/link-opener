package dev.brahmkshatriya.linkopener

/**
 * Another installed app currently claiming one or more web link hosts in system link handling.
 *
 * @property packageName Package identifier of the conflicting app.
 * @property label Human-readable application label of the conflicting app.
 */
public data class ConflictingLinkApp(
    public val packageName: String,
    public val label: String,
)

/**
 * Snapshot describing the current state of registered links and custom URL schemes.
 *
 * @property installed Whether link registration / helper is currently installed.
 * @property needsUpdate Whether installing or updating the registration/helper is needed.
 * @property ruleCount Number of canonicalized rules currently synced.
 * @property httpHosts Distinct `http`/`https` hosts declared in the active rules.
 * @property approvedHttpHosts Subset of [httpHosts] currently approved in system settings.
 * @property claimedHttpHosts Subset of unapproved [httpHosts] currently claimed by another app.
 * @property customSchemes Distinct non-HTTP custom schemes registered or declared.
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
