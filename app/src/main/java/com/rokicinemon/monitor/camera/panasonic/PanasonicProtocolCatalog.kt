package com.rokicinemon.monitor.camera.panasonic

import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Defines Panasonic-specific PTP operation codes. */
object PanasonicOperationCode {
    // Standard PTP storage enumeration and capacity operations.
    const val GET_STORAGE_IDS = 0x1004
    const val GET_STORAGE_INFO = 0x1005
    const val OPEN_SESSION = 0x9102
    // Panasonic property-size query; libmtp uses params [propCode, 0, 0] with DATA_IN.
    const val GET_DEVICE_PROP_SIZE = 0x9107
    const val CLOSE_SESSION = 0x9103
    const val GET_DEVICE_PROP_DESC = 0x9108
    const val GET_DEVICE_PROP_VALUE = 0x9402
    // Panasonic movie configuration read operation (MovConfig 0x06000010).
    const val GET_MOVIE_CONFIG = 0x9408
    // 0x9409 is DATA_OUT / setter in libgphoto2. Never use it as a read operation.
    const val SET_MOVIE_CONFIG_ITEM = 0x9409
    const val SET_DEVICE_PROP_VALUE = 0x9403
    const val GET_CAPTURE_TARGET = 0x940A
    const val INITIATE_CAPTURE = 0x9404
    // Dedicated Panasonic video-record control (EscapedShark Lumix.swift).
    const val VIDEO_RECORD = 0x940C
    const val CTRL_LIVEVIEW = 0x9405
    const val LIVEVIEW = 0x9412
    // Panasonic overloads 0x9414: selector 0x12000013 reads recording status;
    // selectors 0x0D800011/0x0D800012 read LiveView settings.
    const val POLL_EVENTS = 0x9414
    const val GET_LIVEVIEW_SETTINGS = 0x9414
    const val SET_LIVEVIEW_SETTINGS = 0x9415
    const val MANUAL_FOCUS_DRIVE = 0x9416
    const val TOUCH_AF_AIM = 0x9416
    const val LIVEVIEW_IMAGE = 0x9706
}

/** Defines Panasonic-specific PTP parameter values. */
object PanasonicParameterCode {
    const val SESSION_ID = 0x00010001
    const val RECORDING_STATUS = 0x12000013
    const val INITIATE_CAPTURE = 0x03000011
    const val VIDEO_RECORD_START = 0x07000011
    const val VIDEO_RECORD_STOP = 0x07000012
    const val AUTO_FOCUS = 0x03000024
    const val TOUCH_AF_AIM = 0x03000026
    const val TOUCH_AF_AREA = 0x02000072
    const val TOUCH_AF_FOCUS_MODE = 0x02000071
    const val TOUCH_AF_MANUAL_MODE = 3
    const val TOUCH_AF_ALL_POINTS = 1
    const val LIVEVIEW_START = 0x0d000010
    const val LIVEVIEW_STOP = 0x0d000011
    const val MANUAL_FOCUS_PROP = 0x03010011
    const val LIVEVIEW_TRANS_IMG = 0x0d800011
    const val LIVEVIEW_RECOM_IMG = 0x0d800012
}

/**
 * Decodes the DATA-IN payload returned by Panasonic PollEvents for selector 0x12000013.
 * Layout follows libgphoto2 ptp_panasonic_getrecordingstatus(): a 32-bit header word,
 * a 32-bit value-size field, then a 16- or 32-bit little-endian status value.
 */
object PanasonicRecordingStatusCodec {
    fun decode(payload: ByteArray): Int? {
        if (payload.size < 8) return null
        val buffer = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.int // Header word is intentionally opaque in libgphoto2.
        val valueSize = buffer.int
        if (valueSize != 2 && valueSize != 4) return null
        if (payload.size < 8 + valueSize) return null
        return if (valueSize == 2) {
            buffer.short.toInt() and 0xFFFF
        } else {
            buffer.int
        }
    }
}

