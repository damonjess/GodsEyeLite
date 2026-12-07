package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The whole Opentopia path, from catalog to pins: unplaceable cameras go, and
 * what is left never puts two cameras on one dot.
 */
class OpentopiaPlacementTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { OpentopiaRepository(tmp.newFolder()) }

    private fun camera(id: Int, city: String, lat: Double, lon: Double) = CctvCamera(
        id = "opentopia:$id",
        pack = "opentopia",
        name = "Webcam $id · $city · United States",
        lat = lat,
        lon = lon,
        imageUrl = "https://images.opentopia.com/cams/$id/big.jpg",
        credit = "Opentopia (public webcams)",
    )

    @Test
    fun theKansasStackIsGoneAndTheCityCamerasAreSeparatePins() {
        val kansas = listOf("Atlanta", "Chicago", "Dallas", "Miami", "Seattle")
            .mapIndexed { index, city -> camera(index, city, 37.751, -97.822) }
        val tokyo = (100 until 130).map { camera(it, "Tokyo", 35.6502, 139.6939) }

        val placed = repo.placeOnGlobe(kansas + tokyo)

        assertEquals("only Tokyo survives", 30, placed.size)
        assertEquals("and none of them sit on the same point", 30, placed.map { it.lat to it.lon }.toSet().size)
        assertTrue("the first keeps the directory's point", placed.any { it.lat == 35.6502 && it.lon == 139.6939 })
        assertTrue(
            "nobody is left in Kansas",
            placed.none { it.lat > 37.0 && it.lat < 38.5 && it.lon < -96.0 },
        )
    }
}
