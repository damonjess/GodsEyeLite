package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Insecam publishes city-level GeoIP coordinates, so many cameras share a point
 * exactly — a third of the cameras sampled do. Spreading those apart is what
 * keeps them clickable, but a spread that grows with the crowd is
 * indistinguishable from a camera in the wrong place: the user reported both
 * complaints in one sentence.
 */
class InsecamJitterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { InsecamRepository(tmp.newFolder()) }

    private fun entry(id: String, lat: Double, lon: Double) =
        InsecamEntry("insecam:$id", "cam $id", lat, lon, "http://10.0.0.1:80/snap.jpg", "IT")

    private fun km(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val r = 6371.0
        val p1 = Math.toRadians(aLat)
        val p2 = Math.toRadians(bLat)
        val dp = p2 - p1
        val dl = Math.toRadians(bLon - aLon)
        val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * asin(sqrt(h))
    }

    @Test
    fun aCameraWithItsOwnCoordinatesIsNeverMoved() {
        val out = repo.applySpiralJitter(
            listOf(entry("1", 45.4642, 9.1900), entry("2", 45.4643, 9.1901)),
        )

        assertEquals(45.4642, out[0].lat, 0.0)
        assertEquals(9.1900, out[0].lon, 0.0)
        assertEquals("11 m apart is not the same point", 45.4643, out[1].lat, 0.0)
        assertEquals(9.1901, out[1].lon, 0.0)
    }

    @Test
    fun camerasSharingOnePointAreSpreadApart() {
        val shared = (1..8).map { entry("$it", 45.4642, 9.1900) }

        val out = repo.applySpiralJitter(shared)

        assertEquals("the first keeps the published point", 45.4642, out[0].lat, 0.0)
        assertTrue("the rest move off it", out.drop(1).all { it.lat != 45.4642 || it.lon != 9.1900 })
        assertTrue("and no two land on each other", out.map { it.lat to it.lon }.toSet().size == out.size)
    }

    @Test
    fun aCrowdedPointStaysWithinAKilometre() {
        // The old spiral reached 5.5 km at a hundred cameras; a city bucket in
        // Insecam regularly holds that many.
        val shared = (1..300).map { entry("$it", 45.4642, 9.1900) }

        val out = repo.applySpiralJitter(shared)

        val worst = out.maxOf { km(45.4642, 9.1900, it.lat, it.lon) }
        assertTrue("worst displacement was $worst km", worst <= 1.05)
    }

    @Test
    fun aCrowdedPointIsNotPushedOntoOneRim() {
        // The first cap piled every camera past the fourth onto the same radius,
        // which reads as a ring rather than a crowd.
        val shared = (1..120).map { entry("$it", 45.4642, 9.1900) }

        val out = repo.applySpiralJitter(shared)

        val radii = out.map { km(45.4642, 9.1900, it.lat, it.lon) }
        val distinct = radii.map { (it * 100).toInt() }.toSet().size
        assertTrue("only $distinct distinct radii: the stack collapsed onto a rim", distinct >= 15)
        assertTrue("the spread still uses the disc", radii.max() > 0.5)
    }

    @Test
    fun aSmallStackStaysTight() {
        val shared = (1..3).map { entry("$it", 45.4642, 9.1900) }

        val out = repo.applySpiralJitter(shared)

        val worst = out.maxOf { km(45.4642, 9.1900, it.lat, it.lon) }
        assertTrue("three cameras need no wide spread, got $worst km", worst <= 0.6)
        assertTrue("but they do separate", worst > 0.1)
    }

    @Test
    fun everyCameraKeepsItsPlace() {
        val shared = (1..40).map { entry("$it", -33.8688, 151.2093) }

        val out = repo.applySpiralJitter(shared)

        assertEquals("nothing dropped", 40, out.size)
        assertEquals("ids intact", shared.map { it.id }, out.map { it.id })
        assertTrue("nothing left the hemisphere", out.all { it.lat in -85.0..85.0 && it.lon in -180.0..180.0 })
    }

    @Test
    fun separateCitiesAreSpreadSeparately() {
        val out = repo.applySpiralJitter(
            listOf(
                entry("1", 45.4642, 9.1900),
                entry("2", 45.4642, 9.1900),
                entry("3", 41.9028, 12.4964),
                entry("4", 41.9028, 12.4964),
            ),
        )

        assertEquals("Rome's first pin is untouched by Milan's crowd", 41.9028, out[2].lat, 0.0)
        assertEquals(12.4964, out[2].lon, 0.0)
    }
}