/** PTP GetStorageInfo fields needed for remaining video-recording time. */
data class PtpStorageInfo(
    val storageId: Long,
    val storageType: Int,
    val filesystemType: Int,
    val accessCapability: Int,
    val maxCapacityBytes: Long,
    val freeSpaceBytes: Long,
    val freeSpaceImages: Long,
)

/** Decodes the standard PTP StorageInfo dataset (ptp_unpack_SI in libgphoto2). */
object PtpStorageInfoCodec {
    fun decode(storageId: Long, payload: ByteArray): PtpStorageInfo? {
        return try {
            val bb = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (bb.remaining() < 28) return null
            val storageType = bb.short.toInt() and 0xFFFF
            val filesystemType = bb.short.toInt() and 0xFFFF
            val accessCapability = bb.short.toInt() and 0xFFFF
            val maxCapacity = bb.long
            val freeBytes = bb.long
            val freeImages = bb.int.toLong() and 0xFFFFFFFFL
            if (maxCapacity < 0L || freeBytes < 0L || freeBytes > maxCapacity) return null
            // PTP strings are length-prefixed UTF-16LE; not needed for the estimate.
            skipPtpString(bb)
            skipPtpString(bb)
            PtpStorageInfo(storageId, storageType, filesystemType, accessCapability, maxCapacity, freeBytes, freeImages)
        } catch (_: Throwable) {
            null
        }
    }

    private fun skipPtpString(bb: java.nio.ByteBuffer) {
        if (!bb.hasRemaining()) return
        val chars = bb.get().toInt() and 0xFF
        val bytes = chars * 2
        if (bytes > bb.remaining()) throw IllegalArgumentException("Invalid PTP string length")
        bb.position(bb.position() + bytes)
    }

    /** GetStorageIDs returns a UINT32 count followed by that many UINT32 storage IDs. */
    fun decodeStorageIds(payload: ByteArray): List<Long> {
        if (payload.size < 4) return emptyList()
        val bb = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val count = bb.int
        if (count !in 1..16 || bb.remaining() < count * 4) return emptyList()
        // Preserve the camera-reported IDs verbatim. The Lumix S5 reports
        // 0x00010000 and 0x00020000; filtering zero low words here would
        // prevent the diagnostic GetStorageInfo requests from ever being sent.
        return List(count) { bb.int.toLong() and 0xFFFFFFFFL }
    }
}

/**
 * Nominal MOV bitrates documented by Panasonic for the original DC-S5.
 * Unverified Pixel/Pixel and unlocked recording modes deliberately have no estimate.
 * The S5 manual warns that VBR changes bitrate with scene motion, so output is approximate.
 */
object PanasonicRecordingTimeEstimator {
    private val nominalMbpsByQualityCode = mapOf(
        // 4K UHD MOV: nominal bitrates from the original DC-S5 manual.
        0x0196 to 200, // 4K 60p 4:2:0 10-bit
        0x0197 to 200, // 4K 50p 4:2:0 10-bit
        0x018A to 150, // 4K 50p 4:2:0 8-bit
        0x00E3 to 150, // 4K 60p 4:2:0 8-bit
        0x01CE to 100, // 4K 25p 4:2:0 8-bit
        0x003D to 100, // 4K 30p 4:2:0 8-bit
        0x003F to 100, // 4K 24p 4:2:0 8-bit
        0x00E4 to 150, // 4K 30p 4:2:2 10-bit
        0x00E6 to 150, // 4K 24p 4:2:2 10-bit
        0x018B to 150, // 4K 25p 4:2:2 10-bit
        // C4K MOV
        0x00DE to 150, // C4K 24p 4:2:2 10-bit
        0x017D to 150, // C4K 30p 4:2:2 10-bit
        0x01D7 to 150, // C4K 25p 4:2:2 10-bit
        0x017B to 150, // C4K 60p 4:2:0 8-bit
        0x017C to 100, // C4K 30p 4:2:0 8-bit
        0x00DF to 100, // C4K 24p 4:2:0 8-bit
        0x01D8 to 100, // C4K 25p 4:2:0 8-bit
        0x01D9 to 150, // C4K 50p 4:2:0 8-bit
        // FHD MOV
        0x00F6 to 100, 0x00F8 to 100, 0x00FA to 100, // 4:2:2 10-bit 60/30/24p
        0x018C to 100, 0x018D to 100, // 4:2:2 10-bit 50/25p
        0x01CF to 100, 0x01D0 to 100, // 4:2:0 8-bit 50/25p
        0x0041 to 100, 0x0044 to 100, 0x004A to 100, // 4:2:0 8-bit 60/30/24p
    )

