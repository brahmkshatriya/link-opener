package dev.brahmkshatriya.linkopener

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.Signature
import java.util.zip.CRC32

/**
 * Builds an APK Signature Scheme v2 signed helper APK entirely in memory, combining a compiled
 * trampoline `classes.dex` with a binary `AndroidManifest.xml` declaring `<intent-filter>` entries
 * for all canonicalized [LinkRule]s and `<meta-data>` describing the forwarding target.
 */
public object LinkOpenerApkBuilder {
    /**
     * Generates a signed APK byte array for [config] and [rules] at [versionCode].
     */
    public fun buildSignedApk(
        config: LinkOpenerConfig,
        rules: List<LinkRule>,
        versionCode: Int,
        trampolineDexBytes: ByteArray,
        signingKey: LinkOpenerSigningKey,
    ): ByteArray {
        require(versionCode >= 1) { "versionCode must be >= 1" }
        require(trampolineDexBytes.isNotEmpty()) { "trampolineDexBytes must not be empty" }
        val canonicalRules = canonicalizeLinkRules(rules, config.reservedSchemes)
        val rulesHash = computeLinkRulesHash(canonicalRules, config.reservedSchemes)
        val manifestBytes = BinaryManifestEncoder.encode(
            config = config,
            rules = canonicalRules,
            rulesHash = rulesHash,
            versionCode = versionCode,
        )
        val unsignedZip = buildAlignedStoredZip(
            entries = listOf(
                ZipInputEntry("AndroidManifest.xml", manifestBytes),
                ZipInputEntry("classes.dex", trampolineDexBytes),
            ),
        )
        return signApkV2(unsignedZip, signingKey)
    }
}

private object BinaryManifestEncoder {
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_NAMESPACE_TYPE = 0x0100
    private const val RES_XML_END_NAMESPACE_TYPE = 0x0101
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103

    private const val TYPE_REFERENCE = 0x01
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_BOOLEAN = 0x12

    private const val THEME_TRANSLUCENT_NO_TITLE_BAR = 0x01030010

    private class ResAttr(val name: String, val resId: Int)

    private class PoolChunks(val poolChunk: ByteArray, val resMapChunk: ByteArray)

    // Attribute names paired with their exact android.R.attr.* resource IDs (sorted by resId ascending).
    private val RES_ATTRS = listOf(
        ResAttr("theme", 0x01010000),
        ResAttr("label", 0x01010001),
        ResAttr("name", 0x01010003),
        ResAttr("hasCode", 0x0101000C),
        ResAttr("exported", 0x01010010),
        ResAttr("excludeFromRecents", 0x01010017),
        ResAttr("value", 0x01010024),
        ResAttr("scheme", 0x01010027),
        ResAttr("host", 0x01010028),
        ResAttr("pathPrefix", 0x0101002B),
        ResAttr("minSdkVersion", 0x0101020C),
        ResAttr("versionCode", 0x0101021B),
        ResAttr("versionName", 0x0101021C),
        ResAttr("noHistory", 0x0101022D),
        ResAttr("targetSdkVersion", 0x01010270),
    )

    private val RES_ATTR_INDEX = RES_ATTRS.mapIndexed { idx, attr -> attr.name to idx }.toMap()

    private class StringPoolBuilder {
        private val strings = mutableListOf<String>()
        private val indexMap = linkedMapOf<String, Int>()

        init {
            // Indices 0 until RES_ATTRS.size MUST stay aligned 1:1 with RES_XML_RESOURCE_MAP_TYPE.
            for (attr in RES_ATTRS) {
                addFixed(attr.name)
            }
        }

        private fun addFixed(s: String): Int {
            val idx = strings.size
            strings += s
            indexMap[s] = idx
            return idx
        }

        fun intern(s: String): Int = indexMap[s] ?: addFixed(s)

