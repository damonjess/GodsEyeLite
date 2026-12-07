package com.gev.lite

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fans out cameras that share one coordinate so they do not collapse into a
 * single dot.
 *
 * Both camera directories geolocate by IP, and a whole city — sometimes a whole
 * country — can end up on the same point. Drawing that as one pin hides the
 * cameras behind it and makes a tap a lottery, so every camera after the first
 * is nudged onto a golden-angle spiral around the shared point. Applied on the
 * way out to the globe only: the caches keep the raw coordinates, so repeated
 * loads cannot keep drifting the same pin.
 *
 * Shared by the Insecam and Opentopia catalogs, which carry different types;
 * [lat]/[lon]/[relocate] let one implementation serve both.
 */
internal object PinSpiral {

    /** Buckets are ~11 m, so only cameras on the very same point move. */
    private const val BUCKET_SCALE = 10_000.0

    /** Radius of the spreading disc in degrees: about a kilometre. */
    private const val MAX_JITTER_DEGREES = 0.009

    private const val GOLDEN_ANGLE = 2.3999632

    /**
     * Floor on the divisor. A spiral whose radius depends only on the camera's
     * index piles everything past the fourth onto the cap and turns a stack
     * into a dense ring, so three cameras huddle a few hundred metres apart
     * while a hundred still fill the kilometre.
     */
    private const val MIN_DIVISOR = 12

    fun <T> spread(
        items: List<T>,
        lat: (T) -> Double,
        lon: (T) -> Double,
        relocate: (T, Double, Double) -> T,
    ): List<T> {
        if (items.size < 2) return items

        fun bucketOf(item: T): String =
            "${(lat(item) * BUCKET_SCALE).toLong()}:${(lon(item) * BUCKET_SCALE).toLong()}"

        // The bucket's size is needed up front, so count it in a first pass.
        val totals = HashMap<String, Int>()
        for (item in items) {
            val key = bucketOf(item)
            totals[key] = (totals[key] ?: 0) + 1
        }

        val seen = HashMap<String, Int>()
        return items.map { item ->
            val key = bucketOf(item)
            val index = seen.getOrDefault(key, 0)
            seen[key] = index + 1
            val count = totals[key] ?: 1
            if (index == 0 || count <= 1) {
                item
            } else {
                // Radius rises with the square root of the camera's share of the
                // stack, so seven cameras land at seven different distances
                // instead of all on one rim.
                val angle = index * GOLDEN_ANGLE
                val radius = MAX_JITTER_DEGREES * sqrt(index.toDouble() / max(count, MIN_DIVISOR))
                relocate(
                    item,
                    (lat(item) + radius * sin(angle)).coerceIn(-85.0, 85.0),
                    (lon(item) + radius * cos(angle)).coerceIn(-180.0, 180.0),
                )
            }
        }
    }
}
