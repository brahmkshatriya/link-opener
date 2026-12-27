package dev.brahmkshatriya.linkopener

import androidx.core.content.FileProvider

/**
 * Dedicated [FileProvider] subclass registered by `link-opener`'s manifest so consumers do not
 * need to configure a `FileProvider` or collide with their own app `FileProvider` declarations.
 */
public class LinkOpenerFileProvider : FileProvider()