        fun buildChunks(): PoolChunks {
            val strData = ByteArrayOutputStream()
            val offsets = IntArray(strings.size)
            for (i in strings.indices) {
                offsets[i] = strData.size()
                val chars = strings[i].toCharArray()
                writeUtf16Length(strData, chars.size)
                for (ch in chars) {
                    writeLe16(strData, ch.code)
                }
                writeLe16(strData, 0)
            }
            while (strData.size() % 4 != 0) {
                strData.write(0)
            }

            val headerSize = 28
            val stringsStart = headerSize + strings.size * 4
            val poolChunkSize = stringsStart + strData.size()
            val pool = ByteArrayOutputStream(poolChunkSize)
            writeLe16(pool, RES_STRING_POOL_TYPE)
            writeLe16(pool, headerSize)
            writeLe32(pool, poolChunkSize)
            writeLe32(pool, strings.size)
            writeLe32(pool, 0) // styleCount
            writeLe32(pool, 0) // flags: UTF-16LE
            writeLe32(pool, stringsStart)
            writeLe32(pool, 0) // stylesStart
            for (off in offsets) {
                writeLe32(pool, off)
            }
            pool.write(strData.toByteArray())

            val mapChunkSize = 8 + RES_ATTRS.size * 4
            val resMap = ByteArrayOutputStream(mapChunkSize)
            writeLe16(resMap, RES_XML_RESOURCE_MAP_TYPE)
            writeLe16(resMap, 8)
            writeLe32(resMap, mapChunkSize)
            for (attr in RES_ATTRS) {
                writeLe32(resMap, attr.resId)
            }

            return PoolChunks(pool.toByteArray(), resMap.toByteArray())
        }

        private fun writeUtf16Length(out: ByteArrayOutputStream, len: Int) {
            if (len > 0x7FFF) {
                writeLe16(out, 0x8000 or (len ushr 16))
                writeLe16(out, len and 0xFFFF)
            } else {
                writeLe16(out, len)
            }
        }
    }

    private class XmlAttr(
        val nsIdx: Int,
        val nameIdx: Int,
        val rawValueIdx: Int,
        val dataType: Int,
        val data: Int,
        val sortKey: Int,
    )

    private class XmlWriter(
        private val pool: StringPoolBuilder,
        private val prefixIdx: Int,
        private val nsIdx: Int,
    ) {
        private val body = ByteArrayOutputStream()
        private var line = 1

        fun androidAttrStr(attrName: String, value: String): XmlAttr {
            val nameIdx = RES_ATTR_INDEX.getValue(attrName)
            val valIdx = pool.intern(value)
            return XmlAttr(nsIdx, nameIdx, valIdx, TYPE_STRING, valIdx, RES_ATTRS[nameIdx].resId)
        }

        fun androidAttrInt(attrName: String, value: Int): XmlAttr {
            val nameIdx = RES_ATTR_INDEX.getValue(attrName)
            return XmlAttr(nsIdx, nameIdx, -1, TYPE_INT_DEC, value, RES_ATTRS[nameIdx].resId)
        }

        fun androidAttrBool(attrName: String, value: Boolean): XmlAttr {
            val nameIdx = RES_ATTR_INDEX.getValue(attrName)
            return XmlAttr(nsIdx, nameIdx, -1, TYPE_INT_BOOLEAN, if (value) -1 else 0, RES_ATTRS[nameIdx].resId)
        }

        fun androidAttrRef(attrName: String, refId: Int): XmlAttr {
            val nameIdx = RES_ATTR_INDEX.getValue(attrName)
            return XmlAttr(nsIdx, nameIdx, -1, TYPE_REFERENCE, refId, RES_ATTRS[nameIdx].resId)
        }

        fun plainAttrStr(attrName: String, value: String): XmlAttr {
            val nameIdx = pool.intern(attrName)
            val valIdx = pool.intern(value)
            return XmlAttr(-1, nameIdx, valIdx, TYPE_STRING, valIdx, Int.MAX_VALUE)
        }

        fun startNs() {
            writeLe16(body, RES_XML_START_NAMESPACE_TYPE)
            writeLe16(body, 16)
            writeLe32(body, 24)
            writeLe32(body, line++)
            writeLe32(body, -1)
            writeLe32(body, prefixIdx)
            writeLe32(body, nsIdx)
        }

        fun endNs() {
            writeLe16(body, RES_XML_END_NAMESPACE_TYPE)
            writeLe16(body, 16)
            writeLe32(body, 24)
            writeLe32(body, line++)
            writeLe32(body, -1)
            writeLe32(body, prefixIdx)
            writeLe32(body, nsIdx)
        }

        fun startElem(tag: String, attrs: List<XmlAttr>) {
            val tagIdx = pool.intern(tag)
            val sorted = attrs.sortedBy { it.sortKey }
            val chunkSize = 36 + sorted.size * 20
            writeLe16(body, RES_XML_START_ELEMENT_TYPE)
            writeLe16(body, 16)
            writeLe32(body, chunkSize)
            writeLe32(body, line++)
            writeLe32(body, -1) // comment
            writeLe32(body, -1) // ns
            writeLe32(body, tagIdx)
            writeLe16(body, 0x14) // attributeStart
            writeLe16(body, 0x14) // attributeSize
            writeLe16(body, sorted.size)
            writeLe16(body, 0) // idIndex
            writeLe16(body, 0) // classIndex
            writeLe16(body, 0) // styleIndex
            for (attr in sorted) {
                writeLe32(body, attr.nsIdx)
                writeLe32(body, attr.nameIdx)
                writeLe32(body, attr.rawValueIdx)
                writeLe16(body, 8) // TypedValue.size
                body.write(0) // res0
                body.write(attr.dataType)
                writeLe32(body, attr.data)
            }
        }

        fun endElem(tag: String) {
            val tagIdx = pool.intern(tag)
            writeLe16(body, RES_XML_END_ELEMENT_TYPE)
            writeLe16(body, 16)
            writeLe32(body, 24)
            writeLe32(body, line++)
            writeLe32(body, -1)
            writeLe32(body, -1)
            writeLe32(body, tagIdx)
        }

        fun metaData(name: String, value: String) {
            startElem(
                "meta-data",
                listOf(
                    androidAttrStr("name", name),
                    androidAttrStr("value", value),
                ),
            )
            endElem("meta-data")
        }

        fun intentFilter(rule: LinkRule) {
            startElem("intent-filter", emptyList())
            startElem("action", listOf(androidAttrStr("name", "android.intent.action.VIEW")))
            endElem("action")
            startElem("category", listOf(androidAttrStr("name", "android.intent.category.DEFAULT")))
            endElem("category")
            startElem("category", listOf(androidAttrStr("name", "android.intent.category.BROWSABLE")))
            endElem("category")
            val dataAttrs = buildList {
                add(androidAttrStr("scheme", rule.scheme))
                rule.host?.let { add(androidAttrStr("host", it)) }
                rule.pathPrefix?.let { add(androidAttrStr("pathPrefix", it)) }
            }
            startElem("data", dataAttrs)
            endElem("data")
            endElem("intent-filter")
        }

        fun toByteArray(): ByteArray = body.toByteArray()
    }

