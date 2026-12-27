package dev.brahmkshatriya.linkopener

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LinkRuleTest {

    @Test
    fun linkRuleMatchingAndCanonicalizationWork() {
        val exactRule = LinkRule("https", "open.spotify.com", "/track/")
        assertTrue(exactRule.matches("HTTPS://Open.Spotify.Com/track/abc123?si=foo"))
        assertTrue(exactRule.matches("https://open.spotify.com:443/track/abc123"))
        assertFalse(exactRule.matches("http://open.spotify.com/track/abc123"))
        assertFalse(exactRule.matches("https://open.spotify.com/album/abc123"))
        assertFalse(exactRule.matches("https://evilopen.spotify.com/track/abc123"))

        val wildcardRule = LinkRule("https", "*.soundcloud.com")
        assertTrue(wildcardRule.matches("https://m.soundcloud.com/artist/song"))
        assertFalse(wildcardRule.matches("https://soundcloud.com/artist/song"))

        val customHostless = LinkRule("soundcloud")
        assertTrue(customHostless.matches("soundcloud://tracks/12345"))
        assertTrue(customHostless.matches("soundcloud:tracks:12345"))
        assertFalse(customHostless.matches("https://soundcloud.com/tracks/12345"))

        val canonical = canonicalizeLinkRules(
            rules = listOf(
                LinkRule("ECHO", "open"),
                LinkRule("https", "*"),
                LinkRule("HTTPS", "Example.COM", "album/"),
                LinkRule("https", "example.com", "/album/"),
                LinkRule("custom", "host"),
            ),
            reservedSchemes = setOf("echo"),
        )
        assertEquals(
            listOf(
                LinkRule("custom", "host", null),
                LinkRule("https", "example.com", "/album/"),
            ),
            canonical,
        )
    }

    @Test
    fun sanitizeCustomSchemesFiltersInvalidEntries() {
        assertEquals(
            listOf("echo", "soundcloud", "my-app+1.0"),
            sanitizeCustomSchemes(
                listOf(" ECHO ", "soundcloud", "1invalid", "bad scheme", "my-app+1.0", "echo"),
            ),
        )
    }

    @Test
    fun computeLinkRulesHashIsDeterministic() {
        val rules = listOf(
            LinkRule("https", "soundcloud.com"),
            LinkRule("soundcloud"),
        )
        val hashA = computeLinkRulesHash(rules)
        val hashB = computeLinkRulesHash(rules.reversed())
        assertEquals(64, hashA.length)
        assertEquals(hashA, hashB)
        assertNotEquals(hashA, computeLinkRulesHash(listOf(LinkRule("spotify"))))
        // Empty payload SHA-256 = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            computeLinkRulesHash(emptyList()),
        )
    }
}
