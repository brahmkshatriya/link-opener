# Link Opener

[![Maven Central](https://img.shields.io/maven-central/v/dev.brahmkshatriya.linkopener/lib?label=Maven%20Central)](https://central.sonatype.com/artifact/dev.brahmkshatriya.linkopener/lib)
[![CI](https://github.com/brahmkshatriya/link-opener/actions/workflows/ci.yml/badge.svg)](https://github.com/brahmkshatriya/link-opener/actions/workflows/ci.yml)
[![Publish](https://github.com/brahmkshatriya/link-opener/actions/workflows/publish.yml/badge.svg)](https://github.com/brahmkshatriya/link-opener/actions/workflows/publish.yml)

Reusable Android library for dynamically registering URL & custom-scheme intent filters at runtime by generating, APK-v2-signing, and installing a lightweight on-device trampoline helper APK.

## How it works

1. The library AAR bundles a pre-compiled, zero-stdlib `LinkTrampolineActivity` (`assets/link-opener/classes.dex`) that reads its target host app package and URI prefix from its own generated `AndroidManifest.xml` `<meta-data>`.
2. At runtime, `AndroidLinkOpener` builds an aligned binary `AndroidManifest.xml` containing `<intent-filter>` entries for your dynamic `LinkRule` list, signs the helper APK in memory using APK Signature Scheme v2 with a persistent on-device RSA-2048 key (`LinkOpenerSigningKey`), and launches Android's package installer via the library's bundled `LinkOpenerFileProvider`.
3. When Android routes a matching URL or custom scheme to the helper APK, `LinkTrampolineActivity` forwards it directly to `<targetUriPrefix><urlEncodedIncomingUrl>` on your host app and finishes immediately.

## Installation

Add `mavenCentral()` and `google()` to your dependency repositories, then add the library using the version shown in the Maven Central badge:

```kotlin
dependencies {
    implementation("dev.brahmkshatriya.linkopener:lib:<version>")
}
```

## Usage

Ensure your app manifest declares `REQUEST_INSTALL_PACKAGES` (and `<queries><package android:name="com.example.app.linkopener" /></queries>` or `QUERY_ALL_PACKAGES`), plus an `<intent-filter>` handling your `targetUriPrefix` scheme (e.g. `myapp://open?url=...`).

```kotlin
val linkOpener = AndroidLinkOpener(
    context = applicationContext,
    config = LinkOpenerConfig(
        helperPackage = "com.example.app.linkopener",
        helperLabel = "MyApp Link Opener",
        targetPackage = packageName,
        targetUriPrefix = "myapp://open?url=",
        reservedSchemes = setOf("myapp"),
    ),
)

linkOpener.syncRules(
    listOf(
        LinkRule(scheme = "https", host = "soundcloud.com"),
        LinkRule(scheme = "soundcloud"),
    ),
)
linkOpener.installOrUpdate()
```

## License

[Apache License 2.0](LICENSE).
