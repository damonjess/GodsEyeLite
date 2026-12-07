package com.gev.lite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The card detector decides which pins leave the globe, so it has to keep real
 * pictures — including ones that are almost entirely dark — and only reject the
 * synthetic "no signal" card a camera draws in place of a picture.
 */
class FrameQualityTest {

    private val width = 640
    private val height = 480

    private fun grey(value: Int): Int =
        (0xFF shl 24) or (value shl 16) or (value shl 8) or value

    private fun frame(pixel: (Int, Int) -> Int): IntArray {
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) pixels[row + x] = pixel(x, y)
        }
        return pixels
    }

    @Test
    fun aUniformBlackFrameIsACard() {
        assertTrue(FrameQuality.isPlaceholder(frame { _, _ -> grey(0) }, width, height))
    }

    @Test
    fun aBlackCardWithItsLabelIsStillACard() {
        // The real label is a small "no video" line — about 40x7 on this frame,
        // 0.1% of it — in the corner of an otherwise perfectly flat field.
        val pixels = frame { x, y ->
            grey(if (x in 8..47 && y in 8..14) 220 else 0)
        }

        assertTrue(FrameQuality.isPlaceholder(pixels, width, height))
    }

    @Test
    fun aSolidBlueOrGreyFrameIsACard() {
        val blue = frame { _, _ -> (0xFF shl 24) or (0x20 shl 16) or (0x30 shl 8) or 0xC0 }
        assertTrue(FrameQuality.isPlaceholder(blue, width, height))
        assertTrue(FrameQuality.isPlaceholder(frame { _, _ -> grey(128) }, width, height))
    }

    @Test
    fun aNoisyNightFrameIsNotACard() {
        // A real night camera is nearly black, but every block still carries
        // sensor noise: this is the case a brightness rule would get wrong.
        val pixels = frame { x, y -> grey(4 + ((x * 37 + y * 91) % 22)) }

        assertFalse(FrameQuality.isPlaceholder(pixels, width, height))
    }

    @Test
    fun aSceneWithALargeFlatWallIsNotACard() {
        // Two thirds of the frame is a blank wall; the rest is a lit scene. A
        // flat-share-only rule would call this a card.
        val pixels = frame { x, y ->
            if (x < width * 2 / 3) grey(70) else grey(40 + ((x * 31 + y * 17) % 160))
        }

        assertFalse(FrameQuality.isPlaceholder(pixels, width, height))
    }

    @Test
    fun aSmoothGradientIsNotACard() {
        // Flat blocks everywhere, but the frame as a whole is not one colour.
        val pixels = frame { x, _ -> grey(20 + x * 200 / width) }

        assertFalse(FrameQuality.isPlaceholder(pixels, width, height))
    }

    @Test
    fun aFrameTooSmallToJudgeIsNotACard() {
        assertFalse(FrameQuality.isPlaceholder(IntArray(4 * 4), 4, 4))
    }
}
