package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Opentopia's coordinates are IP geolocation, and the provider hands a whole
 * country one default point. On the live catalog 200 cameras sat on the US
 * centroid in Kansas while naming 106 different cities, so the globe showed a
 * cluster of pins that could not be trusted and could not be told apart. These
 * tests pin down when a coordinate is allowed to become a pin.
 */
class CameraPlacementTest {

    private fun camera(id: Int, city: String?, lat: Double, lon: Double): CctvCamera {
        val name = if (city == null) {
            "Webcam #$id"
        } else {
            "Camera $id · $city · United States"
        }
        return CctvCamera(
            id = "opentopia:$id",
            pack = "opentopia",
            name = name,
            lat = lat,
            lon = lon,
            imageUrl = "https://images.opentopia.com/cams/$id/big.jpg",
            credit = "Opentopia (public webcams)",
        )
    }

    @Test
    fun aCountryDefaultLosesEveryCamera() {
        val cities = listOf(
            "Atlanta", "Fort Myers", "San Antonio", "Selinsgrove", "Hurricane",
            "Akureyri", "San Jose", "Santa Clara", "Chicago", "Prescott",
        )
        val stack = cities.mapIndexed { index, city -> camera(index, city, 37.751, -97.822) }

        val placed = CameraPlacement.placeable(stack)

        assertEquals("ten towns on one point is not a location", 0, placed.size)
    }

    @Test
    fun aCitysIpBlockKeepsItsOwnCameras() {
        val tokyo = (1..9).map { camera(it, "Tokyo", 35.6502, 139.6939) }
        val elsewhere = camera(10, "Osaka", 35.6502, 139.6939)

        val placed = CameraPlacement.placeable(tokyo + elsewhere)

        assertEquals(9, placed.size)
        assertTrue("the Osaka camera is 400 km from that point", placed.none { it.id == "opentopia:10" })
    }

    @Test
    fun aCameraOnItsOwnPointIsNeverDropped() {
        val lone = camera(1, "Hammerfest", 71.004204, 23.901899)

        assertEquals(listOf(lone), CameraPlacement.placeable(listOf(lone)))
    }

    @Test
    fun twoCamerasOnOnePointAreKeptWhenTheirNamesCarryNoCity() {
        val a = camera(1, null, 40.0, -75.0)
        val b = camera(2, null, 40.0, -75.0)

        assertEquals(2, CameraPlacement.placeable(listOf(a, b)).size)
    }

    @Test
    fun aPointBelowTheAgreementThresholdPlacesNobody() {
        // Three towns among five cameras is 60 %, the boundary itself: this
        // case is just under it at 4/7 (57 %) and must not keep the majority.
        val stack = listOf(
            camera(1, "Tokyo", 35.0, 139.0),
            camera(2, "Tokyo", 35.0, 139.0),
            camera(3, "Tokyo", 35.0, 139.0),
            camera(4, "Tokyo", 35.0, 139.0),
            camera(5, "Osaka", 35.0, 139.0),
            camera(6, "Niigata", 35.0, 139.0),
            camera(7, "Sapporo", 35.0, 139.0),
        )

        assertEquals(0, CameraPlacement.placeable(stack).size)
    }

    @Test
    fun theCityIsReadFromTheLabelOpenTopiaBuilds() {
        assertEquals(
            "Fort Myers",
            CameraPlacement.cityOf("JetBlue Park at Fenway South · Fort Myers · United States"),
        )
        assertEquals("", CameraPlacement.cityOf("Webcam #19714"))
    }
}