    fun nominalBitrateMbps(qualityCode: Int): Int? = nominalMbpsByQualityCode[qualityCode]

    fun remainingMinutes(freeBytes: Long, qualityCode: Int): Int? {
        if (freeBytes <= 0L) return 0
        val mbps = nominalBitrateMbps(qualityCode) ?: return null
        val minutes = freeBytes.toDouble() * 8.0 / (mbps * 1_000_000.0) / 60.0
        if (!minutes.isFinite() || minutes > Int.MAX_VALUE) return null
        return ceil(minutes).toInt().coerceAtLeast(0)
    }

    /** Whole minutes (rounded down, never promise more time than the camera reports). */
    fun minutesFromSeconds(seconds: Long): Int =
        (seconds.coerceAtLeast(0L) / 60L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** Hours:minutes, e.g. 105 -> "1:45". */
    fun formatClock(minutes: Int): String = "%d:%02d".format(minutes / 60, minutes % 60)

    fun formatMinutes(minutes: Int): String {
        val hours = minutes / 60
        val remainder = minutes % 60
        return if (hours > 0) "${hours}h ${remainder}m" else "${minutes}m"
    }
}

/**
 * Remaining recording time reported by the camera itself.
 *
 * Evidence from the DC-S5 log (1.6.96): PollEvents 0x9414 with selector 0x12000012 returns
 * [propCode u32 = 0x12000012][width u32 = 4][value u32]. The value counted down by one per
 * second of recording (6343 -> 6263 during 80 s) and is 0xFFFFFFFF when not available.
 */
object PanasonicRemainingTimeCodec {
    const val SELECTOR = 0x12000012
    private const val MAX_SECONDS = 999L * 3600L

    fun decode(payload: ByteArray): Long? {
        if (payload.size < 12) return null
        val bb = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (bb.int != SELECTOR) return null
        if (bb.int != 4) return null
        val seconds = bb.int.toLong() and 0xFFFFFFFFL
        if (seconds == 0xFFFFFFFFL || seconds > MAX_SECONDS) return null
        return seconds
    }
}

object PanasonicRecordingStatus {
    const val STANDBY = 0x0000
    const val RECORDING = 0x0001
    const val PLAYING = 0x0002
    const val OTHER_PROCESS = 0x0003
    const val OTHER_PLAYING = 0x0004
    const val NOISE_REDUCTION = 0x0005
    const val DISPLAYING_MENU = 0x0006
    const val STREAMING = 0x0007

    /** libgphoto2 config.c labels 0x0002 as "Playing" and 0x0004 as "Other playing". */
    fun isPlayback(value: Int): Boolean = value == PLAYING || value == OTHER_PLAYING

    fun label(value: Int): String = when (value) {
        STANDBY -> "Standby"
        RECORDING -> "Recording"
        PLAYING -> "Playing"
        OTHER_PROCESS -> "Other process"
        OTHER_PLAYING -> "Other playing"
        NOISE_REDUCTION -> "Noise reduction"
        DISPLAYING_MENU -> "Displaying menu"
        STREAMING -> "Streaming"
        else -> "Unknown"
    }

