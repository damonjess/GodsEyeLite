package com.gev.lite

import java.util.Locale

/**
 * Decides which directory cameras can honestly be drawn on the globe.
 *
 * Opentopia publishes a coordinate per camera, but it is IP geolocation, and the
 * directories hand their IPs the provider's default point. On the live catalog
 * 2,163 cameras shared only 942 points: 200 of them sat on `37.751, -97.822`
 * (the provider's United States centroid, in Kansas) while their own names said
 * Atlanta, Fort Myers, San Antonio and Akureyri — and one said Selinsgrove, a
 * town in Pennsylvania. A pin like that is worse than no pin: it promises a
 * camera somewhere it is not, and it buries real cameras under a stack nobody
 * can pick apart.
 *
 * The name carries the one location hint that is not IP-derived — Opentopia
 * builds it as `title · city · country`. So a shared point is judged by the
 * cities its cameras claim:
 *
 *  - most of them agree on one city: the point is that city's IP block. Keep
 *    that city's cameras and drop the rest, which are somewhere else entirely.
 *    A camera whose name carries no city keeps the point as well — it cannot
 *    argue with the majority — though it does count towards the share;
 *  - they name many different cities: the point is a country or regional
 *    default, so it locates nobody. Drop all of them.
 *
 * Cameras on their own point are left alone: nothing contradicts them, and
 * dropping them would cost a lot for no evidence. [PinSpiral] then spreads
 * whatever survives, so a city's cameras are separate pins instead of one.
 */
internal object CameraPlacement {

    /** ~11 m buckets: only cameras on the very same point are compared. */
    private const val BUCKET_SCALE = 10_000.0

    /**
     * How much of a point's cameras must name the same city before the point is
     * read as that city's IP block. Below this the point is a wider default and
     * cannot place anything.
     */
    internal const val CITY_SHARE = 0.6

    /** The city part of an Opentopia label (`title · city · country`). */
    internal fun cityOf(name: String): String {
        val parts = name.split(" · ")
        return if (parts.size >= 3) parts[parts.size - 2].trim() else ""
    }

    internal fun placeable(cameras: List<CctvCamera>): List<CctvCamera> {
        if (cameras.size < 2) return cameras

        val buckets = LinkedHashMap<String, MutableList<Int>>()
        cameras.forEachIndexed { index, camera ->
            val key = "${(camera.lat * BUCKET_SCALE).toLong()}:${(camera.lon * BUCKET_SCALE).toLong()}"
            buckets.getOrPut(key) { ArrayList() }.add(index)
        }

        val drop = BooleanArray(cameras.size)
        for (indices in buckets.values) {
            if (indices.size < 2) continue
            val cities = indices.map { cityOf(cameras[it].name).lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
            // No city anywhere on this point: nothing to compare, so leave it be.
            if (cities.isEmpty()) continue

            val top = cities.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: continue
            if (top.value.toDouble() / indices.size < CITY_SHARE) {
                // Cameras from many towns on one point: a country default.
                indices.forEach { drop[it] = true }
                continue
            }
            for (index in indices) {
                val city = cityOf(cameras[index].name).lowercase(Locale.US)
                // A nameless camera keeps the point; a named one that disagrees
                // with the majority is somewhere else.
                if (city.isNotEmpty() && city != top.key) drop[index] = true
            }
        }

        return cameras.filterIndexed { index, _ -> !drop[index] }
    }
}
