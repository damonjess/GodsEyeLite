package com.gev.lite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tells a camera's picture apart from the "no signal" card its firmware paints
 * when it has nothing to send.
 *
 * The Insecam directory keeps a camera listed after its video source dies, and
 * the camera keeps answering: a valid 200 carrying a flat black, grey or blue
 * field with a small "no video" label. Both the reachability probe and the
 * player used to accept that as a live frame, so the globe carried pins that
 * could only ever open onto the card — the rows of "NO VIDEO" cameras inside a
 * city cluster.
 *
 * A card is synthetic, so almost every 8x8 block holds one tone and the block
 * averages barely move. Real frames never came close to either bound in 260
 * first frames pulled from the live catalog — pitch-black night cameras
 * included, because sensor noise still varies every block. Both tests are
 * required, so a dark scene, a flat wall or a hazy sky is not mistaken for a
 * card.
 */
internal object FrameQuality {
    /** Analysis runs on a frame this wide: enough to see structure, cheap to scan. */
    private const val SAMPLE_WIDTH = 640
    /** Pixels per side in one flatness sample. */
    private const val BLOCK = 8
    /** Luma range inside which a block counts as a single tone. */
    private const val FLAT_RANGE = 3
    /** Share of single-tone blocks above which the frame is a card, not a view. */
    private const val FLAT_SHARE = 0.85
    /** A card is one colour: block means barely move. */
    private const val MAX_MEAN_SPREAD = 8.0

    /** True when [bitmap] is one of those cards rather than a view of anything. */
    fun isPlaceholder(bitmap: Bitmap): Boolean {
        val scaled = if (bitmap.width > SAMPLE_WIDTH) {
            val height = (bitmap.height.toDouble() * SAMPLE_WIDTH / bitmap.width)
                .roundToInt()
                .coerceAtLeast(BLOCK)
            Bitmap.createScaledBitmap(bitmap, SAMPLE_WIDTH, height, false)
        } else {
            null
        }
        val frame = scaled ?: bitmap
        return try {
            val pixels = IntArray(frame.width * frame.height)
            frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            isPlaceholder(pixels, frame.width, frame.height)
        } finally {
            scaled?.recycle()
        }
    }

    /** The pixel rule on its own, so the thresholds can be tested without a device. */
    fun isPlaceholder(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width < BLOCK || height < BLOCK || pixels.size < width * height) return false
        var flat = 0
        var blocks = 0
        var sum = 0.0
        var sumSquares = 0.0
        var y = 0
        while (y + BLOCK <= height) {
            var x = 0
            while (x + BLOCK <= width) {
                var low = 255
                var high = 0
                var total = 0
                for (row in y until y + BLOCK) {
                    val base = row * width
                    for (column in x until x + BLOCK) {
                        val value = pixels[base + column]
                        val red = value shr 16 and 0xFF
                        val green = value shr 8 and 0xFF
                        val blue = value and 0xFF
                        val luma = (red * 299 + green * 587 + blue * 114) / 1000
                        if (luma < low) low = luma
                        if (luma > high) high = luma
                        total += luma
                    }
                }
                if (high - low <= FLAT_RANGE) flat++
                val mean = total.toDouble() / (BLOCK * BLOCK)
                sum += mean
                sumSquares += mean * mean
                blocks++
                x += BLOCK
            }
            y += BLOCK
        }
        if (blocks == 0) return false
        val mean = sum / blocks
        val spread = sqrt((sumSquares / blocks - mean * mean).coerceAtLeast(0.0))
        return flat.toDouble() / blocks >= FLAT_SHARE && spread <= MAX_MEAN_SPREAD
    }

    /**
     * Decodes a JPEG small enough to scan. Returns null when the bytes do not
     * hold a picture; callers treat that as "cannot judge", never as a card.
     */
    fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= SAMPLE_WIDTH) sampleSize *= 2
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize },
        )
    }
}