    fun isKnown(value: Int): Boolean = value in STANDBY..STREAMING
}

/** Defines camera event identifiers used by the PTP session. */
object PanasonicEventCode {
    const val DEVICE_PROP_CHANGED = 0xC102
    const val OBJECT_ADDED = 0xC108
}

/** Defines Panasonic camera property identifiers. */
object PanasonicPropertyCode {
    // Panasonic movie quality mode (libgphoto2: MovConfig_Quality_Mode).
    const val MOVIE_QUALITY_MODE = 0x06000013
    const val PHOTO_STYLE = 0x02000010
    const val PHOTO_STYLE_PARAM = 0x02000011

    const val ISO = 0x02000020
    const val ISO_PARAM = 0x02000021
    const val ISO_UPPER_LIMIT = 0x02000022

    const val SHUTTER_SPEED = 0x02000030
    const val SHUTTER_SPEED_PARAM = 0x02000031
    const val SHUTTER_SPEED_RANGE_LIMIT = 0x02000032

    const val APERTURE = 0x02000040
    const val APERTURE_PARAM = 0x02000041
    const val APERTURE_RANGE_LIMIT = 0x02000042

    const val WHITE_BALANCE = 0x02000050
    const val WHITE_BALANCE_PARAM = 0x02000051
    const val WHITE_BALANCE_K_SET = 0x02000052

    const val CAMERA_MODE = 0x02000080
    const val CAMERA_MODE_DRIVE_MODE = 0x02000081
    const val CAMERA_MODE_MODE_POS = 0x02000082


    // libgphoto2 config.c: _get_Panasonic_ExpMode reads this 16-bit property;
    // values 0..3 are P/A/S/M respectively.
    const val EXPOSURE_MODE = 0x06000011

    const val IMAGE_MODE = 0x020000A0
    const val IMAGE_MODE_PARAM = 0x020000A1
    const val IMAGE_MODE_QUALITY = 0x020000A2
    const val IMAGE_MODE_ASPECT = 0x020000A3
}

/** Converts camera setting values between display and protocol representations. */
object PanasonicValueCodec {

    /**
     * ANGLE/ISO is not inferred from descriptor length alone. In particular, a
     * 270-byte descriptor can also be returned after changing the exposure mode
     * through the app; treating that size as ANGLE/ISO falsely locks S mode.
     * Keep SEC/ISO as the editable default until the camera provides a separately
     * verified ANGLE/ISO indicator.
     */
    @Volatile
    var shutterAngleMode: Boolean = false
        private set

    fun updateShutterModeFromDescriptorSize(size: Int) {
        when (size) {
            430, 270 -> {
                // Descriptor length alone is ambiguous and must not disable S/M.
                shutterAngleMode = false
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SHUTTER-MODUS: Descriptor ${size} Bytes; SEC/ISO-Regler bleibt freigegeben (Größe ist kein sicherer ANGLE/ISO-Nachweis)",
                )
            }
            else -> ConnectionDiagnostics.appendDiagnosticEntry(
                "SHUTTER-MODUS: unbekannte Descriptor-Größe ${size} Bytes; SEC/ISO-Regler bleibt freigegeben",
            )
        }
    }

    fun formatShutterValue(value: Int): String? {
        if (shutterAngleMode && value in 1..360) return "${value}°"
        // The live 0x02000030 scalar remains a shutter-time value on the S5
        // even when the option descriptor switches to the ANGLE/ISO layout.
        // Do not turn valid live values such as 0x0000C350 (50,000 -> 1/50)
        // into a hexadecimal fallback merely because the descriptor is in angle mode.
        return decodeShutterValue(value)
    }


