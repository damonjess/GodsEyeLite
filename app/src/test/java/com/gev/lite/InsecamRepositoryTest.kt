package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The previous version of this test called `load()` against the live directory,
 * so a unit-test run performed a full crawl of insecam.org: minutes of network
 * traffic in CI, and a guaranteed failure offline. A catalog that is fresh on
 * disk needs no crawl at all, which is both the behaviour worth testing and the
 * one that runs anywhere.
 */
class InsecamRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun seedCatalog(dir: File, ids: List<String>, now: Long = System.currentTimeMillis()) {
        val arr = JSONArray()
        ids.forEachIndexed { index, id ->
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("name", "Osaka · Japan · Canon $index")
                    .put("lat", 34.69389 + index)
                    .put("lon", 135.50222)
                    .put("streamUrl", "http://10.0.0.$index:80/snap.jpg")
                    .put("country", "Japan"),
            )
        }
        val payload = JSONObject()
            .put("complete", true)
            .put("sweptAt", now)
            .put("deltaAt", now)
            .put("entries", arr)
        File(dir, "insecam_catalog_v3.json").writeText(payload.toString())
    }

    @Test
    fun loadsAFreshCatalogWithoutCrawling() {
        val dir = tempFolder.newFolder()
        seedCatalog(dir, listOf("insecam:1", "insecam:2"))

        // With a complete, just-swept catalog neither the delta poll nor the full
        // sweep is due, so this returns from disk and never touches the network.
        val loaded = InsecamRepository(dir).load()

        assertEquals(2, loaded.size)
        assertEquals(listOf("insecam:1", "insecam:2"), loaded.map { it.id })
    }

    @Test
    fun anEmptyCacheIsNotInvented() {
        val dir = tempFolder.newFolder()

        assertEquals(0, InsecamRepository(dir).readCache()?.entries?.size ?: 0)
    }
}
