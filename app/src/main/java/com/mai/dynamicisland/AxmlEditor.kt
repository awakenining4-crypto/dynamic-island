package com.mai.dynamicisland

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin binary AndroidManifest.xml (AXML) rewriter for app cloning.
 * Preserves existing string indices and resource-ID maps by only appending new strings.
 */
object AxmlEditor {
    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103

    private const val SORTED_FLAG = 1 shl 0
    private const val UTF8_FLAG = 1 shl 8

    private const val TYPE_STRING = 0x03
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    private val COMPONENT_TAGS = setOf(
        "application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation"
    )

    private val CLASS_ATTRS = setOf(
        "name", "targetActivity", "backupAgent", "manageSpaceActivity", "appComponentFactory"
    )

    private val PERM_REF_ATTRS = setOf("permission", "readPermission", "writePermission")

    private class Chunk(val type: Int, val headerSize: Int, val data: ByteArray)

    private class StringPool(
        val flags: Int,
        val strings: MutableList<String>,
        val styleCount: Int,
        val styleOffsets: IntArray,
        val styleBytes: ByteArray
    ) {
        val isUtf8: Boolean get() = (flags and UTF8_FLAG) != 0

        fun addString(value: String): Int {
            // Always append (never mutate existing indices, so resource-ID map stays 1:1).
            strings.add(value)
            return strings.size - 1
        }

        fun encode(): ByteArray {
            val strData = ByteArrayOutputStream()
            val offsets = IntArray(strings.size)
            for (i in strings.indices) {
                offsets[i] = strData.size()
                if (isUtf8) writeUtf8String(strData, strings[i])
                else writeUtf16String(strData, strings[i])
            }
            // Pad string data to 4-byte boundary
            while (strData.size() % 4 != 0) strData.write(0)
            val strBytes = strData.toByteArray()

            val headerSize = 28
            val stringsStart = headerSize + strings.size * 4 + styleCount * 4
            val stylesStart = if (styleCount > 0) stringsStart + strBytes.size else 0
            var totalSize = stringsStart + strBytes.size + styleBytes.size
            val padEnd = (4 - (totalSize % 4)) % 4
            totalSize += padEnd

            // Clear SORTED_FLAG since we appended new strings
            val outFlags = flags and SORTED_FLAG.inv()

            val bb = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(RES_STRING_POOL_TYPE.toShort())
            bb.putShort(headerSize.toShort())
            bb.putInt(totalSize)
            bb.putInt(strings.size)
            bb.putInt(styleCount)
            bb.putInt(outFlags)
            bb.putInt(stringsStart)
            bb.putInt(stylesStart)
            for (off in offsets) bb.putInt(off)
            for (off in styleOffsets) bb.putInt(off)
            bb.put(strBytes)
            if (styleBytes.isNotEmpty()) bb.put(styleBytes)
            repeat(padEnd) { bb.put(0) }
            return bb.array()
        }
    }

    /**
     * Rewrites a base APK's binary AndroidManifest.xml for cloning.
     */
    fun rewriteBaseManifest(
        axml: ByteArray,
        origPkg: String,
        clonePkg: String,
        cloneNum: Int,
        cloneLabel: String
    ): ByteArray = rewrite(
        axml = axml,
        origPkg = origPkg,
        clonePkg = clonePkg,
        cloneNum = cloneNum,
        cloneLabel = cloneLabel,
        isSplit = false
    )

    /**
     * Rewrites a split APK's binary AndroidManifest.xml so its package matches [clonePkg].
     */
    fun rewriteSplitManifest(
        axml: ByteArray,
        origPkg: String,
        clonePkg: String,
        cloneNum: Int
    ): ByteArray = rewrite(
        axml = axml,
        origPkg = origPkg,
        clonePkg = clonePkg,
        cloneNum = cloneNum,
        cloneLabel = null,
        isSplit = true
    )

