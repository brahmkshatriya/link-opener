package dev.brahmkshatriya.linkopener

private val VALID_SCHEME_REGEX = Regex("^[a-z][a-z0-9+.-]{0,63}$")

/**
 * A single URL or custom-scheme link-handling rule.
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
 * Normalizes and validates RFC 3986 custom URL schemes (lowercase, deduplicated, preserving order).
 */
public fun sanitizeCustomSchemes(rawSchemes: Iterable<String>): List<String> =
    rawSchemes
        .map { it.trim().lowercase() }
        .filter { VALID_SCHEME_REGEX.matches(it) }
        .distinct()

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
    return sha256Hex(payload.encodeToByteArray())
}

private val SHA256_K = intArrayOf(
    0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
    0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
    0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
    0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
    0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
    0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
    0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
    0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
    0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
)

private val HEX_CHARS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

private fun sha256Hex(input: ByteArray): String {
    val bitLen = input.size.toLong() * 8L
    val paddedLen = ((input.size + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLen)
    input.copyInto(padded)
    padded[input.size] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
    }

    val h = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
    )
    val w = IntArray(64)
    var offset = 0
    while (offset < paddedLen) {
        processSha256Block(padded, offset, w, h)
        offset += 64
    }

    val out = CharArray(64)
    for (i in 0 until 8) {
        val word = h[i]
        for (j in 0 until 8) {
            out[i * 8 + j] = HEX_CHARS[(word ushr ((7 - j) * 4)) and 0xF]
        }
    }
    return out.concatToString()
}

private fun processSha256Block(padded: ByteArray, offset: Int, w: IntArray, h: IntArray) {
    for (i in 0 until 16) {
        val idx = offset + i * 4
        w[i] = ((padded[idx].toInt() and 0xFF) shl 24) or
            ((padded[idx + 1].toInt() and 0xFF) shl 16) or
            ((padded[idx + 2].toInt() and 0xFF) shl 8) or
            (padded[idx + 3].toInt() and 0xFF)
    }
    for (i in 16 until 64) {
        val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
        val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
        w[i] = w[i - 16] + s0 + w[i - 7] + s1
    }

    var a = h[0]
    var b = h[1]
    var c = h[2]
    var d = h[3]
    var e = h[4]
    var f = h[5]
    var g = h[6]
    var hh = h[7]

    for (i in 0 until 64) {
        val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
        val ch = (e and f) xor (e.inv() and g)
        val temp1 = hh + s1 + ch + SHA256_K[i] + w[i]
        val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
        val maj = (a and b) xor (a and c) xor (b and c)
        val temp2 = s0 + maj

        hh = g
        g = f
        f = e
        e = d + temp1
        d = c
        c = b
        b = a
        a = temp1 + temp2
    }

    h[0] += a
    h[1] += b
    h[2] += c
    h[3] += d
    h[4] += e
    h[5] += f
    h[6] += g
    h[7] += hh
}
