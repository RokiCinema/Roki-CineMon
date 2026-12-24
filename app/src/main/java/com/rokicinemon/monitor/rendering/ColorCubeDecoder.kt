package com.rokicinemon.monitor.rendering

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Parses user-provided 3D LUT (.cube) files for OpenGL ES 3.0 GL_TEXTURE_3D uploading.
 * Supports standard 17x, 33x, and 64x LUT sizes.
 */
class ColorCubeProfile(
    val size: Int,
    val buffer: ByteBuffer
)

/** Reads user-provided 3D LUT cube data. */
object ColorCubeDecoder {

    /** Decodes the supplied binary or text input into the structured data used by this component. */
    fun decodeInput(inputStream: InputStream): ColorCubeProfile {
        val reader = BufferedReader(InputStreamReader(inputStream))
        var lutSize = 0
        val rawValues = mutableListOf<Float>()

        reader.useLines { lines ->
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue
                }

                if (trimmed.startsWith("LUT_3D_SIZE")) {
                    val parts = trimmed.split("\\s+".toRegex())
                    if (parts.size >= 2) {
                        lutSize = parts[1].toIntOrNull() ?: 0
                    }
                    continue
                }

                if (trimmed.startsWith("TITLE") ||
                    trimmed.startsWith("DOMAIN_MIN") ||
                    trimmed.startsWith("DOMAIN_MAX") ||
                    trimmed.startsWith("LUT_1D_SIZE")
                ) {
                    continue
                }

                val rgbTokens = trimmed.split("\\s+".toRegex())
                if (rgbTokens.size >= 3) {
                    val r = rgbTokens[0].toFloatOrNull()
                    val g = rgbTokens[1].toFloatOrNull()
                    val b = rgbTokens[2].toFloatOrNull()
                    if (r != null && g != null && b != null) {
                        rawValues.add(r)
                        rawValues.add(g)
                        rawValues.add(b)
                    }
                }
            }
        }

        require(lutSize > 0) { "Invalid or missing LUT_3D_SIZE in .cube file" }
        val expectedEntries = lutSize * lutSize * lutSize * 3
        require(rawValues.size >= expectedEntries) {
            "Insufficient LUT data: expected $expectedEntries floats, found ${rawValues.size}"
        }

        val byteBuffer = ByteBuffer.allocateDirect(expectedEntries).order(ByteOrder.nativeOrder())
        for (i in 0 until expectedEntries) {
            val clamped = min(1.0f, max(0.0f, rawValues[i]))
            byteBuffer.put((clamped * 255.0f).toInt().toByte())
        }
        byteBuffer.position(0)

        return ColorCubeProfile(lutSize, byteBuffer)
    }


}