    /** Encodes a shutter-speed display value into the integer representation expected by the camera. */
    fun encodeShutterValue(text: String): Int? {
        return when (text) {
            "bulb" -> 0xFFFFFFFF.toInt()
            "auto" -> 0x0FFFFFFE
            else -> {
                if (text.startsWith("1/")) {
                    val denominator = text.removePrefix("1/").toDoubleOrNull() ?: return null
                    if (denominator <= 0.0) return null
                    (denominator * 1000.0).roundToInt()
                } else {
                    val seconds = text.toDoubleOrNull() ?: return null
                    if (seconds < 0.0) return null
                    (seconds * 1000.0).roundToInt() or 0x80000000.toInt()
                }
            }
        }
    }

    /** Decodes the camera shutter-speed code into a readable display value. */
    fun decodeShutterValue(value: Int): String? {
        return when (value) {
            0xFFFFFFFF.toInt() -> "bulb"
            0x0FFFFFFF, 0x0FFFFFFE -> "auto"
            else -> {
                val negativeFlag = (value and 0x80000000.toInt()) != 0
                val magnitude = value and 0x7FFFFFFF
                // Time values are encoded as milliseconds multiplied by 1000. Filter zero values,
                // internal identifiers, and physically implausible ranges.
                if (negativeFlag) {
                    if (magnitude !in 1..60_000) return null
                } else {
                    if (magnitude !in 2_000..16_000_000) return null
                }
                val text = formatExposureDuration(magnitude)
                if (negativeFlag) text else "1/$text"
            }
        }
    }

    /** Formats an exposure duration in milliseconds as a camera-style shutter label. */
    private fun formatExposureDuration(millis: Int): String {
        return if (millis % 1000 == 0) {
            (millis / 1000).toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", millis / 1000.0)
        }
    }

    /**
     * Panasonic Lumix DC-S5 aperture PTP values (0x02000041) are f-number x 10,
     * not APEX x 512. Confirmed against a camera readback: f/2.8 returned 0x001C (28).
     * Keep this conversion separate from the live-view telemetry decoder.
     */
    fun encodeApertureValue(fNumber: Double): Int = (fNumber * 10.0).roundToInt()

    /** Decodes the 16-bit little-endian PTP aperture scalar after protocol parsing. */
    fun decodeApertureValue(value: Int): Double = value / 10.0

    /**
     * Validates an aperture option reported by the connected camera.
     *
     * Do not impose a globally fixed 1/3-stop table here: selectable f-numbers depend on
     * the attached lens and camera. Panasonic's capability descriptor is the source of truth.
     * The protocol represents an f-number multiplied by ten; zero is Auto. Keep only values
     * in a physically plausible range so descriptor metadata/sentinels are not shown as stops.
     */
    fun isApertureOptionSelectable(value: Int): Boolean {
        if (value == 0) return true // Auto
        val fNumber = decodeApertureValue(value)
        return fNumber.isFinite() && fNumber in 0.7..32.0
    }

    /** Formats an f-number using the display convention used by the monitor. */
    fun formatApertureValue(fNumber: Double): String {
        val text = if (abs(fNumber - fNumber.roundToInt()) < 0.001) {
            fNumber.roundToInt().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", fNumber)
        }
        return "f/$text"
    }

    // ------------------------------------------------------------------ ISO

    const val ISO_AUTO = 0xFFFFFFFF.toInt()
    const val ISO_AUTO_I = 0xFFFFFFFE.toInt()

    private val selectableIsoValues = setOf(
        50, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
        1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000,
        12800, 16000, 20000, 25600, 32000, 40000, 51200,
    )

    /** Returns whether an ISO code represents a selectable user-facing value. */
    fun isIsoOptionSelectable(value: Int): Boolean =
        value == ISO_AUTO || value == ISO_AUTO_I || value in selectableIsoValues

    /** Decodes the camera ISO code into a readable numeric value. */
    fun decodeIsoValue(value: Int): String = when (value) {
        ISO_AUTO -> "auto"
        ISO_AUTO_I -> "auto (i-ISO)"
        else -> value.toString()
    }

    /** Encodes a numeric ISO value into the camera protocol representation. */
    fun encodeIsoValue(text: String): Int? = when (text) {
        "auto" -> ISO_AUTO
        else -> text.toIntOrNull()
    }
}

