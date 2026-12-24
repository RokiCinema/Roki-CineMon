package com.rokicinemon.monitor.pdmovie

import org.junit.Assert.assertEquals
import org.junit.Test

class PdmovieFrameEncoderTest {
    @Test fun xorExampleIsCorrect() {
        assertEquals(0x51, PdmovieFrameEncoder.xorChecksum("@A1a".toByteArray(Charsets.US_ASCII)))
    }

    @Test fun simpleFrameHasCrLfAndXor() {
        val frame = PdmovieFrameEncoder.buildButtonFrame(0x1A).toString(Charsets.US_ASCII)
        assertEquals("@A1a51\r\n", frame)
    }

    @Test fun flagBitsAreOrCombined() {
        val frame = PdmovieFrameEncoder.buildButtonFrame(0x10, listOf(true, false)).toString(Charsets.US_ASCII)
        assertEquals("@A12", frame.substring(0, 4))
    }

    @Test fun smallPrintSwapsBytePairs() {
        assertEquals("3412", PdmovieFrameEncoder.smallPrint(0x1234))
    }

    @Test fun axisFrameAppliesReverseAndSkipsMinusOne() {
        val frame = PdmovieFrameEncoder.buildAxisFrame('X', "M", listOf(0x1234, -1, 0x0010), 0x00FF, listOf(true, true, false))
            .toString(Charsets.US_ASCII)
        // 0x1234 -> 3412; reverse 0x00FF - 0x0010 = 0x00EF -> ef00
        assertEquals("@XM3412ef00", frame.substring(0, frame.length - 4))
    }
    @Test fun positionRampEndsAtTargetAndMovesInSmallSteps() {
        val positions = PdmovieFrameEncoder.buildPositionRamp(0, 1000)
        assertEquals(4, positions.size)
        assertEquals(listOf(250, 500, 750, 1000), positions)
    }

    @Test fun positionRampSupportsReverseMoves() {
        val positions = PdmovieFrameEncoder.buildPositionRamp(1000, 0)
        assertEquals(listOf(750, 500, 250, 0), positions)
    }

    @Test fun positionRampDoesNotSendWhenAlreadyAtTarget() {
        assertEquals(emptyList<Int>(), PdmovieFrameEncoder.buildPositionRamp(500, 500))
    }


    @Test fun abSpeedIntervalIsSlowerAtLevelOneAndFasterAtLevelFifteen() {
        assertEquals(130L, pdmoviePositionIntervalMs(1))
        assertEquals(94L, pdmoviePositionIntervalMs(5))
        assertEquals(4L, pdmoviePositionIntervalMs(15))
    }

    @Test fun abSpeedIntervalClampsOutsideSupportedRange() {
        assertEquals(130L, pdmoviePositionIntervalMs(0))
        assertEquals(4L, pdmoviePositionIntervalMs(99))
    }

    @Test fun positionRampLeavesLidarRangeThroughFirstLegalManualPosition() {
        assertEquals(listOf(500, 750, 1000), PdmovieFrameEncoder.buildPositionRamp(0, 1000, minPosition = 500))
    }

    @Test fun positionRampToManualMinimumSendsMinimumOnceWhenLeavingLidar() {
        assertEquals(listOf(500), PdmovieFrameEncoder.buildPositionRamp(0, 500, minPosition = 500))
    }
}

