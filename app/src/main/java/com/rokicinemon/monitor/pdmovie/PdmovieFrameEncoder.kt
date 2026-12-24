package com.rokicinemon.monitor.pdmovie

import java.util.Locale

/**
 * Experimental encoder reconstructed from the supplied REMOTE AIR analysis.
 * It deliberately does not perform BLE I/O. Axis frames require the still-unknown
 * runMark prefix and are therefore only emitted when the caller supplies it.
 */
object PdmovieFrameEncoder {
    fun xorChecksum(bytes: ByteArray): Int = bytes.fold(0) { acc, byte ->
        acc xor (byte.toInt() and 0xFF)
    }

    /** Builds the simple @A command frame described for cmda:yb1...yb7:. */
    fun buildButtonFrame(command: Int, flags: List<Boolean> = emptyList()): ByteArray {
        require(command in 0..0xFF) { "command must be one byte" }
        require(flags.size <= 7) { "at most seven flag bits are supported" }
        var value = command
        flags.forEachIndexed { index, enabled ->
            if (enabled) value = value or (1 shl (index + 1))
        }
        return finishAsciiFrame("@A${hex(value, 2)}")
    }

    /**
     * Encodes one axis value using the reported smallPrint() byte-pair swap.
     * This is only a component encoder; it is not by itself a verified motor command.
     */
    fun smallPrint(value: Int): String {
        require(value in 0..0xFFFF) { "axis value must fit in unsigned 16-bit range" }
        val h = hex(value, 4)
        return h.substring(2, 4) + h.substring(0, 2)
    }

    /**
     * Builds an ASCII multi-axis frame when a runMark prefix is supplied.
     * Values of -1 are omitted. Direction false uses maxValue - value, as reported.
     * The markChar/runMark pair and axis ordering must be established from the app
     * before this output is sent to hardware.
     */
    fun buildAxisFrame(
        markChar: Char,
        runMark: String,
        axisValues: List<Int>,
        maxValue: Int,
        forward: List<Boolean>
    ): ByteArray {
        require(axisValues.size == forward.size) { "each axis needs a direction flag" }
        require(maxValue in 0..0xFFFF) { "maxValue must fit in unsigned 16-bit range" }
        val payload = buildString {
            axisValues.forEachIndexed { index, value ->
                if (value != -1) {
                    require(value in 0..maxValue) { "axis[$index] outside 0..maxValue" }
                    val adjusted = if (forward[index]) value else maxValue - value
                    append(smallPrint(adjusted))
                }
            }
        }
        return finishAsciiFrame("@$markChar$runMark$payload")
    }

    /**
     * Experimental one-axis probe based on the disassembled locationPrint layout.
     * The mark character 3 is confirmed from the original REMOTE AIR locationPrint formatter; base runMark and axis mapping remain experimental.
     * A small target offset around midpoint is used rather than an endpoint command.
     */
    fun buildCandidateAxisProbe(axis: Int, direction: Int): ByteArray {
        require(axis in 0..5) { "axis must be 0..5" }
        require(direction == -1 || direction == 1) { "direction must be -1 or 1" }
        val values = MutableList(6) { -1 }
        val forward = MutableList(6) { true }
        values[axis] = 0x8000 + (direction * 0x0100)
        var runMark = 0x01 // candidate base bit; axes 2..6 are added by runMark flags
        if (axis >= 1) runMark = runMark or (1 shl (axis + 1))
        return buildAxisFrame('3', hex(runMark, 2), values, 0xFFFF, forward)
    }


    /**
     * Intermediate absolute targets for a speed-controlled A/B move.
     * The BLE controller sends each target only after the previous write is acknowledged.
     */
    fun buildPositionRamp(
        start: Int,
        target: Int,
        maxStep: Int = 250,
        minPosition: Int = 0
    ): List<Int> {
        require(start >= 0 && target >= 0) { "positions must be non-negative" }
        require(maxStep > 0) { "maxStep must be positive" }
        require(minPosition >= 0) { "minimum position must be non-negative" }

        // When leaving LIDAR mode, the UI's last position is zero and lies below the
        // normal manual-focus range. Send the first legal manual position explicitly
        // before continuing the ramp, so the first A/B tap exits the LIDAR range.
        val safeStart = start.coerceAtLeast(minPosition)
        val safeTarget = target.coerceAtLeast(minPosition)
        if (safeStart == safeTarget) {
            return if (start < minPosition && target >= minPosition) listOf(minPosition) else emptyList()
        }

        val distance = safeTarget - safeStart
        val steps = kotlin.math.ceil(kotlin.math.abs(distance).toDouble() / maxStep).toInt().coerceAtLeast(1)
        val ramp = (1..steps).map { step -> safeStart + (distance * step / steps) }
        return if (start < minPosition) listOf(minPosition) + ramp else ramp
    }

    /** PDMotor focus range configured by RokiCineMon: 0..15500. LE bytes, XOR over ASCII body. */
    fun buildPositionCommand(position: Int, maxPosition: Int = 15500): ByteArray {
        require(maxPosition in 1..15500) { "maxPosition must be in 1..15500" }
        require(position in 0..maxPosition) { "position must be in 0..maxPosition" }
        val low = position and 0xFF
        val high = (position ushr 8) and 0xFF
        val body = "@100%02X%02X".format(Locale.US, low, high)
        val checksum = xorChecksum(body.toByteArray(Charsets.US_ASCII))
        return (body + "%02X\n".format(Locale.US, checksum)).toByteArray(Charsets.US_ASCII)
    }

    /** Exact handshake packets documented by Av32000/pdmotor. */
    fun handshakePackets(): List<ByteArray> = listOf(
        "@00070\n", "@13F04\n", "@83F0D\n"
    ).map { it.toByteArray(Charsets.US_ASCII) }

    fun calibrationCommand(): ByteArray = "@0FF70\n".toByteArray(Charsets.US_ASCII)

    private fun finishAsciiFrame(body: String): ByteArray {
        val bodyBytes = body.toByteArray(Charsets.US_ASCII)
        val checksum = xorChecksum(bodyBytes)
        val complete = body + hex(checksum, 2) + "\r\n"
        return complete.toByteArray(Charsets.US_ASCII)
    }

    private fun hex(value: Int, width: Int): String =
        String.format(Locale.US, "%0${width}x", value)
}