    /** Reads the package name from a binary AndroidManifest.xml (helper for tests/verification). */
    fun readPackageName(axml: ByteArray): String? {
        val (pool, chunks) = parseAxml(axml)
        for (c in chunks) {
            if (c.type != RES_XML_START_ELEMENT_TYPE) continue
            val bb = ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN)
            val body = c.headerSize
            val tagNameIdx = bb.getInt(body + 4)
            if (pool.strings.getOrNull(tagNameIdx) != "manifest") continue
            val attrStart = bb.getShort(body + 8).toInt() and 0xFFFF
            val attrSize = bb.getShort(body + 10).toInt() and 0xFFFF
            val attrCount = bb.getShort(body + 12).toInt() and 0xFFFF
            for (i in 0 until attrCount) {
                val off = body + attrStart + i * attrSize
                val nsIdx = bb.getInt(off)
                val nameIdx = bb.getInt(off + 4)
                val rawIdx = bb.getInt(off + 8)
                val dataType = bb.get(off + 15).toInt() and 0xFF
                val data = bb.getInt(off + 16)
                if (nsIdx == -1 && pool.strings.getOrNull(nameIdx) == "package") {
                    return readAttrString(pool, rawIdx, dataType, data)
                }
            }
        }
        return null
    }

    private fun rewrite(
        axml: ByteArray,
        origPkg: String,
        clonePkg: String,
        cloneNum: Int,
        cloneLabel: String?,
        isSplit: Boolean
    ): ByteArray {
        val (pool, chunks) = parseAxml(axml)

        // Pass 1: collect custom declared permissions & identify launcher activity chunk indices
        val renamedPerms = HashMap<String, String>()
        val launcherComponentChunkIndices = HashSet<Int>()

        if (!isSplit) {
            var currentCompChunkIdx = -1
            var inIntentFilter = false
            val tagStack = ArrayDeque<String>()

            for ((chunkIdx, c) in chunks.withIndex()) {
                when (c.type) {
                    RES_XML_START_ELEMENT_TYPE -> {
                        val bb = ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN)
                        val body = c.headerSize
                        val tag = pool.strings.getOrNull(bb.getInt(body + 4)) ?: ""
                        tagStack.addLast(tag)

                        if (tag == "activity" || tag == "activity-alias") {
                            currentCompChunkIdx = chunkIdx
                        } else if (tag == "intent-filter" && currentCompChunkIdx >= 0) {
                            inIntentFilter = true
                        } else if (tag == "category" && inIntentFilter && currentCompChunkIdx >= 0) {
                            pool.forEachAttr(bb, body) { ns, name, rawIdx, dataType, data, _ ->
                                if (ns == ANDROID_NS && name == "name") {
                                    val v = readAttrString(pool, rawIdx, dataType, data)
                                    if (v == "android.intent.category.LAUNCHER") {
                                        launcherComponentChunkIndices.add(currentCompChunkIdx)
                                    }
                                }
                            }
                        } else if (tag == "permission") {
                            pool.forEachAttr(bb, body) { ns, name, rawIdx, dataType, data, _ ->
                                if (ns == ANDROID_NS && name == "name") {
                                    val perm = readAttrString(pool, rawIdx, dataType, data)
                                    if (!perm.isNullOrBlank() && !perm.startsWith("android.permission.")) {
                                        renamedPerms[perm] = renameScoped(perm, origPkg, clonePkg, cloneNum)
                                    }
                                }
                            }
                        }
                    }
                    RES_XML_END_ELEMENT_TYPE -> {
                        val bb = ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN)
                        val tag = pool.strings.getOrNull(bb.getInt(c.headerSize + 4)) ?: ""
                        if (tag == "intent-filter") inIntentFilter = false
                        if (tag == "activity" || tag == "activity-alias") {
                            currentCompChunkIdx = -1
                            inIntentFilter = false
                        }
                        if (tagStack.isNotEmpty()) tagStack.removeLast()
                    }
                }
            }
        }

        // Cache appended strings so we don't duplicate them needlessly
        val addedStrings = HashMap<String, Int>()
        fun intern(s: String): Int = addedStrings.getOrPut(s) { pool.addString(s) }

        // Pass 2: rewrite attributes in START_ELEMENT chunks
        for ((chunkIdx, c) in chunks.withIndex()) {
            if (c.type != RES_XML_START_ELEMENT_TYPE) continue
            val bb = ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN)
            val body = c.headerSize
            val tag = pool.strings.getOrNull(bb.getInt(body + 4)) ?: continue

            pool.forEachAttr(bb, body) { ns, name, rawIdx, dataType, data, off ->
                // 1) <manifest package="..."> and sharedUserId
                if (tag == "manifest" && ns == null && name == "package") {
                    setAttrString(bb, off, intern(clonePkg))
                    return@forEachAttr
                }
                if (tag == "manifest" && ns == ANDROID_NS && name == "sharedUserId") {
                    val cur = readAttrString(pool, rawIdx, dataType, data)
                    if (!cur.isNullOrBlank()) {
                        setAttrString(bb, off, intern(renameScoped(cur, origPkg, clonePkg, cloneNum)))
                    }
                    return@forEachAttr
                }

                if (isSplit) return@forEachAttr

                // 2) Expand relative component class names
                if (tag in COMPONENT_TAGS && ns == ANDROID_NS && name in CLASS_ATTRS) {
                    val cur = readAttrString(pool, rawIdx, dataType, data)
                    if (!cur.isNullOrBlank()) {
                        val expanded = expandClassName(cur, origPkg)
                        if (expanded != cur) {
                            setAttrString(bb, off, intern(expanded))
                        }
                    }
                }

                // 3) Rename <provider android:authorities="...">
                if (tag == "provider" && ns == ANDROID_NS && name == "authorities") {
                    val cur = readAttrString(pool, rawIdx, dataType, data)
                    if (!cur.isNullOrBlank()) {
                        val updated = cur.split(";").joinToString(";") { part ->
                            val trimmed = part.trim()
                            if (trimmed.isEmpty()) trimmed else renameScoped(trimmed, origPkg, clonePkg, cloneNum)
                        }
                        if (updated != cur) setAttrString(bb, off, intern(updated))
                    }
                }

                // 4) Rename custom <permission>, <uses-permission>, and component permission refs
                if (ns == ANDROID_NS && renamedPerms.isNotEmpty()) {
                    if ((tag == "permission" || tag == "uses-permission" || tag == "uses-permission-sdk-23") && name == "name") {
                        val cur = readAttrString(pool, rawIdx, dataType, data)
                        val mapped = if (cur != null) renamedPerms[cur] else null
                        if (mapped != null) setAttrString(bb, off, intern(mapped))
                    } else if (name in PERM_REF_ATTRS) {
                        val cur = readAttrString(pool, rawIdx, dataType, data)
                        val mapped = if (cur != null) renamedPerms[cur] else null
                        if (mapped != null) setAttrString(bb, off, intern(mapped))
                    }
                }

                // 5) Update <application android:label="..."> and launcher activity android:label
                if (!cloneLabel.isNullOrBlank() && ns == ANDROID_NS && name == "label") {
                    if (tag == "application" || chunkIdx in launcherComponentChunkIndices) {
                        setAttrString(bb, off, intern(cloneLabel))
                    }
                }
            }
        }

        // Reassemble AXML: XML header + encoded StringPool + remaining chunks
        val encodedPool = pool.encode()
        var totalSize = 8 + encodedPool.size
        for (c in chunks) {
            if (c.type != RES_STRING_POOL_TYPE) totalSize += c.data.size
        }

        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(RES_XML_TYPE.toShort())
        out.putShort(8.toShort())
        out.putInt(totalSize)
        out.put(encodedPool)
        for (c in chunks) {
            if (c.type != RES_STRING_POOL_TYPE) out.put(c.data)
        }
        return out.array()
    }

    internal fun expandClassName(name: String, origPkg: String): String = when {
        name.startsWith(".") -> origPkg + name
        !name.contains('.') -> "$origPkg.$name"
        else -> name
    }

    internal fun renameScoped(value: String, origPkg: String, clonePkg: String, cloneNum: Int): String = when {
        value == origPkg -> clonePkg
        value.startsWith("$origPkg.") -> clonePkg + value.substring(origPkg.length)
        value.startsWith(origPkg) -> clonePkg + value.substring(origPkg.length)
        else -> "$value.cl$cloneNum"
    }

    private fun readAttrString(pool: StringPool, rawIdx: Int, dataType: Int, data: Int): String? {
        if (rawIdx >= 0 && rawIdx < pool.strings.size) return pool.strings[rawIdx]
        if (dataType == TYPE_STRING && data >= 0 && data < pool.strings.size) return pool.strings[data]
        return null
    }

    private fun setAttrString(bb: ByteBuffer, attrOffset: Int, strIdx: Int) {
        bb.putInt(attrOffset + 8, strIdx)         // rawValue
        bb.putShort(attrOffset + 12, 8.toShort()) // typedValue.size
        bb.put(attrOffset + 14, 0)                // typedValue.res0
        bb.put(attrOffset + 15, TYPE_STRING.toByte())
        bb.putInt(attrOffset + 16, strIdx)        // typedValue.data
    }

    private inline fun StringPool.forEachAttr(
        bb: ByteBuffer,
        bodyOffset: Int,
        block: (ns: String?, name: String?, rawIdx: Int, dataType: Int, data: Int, attrOffset: Int) -> Unit
    ) {
        val attrStart = bb.getShort(bodyOffset + 8).toInt() and 0xFFFF
        val attrSize = bb.getShort(bodyOffset + 10).toInt() and 0xFFFF
        val attrCount = bb.getShort(bodyOffset + 12).toInt() and 0xFFFF
        for (i in 0 until attrCount) {
            val off = bodyOffset + attrStart + i * attrSize
            val nsIdx = bb.getInt(off)
            val nameIdx = bb.getInt(off + 4)
            val rawIdx = bb.getInt(off + 8)
            val dataType = bb.get(off + 15).toInt() and 0xFF
            val data = bb.getInt(off + 16)
            val ns = if (nsIdx >= 0) strings.getOrNull(nsIdx) else null
            val name = if (nameIdx >= 0) strings.getOrNull(nameIdx) else null
            block(ns, name, rawIdx, dataType, data, off)
        }
    }

    private fun parseAxml(axml: ByteArray): Pair<StringPool, List<Chunk>> {
        val bb = ByteBuffer.wrap(axml).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = bb.getShort(0).toInt() and 0xFFFF
        require(rootType == RES_XML_TYPE) { "Not a binary AndroidManifest.xml (type=0x${rootType.toString(16)})" }
        val rootHeaderSize = bb.getShort(2).toInt() and 0xFFFF
        val rootSize = bb.getInt(4).coerceAtMost(axml.size)

        var pos = rootHeaderSize
        var pool: StringPool? = null
        val chunks = ArrayList<Chunk>()

        while (pos + 8 <= rootSize) {
            val type = bb.getShort(pos).toInt() and 0xFFFF
            val headerSize = bb.getShort(pos + 2).toInt() and 0xFFFF
            val size = bb.getInt(pos + 4)
            require(size >= 8 && pos + size <= axml.size) { "Corrupt AXML chunk at $pos (size=$size)" }
            val bytes = axml.copyOfRange(pos, pos + size)
            if (type == RES_STRING_POOL_TYPE && pool == null) {
                pool = parseStringPool(bytes)
            }
            chunks.add(Chunk(type, headerSize, bytes))
            pos += size
        }
        requireNotNull(pool) { "AndroidManifest.xml missing string pool" }
        return pool to chunks
    }

    private fun parseStringPool(chunk: ByteArray): StringPool {
        val bb = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = bb.getShort(2).toInt() and 0xFFFF
        val stringCount = bb.getInt(8)
        val styleCount = bb.getInt(12)
        val flags = bb.getInt(16)
        val stringsStart = bb.getInt(20)
        val stylesStart = bb.getInt(24)
        val isUtf8 = (flags and UTF8_FLAG) != 0

        val stringOffsets = IntArray(stringCount) { i -> bb.getInt(headerSize + i * 4) }
        val styleOffsets = IntArray(styleCount) { i -> bb.getInt(headerSize + stringCount * 4 + i * 4) }

        val strings = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            val off = stringsStart + stringOffsets[i]
            strings.add(if (isUtf8) readUtf8String(chunk, off) else readUtf16String(chunk, off))
        }

        val styleBytes = if (styleCount > 0 && stylesStart > 0 && stylesStart < chunk.size) {
            chunk.copyOfRange(stylesStart, chunk.size)
        } else {
            ByteArray(0)
        }
        return StringPool(flags, strings, styleCount, styleOffsets, styleBytes)
    }

    private fun readUtf8String(buf: ByteArray, start: Int): String {
        var pos = start
        // Skip UTF-16 char length (1 or 2 bytes)
        val c0 = buf[pos++].toInt() and 0xFF
        if ((c0 and 0x80) != 0) pos++
        // Read UTF-8 byte length (1 or 2 bytes)
        var byteLen = buf[pos++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0) {
            byteLen = ((byteLen and 0x7F) shl 8) or (buf[pos++].toInt() and 0xFF)
        }
        return String(buf, pos, byteLen, StandardCharsets.UTF_8)
    }

    private fun writeUtf8String(out: ByteArrayOutputStream, s: String) {
        val u16Len = s.length
        if (u16Len >= 0x80) {
            out.write(0x80 or ((u16Len shr 8) and 0x7F))
            out.write(u16Len and 0xFF)
        } else {
            out.write(u16Len)
        }
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        val u8Len = bytes.size
        if (u8Len >= 0x80) {
            out.write(0x80 or ((u8Len shr 8) and 0x7F))
            out.write(u8Len and 0xFF)
        } else {
            out.write(u8Len)
        }
        out.write(bytes)
        out.write(0)
    }

    private fun readUtf16String(buf: ByteArray, start: Int): String {
        var pos = start
        var len = (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8)
        pos += 2
        if ((len and 0x8000) != 0) {
            val low = (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8)
            len = ((len and 0x7FFF) shl 16) or low
            pos += 2
        }
        return String(buf, pos, len * 2, StandardCharsets.UTF_16LE)
    }

    private fun writeUtf16String(out: ByteArrayOutputStream, s: String) {
        val len = s.length
        if (len >= 0x8000) {
            val hi = 0x8000 or ((len shr 16) and 0x7FFF)
            val lo = len and 0xFFFF
            out.write(hi and 0xFF); out.write((hi shr 8) and 0xFF)
            out.write(lo and 0xFF); out.write((lo shr 8) and 0xFF)
        } else {
            out.write(len and 0xFF); out.write((len shr 8) and 0xFF)
        }
        out.write(s.toByteArray(StandardCharsets.UTF_16LE))
        out.write(0); out.write(0)
    }
}