    fun encode(
        config: LinkOpenerConfig,
        rules: List<LinkRule>,
        rulesHash: String,
        versionCode: Int,
    ): ByteArray {
        val pool = StringPoolBuilder()
        val writer = XmlWriter(
            pool = pool,
            prefixIdx = pool.intern("android"),
            nsIdx = pool.intern(ANDROID_NS),
        )

        writer.startNs()
        writer.startElem(
            "manifest",
            listOf(
                writer.androidAttrInt("versionCode", versionCode),
                writer.androidAttrStr("versionName", "1.0.$versionCode"),
                writer.plainAttrStr("package", config.helperPackage),
            ),
        )

        writer.startElem(
            "uses-sdk",
            listOf(
                writer.androidAttrInt("minSdkVersion", config.minSdkVersion),
                writer.androidAttrInt("targetSdkVersion", config.targetSdkVersion),
            ),
        )
        writer.endElem("uses-sdk")

        writer.startElem(
            "application",
            listOf(
                writer.androidAttrStr("label", config.helperLabel),
                writer.androidAttrBool("hasCode", true),
            ),
        )

        writer.metaData(config.rulesHashMetaKey, rulesHash)
        writer.metaData(META_TARGET_PACKAGE, config.targetPackage)
        writer.metaData(META_TARGET_URI_PREFIX, config.targetUriPrefix)

        writer.startElem(
            "activity",
            listOf(
                writer.androidAttrRef("theme", THEME_TRANSLUCENT_NO_TITLE_BAR),
                writer.androidAttrStr("name", config.trampolineActivity),
                writer.androidAttrBool("exported", true),
                writer.androidAttrBool("excludeFromRecents", true),
                writer.androidAttrBool("noHistory", true),
            ),
        )
        for (rule in rules) {
            writer.intentFilter(rule)
        }
        writer.endElem("activity")
        writer.endElem("application")
        writer.endElem("manifest")
        writer.endNs()

        val chunks = pool.buildChunks()
        val bodyBytes = writer.toByteArray()
        val totalSize = 8 + chunks.poolChunk.size + chunks.resMapChunk.size + bodyBytes.size
        val out = ByteArrayOutputStream(totalSize)
        writeLe16(out, RES_XML_TYPE)
        writeLe16(out, 8)
        writeLe32(out, totalSize)
        out.write(chunks.poolChunk)
        out.write(chunks.resMapChunk)
        out.write(bodyBytes)
        return out.toByteArray()
    }
}

internal class ZipInputEntry(val name: String, val data: ByteArray)