/** Describes a supported camera preview stream configuration. */
data class PreviewStreamMode(
    val width: Int,
    val height: Int,
    val frameSize: Int,
    val fps: Int,
) {
    val label: String get() = "${width}x$height @ ${fps}fps"

    val pixels: Int get() = width * height
}

/** Collects Panasonic protocol identifiers and value conversion tables. */
object PanasonicProtocolCatalog {

    /** Empirically verified Lumix S5 mode-dial values from the read-only dial trace. */
    fun cameraModeLabel(value: Int?): String = when (value) {
        0x0000 -> "P"
        0x0001 -> "A"
        0x0002 -> "S"
        0x0003 -> "M"
        0x0005 -> "CV"
        0x0007 -> "iA"
        0x0008 -> "C1"
        0x0009 -> "C2"
        0x000A -> "C3"
        0x000C -> "S&Q"
        else -> "--"
    }

    val exposureMode: List<Pair<Int, String>> = listOf(
        0 to "P", 1 to "A", 2 to "S", 3 to "M",
        5 to "video", 7 to "iA", 8 to "C1", 9 to "C2", 10 to "C3", 12 to "S&Q",
    )

    /** White-balance names in the same order used by the camera display. */
    val whiteBalance: List<Pair<Int, String>> = listOf(
        0x0002 to "AWB",
        0x8014 to "AWBc",
        0x8015 to "AWBw",
        0x0004 to "Tageslicht",
        0x8008 to "Bewölkt",
        0x800F to "Schatten",
        0x0006 to "Glühlampe",
        0x0005 to "Leuchtstoff",
        0x800B to "WB-1",
        0x800C to "WB-2",
        0x800D to "WB-3",
        0x800E to "WB-4",
        0x8010 to "Manuell 1",
        0x8011 to "Manuell 2",
        0x8012 to "Manuell 3",
        0x8013 to "Manuell 4",
    )

    /** White-balance codes that allow Kelvin adjustment (Manual 1 through Manual 4). */
    val whiteBalanceKelvinCodes: IntRange = 0x8010..0x8013

    val photoStyle: List<Pair<Int, String>> = listOf(
        0 to "Standard",
        1 to "Vivid",
        2 to "Natural",
        3 to "Monochrome",
        4 to "Landscape",
        5 to "Portrait",
        14 to "Like709",
        15 to "L.Monochrome",
        16 to "HLG-2100",
        17 to "L.Monochrome D",
        18 to "Flat",
        19 to "MY PHOTOSTYLE 1",
        20 to "MY PHOTOSTYLE 2",
        21 to "MY PHOTOSTYLE 3",
        22 to "MY PHOTOSTYLE 4",
        40 to "V-Log",
        41 to "Cinelike D2",
        42 to "Cinelike V2",
        44 to "L.Classic Neo",
        45 to "L.Monochrome S",
        49 to "Realtime LUT",
        50 to "LEICA Monochrome",
    )

    val imageQuality: List<Pair<Int, String>> = listOf(
        0 to "fine", 1 to "standard", 2 to "raw", 3 to "raw+fine", 4 to "raw+standard",
    )

    val imageAspect: List<Pair<Int, String>> = listOf(
        1 to "4:3", 2 to "3:2", 3 to "16:9", 4 to "1:1", 10 to "65:24", 11 to "2:1",
    )

    val afMode: List<Pair<Int, String>> = emptyList()
    val afZone: List<Pair<Int, String>> = emptyList()

    /** Returns the display label associated with a Panasonic protocol code. */
    fun resolveNameForCode(table: List<Pair<Int, String>>, code: Int): String? =
        table.firstOrNull { it.first == code }?.second

    /** Returns the protocol code associated with a known display label. */
    fun resolveCodeForName(table: List<Pair<Int, String>>, name: String): Int? =
        table.firstOrNull { it.second == name }?.first
}
