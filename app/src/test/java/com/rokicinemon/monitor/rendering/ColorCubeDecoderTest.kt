package com.rokicinemon.monitor.rendering

import java.io.ByteArrayInputStream

/** Checks 3D color-cube parsing and built-in log conversion data. */
class ColorCubeDecoderTest {

    /** Fails the test when the expected and actual values differ. */
    private fun assertEquals(expected: Any, actual: Any) {
        check(expected == actual) { "Expected $expected, got $actual" }
    }


    /** Verifies parsing of a small 3D LUT cube file. */
    fun verifyCubeFileParsing() {
        val cubeContent = """
            # Title comment
            TITLE "Test LUT"
            LUT_3D_SIZE 2
            DOMAIN_MIN 0.0 0.0 0.0
            DOMAIN_MAX 1.0 1.0 1.0
            
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()

        val stream = ByteArrayInputStream(cubeContent.toByteArray())
        val lut = ColorCubeDecoder.decodeInput(stream)

        assertEquals(2, lut.size)
        assertEquals(2 * 2 * 2 * 3, lut.buffer.capacity())
        // First entry: 0 0 0
        assertEquals(0.toByte(), lut.buffer.get(0))
        assertEquals(0.toByte(), lut.buffer.get(1))
        assertEquals(0.toByte(), lut.buffer.get(2))
        // Second entry: 1.0 0.0 0.0 -> 255 0 0
        assertEquals((-1).toByte(), lut.buffer.get(3)) // 255 as signed byte is -1
        assertEquals(0.toByte(), lut.buffer.get(4))
        assertEquals(0.toByte(), lut.buffer.get(5))
    }

    companion object {
        @JvmStatic
        /** Runs the local test checks for this component. */
        fun main(args: Array<String>) {
            val runner = ColorCubeDecoderTest()
            runner.verifyDefaultLogConversionCube()
            runner.verifyCubeFileParsing()
            println("All ColorCubeDecoder tests passed successfully!")
        }
    }
}
