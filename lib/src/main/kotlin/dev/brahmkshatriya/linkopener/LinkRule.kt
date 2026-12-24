package dev.brahmkshatriya.linkopener

import java.security.MessageDigest

/**
 * A single URL or custom-scheme intent-filter rule handled by the generated helper APK.
 *
 * @property scheme URL scheme (normalized lowercase, e.g., `"https"`, `"soundcloud"`).
 * @property host Optional authority host (exact like `"open.spotify.com"` or wildcard `"*.soundcloud.com"`).
 * @property pathPrefix Optional path prefix normalized to start with `'/'` (e.g., `"/track/"`).
 */
public data class LinkRule(
    public val scheme: String,
    public val host: String? = null,
    public val pathPrefix: String? = null,
) {
    /** Whether this rule targets `http` or `https` web links. */
    public val isHttpOrHttps: Boolean
        get() = scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)

    /**
     * Returns a normalized copy of this rule, or `null` if invalid or excluded by [reservedSchemes].
     */
    public fun normalized(reservedSchemes: Set<String> = emptySet()): LinkRule? {
        val cleanScheme = scheme.trim().lowercase()
        if (cleanScheme.isEmpty()) return null
        if (reservedSchemes.any { it.equals(cleanScheme, ignoreCase = true) }) return null
        val cleanHost = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if ((cleanScheme == "http" || cleanScheme == "https") && (cleanHost == null || cleanHost == "*")) {
            return null
        }
        val cleanPrefix = pathPrefix?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            if (raw.startsWith('/')) raw else "/$raw"
        }
        return LinkRule(
            scheme = cleanScheme,
            host = cleanHost,
            pathPrefix = cleanPrefix,
        )
    }

    /** Returns whether [url] matches this rule's scheme, host, and path prefix. */
    public fun matches(url: String, reservedSchemes: Set<String> = emptySet()): Boolean {
        val rule = normalized(reservedSchemes) ?: return false
        val colonIdx = url.indexOf(':')
        if (colonIdx <= 0) return false
        val urlScheme = url.substring(0, colonIdx).trim().lowercase()
        if (urlScheme != rule.scheme) return false

        val afterColon = url.substring(colonIdx + 1)
        if (!afterColon.startsWith("//")) {
            return matchesSchemeOnlyRest(rule, afterColon)
        }
        return matchesAuthorityUrl(rule, afterColon.substring(2))
    }

    private fun matchesSchemeOnlyRest(rule: LinkRule, afterColon: String): Boolean {
        if (rule.host != null) return false
        val rawPath = afterColon.substringBefore('?').substringBefore('#')
        val path = if (rawPath.startsWith('/')) rawPath else "/$rawPath"
        return rule.pathPrefix == null || path.startsWith(rule.pathPrefix)
    }

    private fun matchesAuthorityUrl(rule: LinkRule, rawAuthorityAndRest: String): Boolean {
        val slashIdx = rawAuthorityAndRest.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (slashIdx >= 0) rawAuthorityAndRest.substring(0, slashIdx) else rawAuthorityAndRest
        val urlHost = extractHost(authority)
        if (!matchesHost(rule.host, urlHost)) return false

        val expectedPrefix = rule.pathPrefix ?: return true
        val rest = if (slashIdx >= 0) rawAuthorityAndRest.substring(slashIdx) else "/"
        val path = rest.substringBefore('?').substringBefore('#').ifEmpty { "/" }
        return path.startsWith(expectedPrefix)
    }

    private fun extractHost(authority: String): String {
        val hostPort = authority.substringAfterLast('@')
        val rawHost = if (hostPort.startsWith('[')) {
            hostPort.substringBefore(']').removePrefix("[")
        } else {
            hostPort.substringBefore(':')
        }
        return rawHost.trim().lowercase()
    }

    private fun matchesHost(expectedHost: String?, actualHost: String): Boolean {
        if (expectedHost == null) return true
        if (expectedHost.startsWith("*.")) {
            val suffix = expectedHost.removePrefix("*")
            return actualHost.endsWith(suffix) && actualHost.length > suffix.length
        }
        return actualHost == expectedHost
    }
}

/**
 * Canonicalizes, deduplicates, and deterministically sorts [LinkRule] entries.
 */
public fun canonicalizeLinkRules(
    rules: Iterable<LinkRule>,
    reservedSchemes: Set<String> = emptySet(),
): List<LinkRule> =
    rules.mapNotNull { it.normalized(reservedSchemes) }
        .distinct()
        .sortedWith(compareBy({ it.scheme }, { it.host.orEmpty() }, { it.pathPrefix.orEmpty() }))

/**
 * Computes a deterministic SHA-256 hex digest representing the canonicalized [LinkRule] set.
 */
public fun computeLinkRulesHash(
    rules: Iterable<LinkRule>,
    reservedSchemes: Set<String> = emptySet(),
): String {
    val canonical = canonicalizeLinkRules(rules, reservedSchemes)
    val payload = canonical.joinToString("\n") { rule ->
        "${rule.scheme}|${rule.host.orEmpty()}|${rule.pathPrefix.orEmpty()}"
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
