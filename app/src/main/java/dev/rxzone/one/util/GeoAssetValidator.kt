package dev.rxzone.one.util

import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Validates the protobuf envelope used by Xray GeoIPList and GeoSiteList assets.
 * Custom user assets are intentionally left to their existing download behavior.
 */
internal object GeoAssetValidator {
    private const val GEOIP_DAT = "geoip.dat"
    private const val GEOIP_ONLY_CN_PRIVATE_DAT = "geoip-only-cn-private.dat"
    private const val GEOSITE_DAT = "geosite.dat"
    private const val MAX_COUNTRY_CODE_BYTES = 256

    fun isValid(file: File, assetName: String): Boolean {
        val isGeoAsset = assetName == GEOIP_DAT ||
            assetName == GEOIP_ONLY_CN_PRIVATE_DAT ||
            assetName == GEOSITE_DAT
        if (!isGeoAsset) return true
        if (!file.isFile || file.length() <= 0L) return false

        return try {
            FileInputStream(file).buffered(64 * 1024).use { input ->
                val bounded = LimitedInputStream(input, file.length())
                var entryCount = 0
                while (true) {
                    val tag = readVarintOrNull(bounded) ?: break
                    val fieldNumber = tag ushr 3
                    val wireType = (tag and 7L).toInt()
                    if (fieldNumber == 0L) return false

                    if (fieldNumber == 1L) {
                        if (wireType != 2) return false
                        val entry = LimitedInputStream(bounded, readLength(bounded))
                        if (!parseEntry(entry) || entry.remaining != 0L) return false
                        entryCount++
                    } else if (!skipField(bounded, wireType)) {
                        return false
                    }
                }
                bounded.remaining == 0L && entryCount > 0
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun parseEntry(input: LimitedInputStream): Boolean {
        var hasCountryCode = false
        var hasData = false
        while (true) {
            val tag = readVarintOrNull(input) ?: break
            val fieldNumber = tag ushr 3
            val wireType = (tag and 7L).toInt()
            if (fieldNumber == 0L) return false

            when (fieldNumber) {
                1L -> {
                    if (wireType != 2) return false
                    val length = readLength(input)
                    if (length !in 1..MAX_COUNTRY_CODE_BYTES.toLong()) return false
                    val bytes = ByteArray(length.toInt())
                    readFully(input, bytes)
                    hasCountryCode = String(bytes, Charsets.UTF_8).isNotBlank()
                }
                2L -> {
                    if (wireType != 2) return false
                    val child = LimitedInputStream(input, readLength(input))
                    if (!parseMessage(child) || child.remaining != 0L) return false
                    hasData = true
                }
                else -> if (!skipField(input, wireType)) return false
            }
        }
        return hasCountryCode && hasData
    }

    private fun parseMessage(input: LimitedInputStream): Boolean {
        var fieldCount = 0
        while (true) {
            val tag = readVarintOrNull(input) ?: break
            val fieldNumber = tag ushr 3
            val wireType = (tag and 7L).toInt()
            if (fieldNumber == 0L || !skipField(input, wireType)) return false
            fieldCount++
        }
        return fieldCount > 0
    }

    private fun skipField(input: LimitedInputStream, wireType: Int): Boolean {
        when (wireType) {
            0 -> readVarintOrNull(input) ?: return false
            1 -> skipFully(input, 8L)
            2 -> skipFully(input, readLength(input))
            5 -> skipFully(input, 4L)
            else -> return false
        }
        return true
    }

    private fun readLength(input: LimitedInputStream): Long {
        val length = readVarintOrNull(input) ?: throw EOFException("Missing protobuf length")
        if (length < 0L || length > input.remaining) {
            throw IOException("Invalid protobuf length")
        }
        return length
    }

    private fun readVarintOrNull(input: InputStream): Long? {
        val first = input.read()
        if (first < 0) return null
        var result = (first and 0x7f).toLong()
        if ((first and 0x80) == 0) return result

        var shift = 7
        while (shift < 64) {
            val next = input.read()
            if (next < 0) throw EOFException("Truncated protobuf varint")
            if (shift == 63 && (next and 0xfe) != 0) {
                throw IOException("Invalid protobuf varint")
            }
            result = result or ((next and 0x7f).toLong() shl shift)
            if ((next and 0x80) == 0) return result
            shift += 7
        }
        throw IOException("Invalid protobuf varint")
    }

    private fun readFully(input: InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw EOFException("Truncated protobuf field")
            offset += count
        }
    }

    private fun skipFully(input: InputStream, length: Long) {
        var remaining = length
        val buffer = ByteArray(8192)
        while (remaining > 0L) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Truncated protobuf field")
            remaining -= count
        }
    }

    private class LimitedInputStream(
        private val source: InputStream,
        var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = source.read()
            if (value < 0) throw EOFException("Truncated protobuf message")
            remaining--
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val count = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Truncated protobuf message")
            remaining -= count
            return count
        }
    }
}
