package com.rokicinemon.monitor.camera.panasonic

import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics

/** Represents a decoded PTP LiveView frame and its JPEG payload. */
class PreviewImageFrame(
    val jpeg: ByteArray,
    val histogram: ByteArray? = null,
    val rollDegrees: Float? = null,
    val pitchDegrees: Float? = null,
    val posture: Int? = null,
    val headerSignature: Long = 0L,
    val headerRaw: ByteArray? = null,
) {
    val hasLevel: Boolean get() = rollDegrees != null && pitchDegrees != null
}

/** Extracts preview image data from the camera frame container. */
object PreviewImageDecoder {

    private const val BLOCK_SCAN_LIMIT = 180

    private const val FALLBACK_JPEG_OFFSET = 180

    const val ID_JPEG_OFFSET = 0x17000001
    const val ID_HISTOGRAM = 0x17000003
    const val ID_POSTURE = 0x17000004
    const val ID_LEVEL_GAUGE = 0x17000005

    private const val JPEG_SOI_0 = 0xFF.toByte()
    private const val JPEG_SOI_1 = 0xD8.toByte()

    /** Decodes the supplied binary or text input into the structured data used by this component. */
    fun decodeInput(data: ByteArray): PreviewImageFrame? {
        if (data.size < 4) return null

        var jpegOffset = FALLBACK_JPEG_OFFSET
        var histogram: ByteArray? = null
        var roll: Float? = null
        var pitch: Float? = null
        var posture: Int? = null
        val diagnose = ConnectionDiagnostics.detailedEventCaptureEnabled
        var signature = 17L

        var offset = 0
        while (offset + 8 <= BLOCK_SCAN_LIMIT && offset + 8 <= data.size) {
            val id = readUnsigned32(data, offset)
            val dataSize = readUnsigned32(data, offset + 4)

            if (dataSize < 0 || offset + 8 + dataSize > data.size) break

            val valueAt = offset + 12

            when (id) {
                ID_JPEG_OFFSET -> {
                    if (valueAt + 4 <= data.size) jpegOffset = readUnsigned32(data, valueAt)
                }
                ID_HISTOGRAM -> {
                    if (valueAt + 12 <= data.size) {
                        val samples = readUnsigned32(data, valueAt + 4)
                        val start = valueAt + 12
                        val end = start + samples
                        if (samples > 0 && end <= data.size) {
                            histogram = data.copyOfRange(start, end)
                        }
                    }
                }
                ID_POSTURE -> {
                    if (valueAt + 2 <= data.size) posture = readUnsigned16(data, valueAt)
                }
                ID_LEVEL_GAUGE -> {
                    if (valueAt + 4 <= data.size) {
                        roll = readSigned16(data, valueAt) / 10f
                        pitch = readSigned16(data, valueAt + 2) / 10f
                    }
                }
            }

            if (diagnose) {
                // Block layout and values for all blocks except rapidly changing data such as the histogram and level gauge.
                signature = signature * 31 + id
                signature = signature * 31 + dataSize
                if (id != ID_HISTOGRAM && id != ID_LEVEL_GAUGE) {
                    val end = minOf(offset + 8 + dataSize, data.size, offset + 8 + 48)
                    for (i in offset + 8 until end) signature = signature * 31 + data[i]
                }
            }

            offset += 8 + dataSize
        }

        val jpeg = extractJpegPayload(data, jpegOffset) ?: return null
        return PreviewImageFrame(
            jpeg = jpeg,
            histogram = histogram,
            rollDegrees = roll,
            pitchDegrees = pitch,
            posture = posture,
            headerSignature = if (diagnose) signature else 0L,
            headerRaw = if (diagnose) data.copyOfRange(0, minOf(data.size, jpegOffset.coerceIn(0, 400))) else null,
        )
    }

    /** Extracts the JPEG image payload from the parsed camera preview frame. */
    private fun extractJpegPayload(data: ByteArray, offset: Int): ByteArray? {
        if (offset <= 0 || offset >= data.size) return null

        if (data[offset] == JPEG_SOI_0 && data[offset + 1] == JPEG_SOI_1) {
            return data.copyOfRange(offset, data.size)
        }

        val searchEnd = minOf(data.size - 1, offset + 64)
        for (i in offset until searchEnd) {
            if (data[i] == JPEG_SOI_0 && data[i + 1] == JPEG_SOI_1) {
                return data.copyOfRange(i, data.size)
            }
        }
        return null
    }

    /** Reads one little-endian unsigned 32-bit value from the frame header. */
    private fun readUnsigned32(data: ByteArray, at: Int): Int {
        if (at + 4 > data.size) return 0
        return (data[at].toInt() and 0xFF) or
            ((data[at + 1].toInt() and 0xFF) shl 8) or
            ((data[at + 2].toInt() and 0xFF) shl 16) or
            ((data[at + 3].toInt() and 0xFF) shl 24)
    }

    /** Reads one little-endian unsigned 16-bit value from the frame header. */
    private fun readUnsigned16(data: ByteArray, at: Int): Int {
        if (at + 2 > data.size) return 0
        return (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
    }

    /** Reads one little-endian signed 16-bit value from the frame header. */
    private fun readSigned16(data: ByteArray, at: Int): Int {
        val raw = readUnsigned16(data, at)
        return if (raw >= 0x8000) raw - 0x10000 else raw
    }
}