private class ZipEntryRecord(
    val nameBytes: ByteArray,
    val data: ByteArray,
    val crc32: Int,
    val localHeaderOffset: Int,
)

internal fun buildAlignedStoredZip(entries: List<ZipInputEntry>): ByteArray {
    val entriesOut = ByteArrayOutputStream()
    val records = mutableListOf<ZipEntryRecord>()

    for (entry in entries) {
        val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
        val crc = CRC32().apply { update(entry.data) }.value.toInt()
        val localOffset = entriesOut.size()
        val headerBaseEnd = localOffset + 30 + nameBytes.size
        val pad = (4 - (headerBaseEnd % 4)) % 4

        writeLe32(entriesOut, 0x04034B50) // LFH signature
        writeLe16(entriesOut, 20) // version needed
        writeLe16(entriesOut, 0) // flags
        writeLe16(entriesOut, 0) // method STORED
        writeLe16(entriesOut, 0) // modTime
        writeLe16(entriesOut, 0x5421) // modDate (2022-01-01)
        writeLe32(entriesOut, crc)
        writeLe32(entriesOut, entry.data.size)
        writeLe32(entriesOut, entry.data.size)
        writeLe16(entriesOut, nameBytes.size)
        writeLe16(entriesOut, pad)
        entriesOut.write(nameBytes)
        repeat(pad) { entriesOut.write(0) }
        entriesOut.write(entry.data)

        records += ZipEntryRecord(nameBytes, entry.data, crc, localOffset)
    }

    val cdOffset = entriesOut.size()
    val cdOut = ByteArrayOutputStream()
    for (rec in records) {
        writeLe32(cdOut, 0x02014B50) // CDH signature
        writeLe16(cdOut, 20) // version made by
        writeLe16(cdOut, 20) // version needed
        writeLe16(cdOut, 0) // flags
        writeLe16(cdOut, 0) // method STORED
        writeLe16(cdOut, 0) // modTime
        writeLe16(cdOut, 0x5421) // modDate
        writeLe32(cdOut, rec.crc32)
        writeLe32(cdOut, rec.data.size)
        writeLe32(cdOut, rec.data.size)
        writeLe16(cdOut, rec.nameBytes.size)
        writeLe16(cdOut, 0) // extra length
        writeLe16(cdOut, 0) // comment length
        writeLe16(cdOut, 0) // disk start
        writeLe16(cdOut, 0) // internal attrs
        writeLe32(cdOut, 0) // external attrs
        writeLe32(cdOut, rec.localHeaderOffset)
        cdOut.write(rec.nameBytes)
    }

    val cdBytes = cdOut.toByteArray()
    val eocdOut = ByteArrayOutputStream(22)
    writeLe32(eocdOut, 0x06054B50) // EOCD signature
    writeLe16(eocdOut, 0)
    writeLe16(eocdOut, 0)
    writeLe16(eocdOut, records.size)
    writeLe16(eocdOut, records.size)
    writeLe32(eocdOut, cdBytes.size)
    writeLe32(eocdOut, cdOffset)
    writeLe16(eocdOut, 0) // comment length

    val out = ByteArrayOutputStream(cdOffset + cdBytes.size + 22)
    out.write(entriesOut.toByteArray())
    out.write(cdBytes)
    out.write(eocdOut.toByteArray())
    return out.toByteArray()
}

private const val APK_SIG_BLOCK_V2_ID = 0x7109871A
private const val SIG_ALG_RSA_PKCS1_V1_5_SHA256 = 0x0103
private const val CHUNK_SIZE_BYTES = 1024 * 1024

