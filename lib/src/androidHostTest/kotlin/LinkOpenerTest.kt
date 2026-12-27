package dev.brahmkshatriya.linkopener

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LinkOpenerTest {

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
    fun bundledTrampolineDexHasNoKotlinStdlibDependencies() {
        val dexPath = System.getProperty("linkopener.trampoline.dex")
        val dexFile = dexPath?.let(::File)?.takeIf { it.isFile }
            ?: error("Missing linkopener.trampoline.dex system property")
        val dexBytes = dexFile.readBytes()
        assertTrue(dexBytes.size > 112, "DEX file is unexpectedly small: ${dexBytes.size}")
        assertEquals("dex\n", String(dexBytes, 0, 4, Charsets.US_ASCII))

        val dexAscii = String(dexBytes, Charsets.ISO_8859_1)
        assertTrue(
            dexAscii.contains("Ldev/brahmkshatriya/linkopener/trampoline/LinkTrampolineActivity;"),
            "Compiled DEX must contain LinkTrampolineActivity",
        )
        assertTrue(dexAscii.contains(META_TARGET_PACKAGE), "Compiled DEX must reference $META_TARGET_PACKAGE")
        assertTrue(dexAscii.contains(META_TARGET_URI_PREFIX), "Compiled DEX must reference $META_TARGET_URI_PREFIX")
        val kotlinDescriptors = Regex("Lkotlin/[^;]+;").findAll(dexAscii).map { it.value }.toSet()
        assertEquals(
            emptySet(),
            kotlinDescriptors - "Lkotlin/Metadata;",
            "Zero-stdlib trampoline DEX must not reference kotlin.* runtime classes: $kotlinDescriptors",
        )
    }

    @Test
    fun generatedSignedApkPassesAapt2AndApksigner() {
        val config = LinkOpenerConfig(
            helperPackage = "com.example.host.linkopener",
            helperLabel = "Example Link Opener",
            targetPackage = "com.example.host",
            targetUriPrefix = "exampleapp://open?url=",
            reservedSchemes = setOf("exampleapp"),
        )
        val rulesA = listOf(
            LinkRule("https", "soundcloud.com"),
            LinkRule("https", "on.soundcloud.com", "/track"),
            LinkRule("soundcloud"),
        )
        val rulesB = listOf(
            LinkRule("https", "open.spotify.com", "/track"),
            LinkRule("spotify"),
        )
        assertNotEquals(
            computeLinkRulesHash(rulesA, config.reservedSchemes),
            computeLinkRulesHash(rulesB, config.reservedSchemes),
        )
        assertEquals(
            computeLinkRulesHash(rulesA, config.reservedSchemes),
            computeLinkRulesHash(rulesA.reversed(), config.reservedSchemes),
        )

        val tempDir = Files.createTempDirectory("link-opener-test").toFile()
        try {
            val key = LinkOpenerSigningKey.loadOrCreate(
                privateKeyFile = File(tempDir, "key.pk8"),
                certFile = File(tempDir, "cert.der"),
                commonName = config.helperLabel,
            )
            val reloadedKey = LinkOpenerSigningKey.loadOrCreate(
                privateKeyFile = File(tempDir, "key.pk8"),
                certFile = File(tempDir, "cert.der"),
                commonName = config.helperLabel,
            )
            assertEquals(key.certificate, reloadedKey.certificate)

            val dexFile = System.getProperty("linkopener.trampoline.dex")?.let(::File)
                ?.takeIf { it.isFile }
                ?: error("Missing linkopener.trampoline.dex system property")
            val apkBytes = LinkOpenerApkBuilder.buildSignedApk(
                config = config,
                rules = rulesA,
                versionCode = 7,
                trampolineDexBytes = dexFile.readBytes(),
                signingKey = reloadedKey,
            )
            val apkFile = File(tempDir, "helper.apk")
            apkFile.writeBytes(apkBytes)

            val buildTools = resolveBuildToolsDir() ?: return
            verifyWithSdkTools(buildTools, apkFile, config, rulesA)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun verifyWithSdkTools(
        buildTools: File,
        apkFile: File,
        config: LinkOpenerConfig,
        rules: List<LinkRule>,
    ) {
        val verifyOut = runTool(
            File(buildTools, "apksigner").absolutePath,
            "verify",
            "--verbose",
            apkFile.absolutePath,
        )
        assertTrue(
            verifyOut.contains("Verified using v2 scheme (APK Signature Scheme v2): true"),
            verifyOut,
        )

        val badgingOut = runTool(
            File(buildTools, "aapt2").absolutePath,
            "dump",
            "badging",
            apkFile.absolutePath,
        )
        assertTrue(badgingOut.contains("package: name='${config.helperPackage}'"), badgingOut)
        assertTrue(badgingOut.contains("versionCode='7'"), badgingOut)
        assertTrue(
            badgingOut.contains("application-label:'${config.helperLabel}'") ||
                badgingOut.contains("application: label='${config.helperLabel}'"),
            badgingOut,
        )

        val xmlOut = runTool(
            File(buildTools, "aapt2").absolutePath,
            "dump",
            "xmltree",
            "--file",
            "AndroidManifest.xml",
            apkFile.absolutePath,
        )
        assertTrue(xmlOut.contains(config.trampolineActivity), xmlOut)
        assertTrue(xmlOut.contains(computeLinkRulesHash(rules, config.reservedSchemes)), xmlOut)
        assertTrue(xmlOut.contains(config.targetPackage), xmlOut)
        assertTrue(xmlOut.contains(config.targetUriPrefix), xmlOut)
        assertTrue(xmlOut.contains("soundcloud.com"), xmlOut)
        assertTrue(xmlOut.contains("/track"), xmlOut)
    }

    private fun resolveBuildToolsDir(): File? {
        val sdkHome = System.getProperty("linkopener.android.sdk")
            ?: System.getenv("ANDROID_HOME")
            ?: System.getenv("ANDROID_SDK_ROOT")
            ?: return null
        return File(sdkHome, "build-tools")
            .listFiles()
            ?.filter { it.isDirectory && File(it, "apksigner").exists() && File(it, "aapt2").exists() }
            ?.maxByOrNull { it.name }
    }

    private fun runTool(vararg cmd: String): String {
        val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
        val javaHome = System.getProperty("java.home")
        if (!javaHome.isNullOrBlank()) {
            val javaBin = File(javaHome, "bin").absolutePath
            val currentPath = pb.environment()["PATH"].orEmpty()
            pb.environment()["JAVA_HOME"] = javaHome
            pb.environment()["PATH"] =
                if (currentPath.isEmpty()) javaBin else "$javaBin${File.pathSeparator}$currentPath"
        }
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val exit = proc.waitFor()
        assertEquals(0, exit, "Command ${cmd.joinToString(" ")} failed ($exit):\n$output")
        return output
    }
}