internal fun signApkV2(
    unsignedZip: ByteArray,
    signingKey: LinkOpenerSigningKey,
): ByteArray {
    val eocdOffset = unsignedZip.size - 22
    val buf = ByteBuffer.wrap(unsignedZip).order(ByteOrder.LITTLE_ENDIAN)
    check(buf.getInt(eocdOffset) == 0x06054B50) { "Invalid ZIP EOCD" }
    val originalCdOffset = buf.getInt(eocdOffset + 16)
    val entriesSection = unsignedZip.copyOfRange(0, originalCdOffset)
    val cdSection = unsignedZip.copyOfRange(originalCdOffset, eocdOffset)
    val eocdSection = unsignedZip.copyOfRange(eocdOffset, unsignedZip.size)

    val contentDigest = computeV2Sha256Digest(listOf(entriesSection, cdSection, eocdSection))
    val certDer = signingKey.certificate.encoded
    val spkiDer = signingKey.certificate.publicKey.encoded

    val digestEntry = ByteArrayOutputStream().apply {
        writeLe32(this, SIG_ALG_RSA_PKCS1_V1_5_SHA256)
        writeLengthPrefixed(this, contentDigest)
    }.toByteArray()

    val signedData = ByteArrayOutputStream().apply {
        writeLengthPrefixedList(this, listOf(digestEntry))
        writeLengthPrefixedList(this, listOf(certDer))
        writeLe32(this, 0) // additionalAttributes (empty)
    }.toByteArray()

    val sigBytes = Signature.getInstance("SHA256withRSA").run {
        initSign(signingKey.privateKey)
        update(signedData)
        sign()
    }

    val sigEntry = ByteArrayOutputStream().apply {
        writeLe32(this, SIG_ALG_RSA_PKCS1_V1_5_SHA256)
        writeLengthPrefixed(this, sigBytes)
    }.toByteArray()

    val signer = ByteArrayOutputStream().apply {
        writeLengthPrefixed(this, signedData)
        writeLengthPrefixedList(this, listOf(sigEntry))
        writeLengthPrefixed(this, spkiDer)
    }.toByteArray()

    val v2BlockValue = ByteArrayOutputStream().apply {
        writeLengthPrefixedList(this, listOf(signer))
    }.toByteArray()

    val idValuePairSize = 4 + v2BlockValue.size
    val pairsSize = 8 + idValuePairSize
    val blockSizeExclHeader = pairsSize + 8 + 16
    val signingBlock = ByteArrayOutputStream(8 + blockSizeExclHeader).apply {
        writeLe64(this, blockSizeExclHeader.toLong())
        writeLe64(this, idValuePairSize.toLong())
        writeLe32(this, APK_SIG_BLOCK_V2_ID)
        write(v2BlockValue)
        writeLe64(this, blockSizeExclHeader.toLong())
        write("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
    }.toByteArray()

    val newCdOffset = originalCdOffset + signingBlock.size
    val updatedEocd = eocdSection.copyOf()
    ByteBuffer.wrap(updatedEocd).order(ByteOrder.LITTLE_ENDIAN).putInt(16, newCdOffset)

    val signedApk = ByteArrayOutputStream(
        entriesSection.size + signingBlock.size + cdSection.size + updatedEocd.size,
    )
    signedApk.write(entriesSection)
    signedApk.write(signingBlock)
    signedApk.write(cdSection)
    signedApk.write(updatedEocd)
    return signedApk.toByteArray()
}

private fun computeV2Sha256Digest(sections: List<ByteArray>): ByteArray {
    val chunkDigests = mutableListOf<ByteArray>()
    val md = MessageDigest.getInstance("SHA-256")
    val lenPrefix = ByteArray(5)
    lenPrefix[0] = 0xA5.toByte()

    for (section in sections) {
        var off = 0
        while (off < section.size) {
            val len = minOf(CHUNK_SIZE_BYTES, section.size - off)
            lenPrefix[1] = (len and 0xFF).toByte()
            lenPrefix[2] = ((len ushr 8) and 0xFF).toByte()
            lenPrefix[3] = ((len ushr 16) and 0xFF).toByte()
            lenPrefix[4] = ((len ushr 24) and 0xFF).toByte()
            md.reset()
            md.update(lenPrefix)
            md.update(section, off, len)
            chunkDigests += md.digest()
            off += len
        }
    }

    val count = chunkDigests.size
    val topPrefix = byteArrayOf(
        0x5A,
        (count and 0xFF).toByte(),
        ((count ushr 8) and 0xFF).toByte(),
        ((count ushr 16) and 0xFF).toByte(),
        ((count ushr 24) and 0xFF).toByte(),
    )
    md.reset()
    md.update(topPrefix)
    for (digest in chunkDigests) {
        md.update(digest)
    }
    return md.digest()
}

internal fun writeLe16(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
}

internal fun writeLe32(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 24) and 0xFF)
}

private fun writeLe64(out: ByteArrayOutputStream, value: Long) {
    for (shift in 0..<64 step 8) {
        out.write(((value ushr shift) and 0xFFL).toInt())
    }
}

private fun writeLengthPrefixed(out: ByteArrayOutputStream, bytes: ByteArray) {
    writeLe32(out, bytes.size)
    out.write(bytes)
}

private fun writeLengthPrefixedList(out: ByteArrayOutputStream, items: List<ByteArray>) {
    val body = ByteArrayOutputStream()
    for (item in items) {
        writeLengthPrefixed(body, item)
    }
    writeLengthPrefixed(out, body.toByteArray())
}
