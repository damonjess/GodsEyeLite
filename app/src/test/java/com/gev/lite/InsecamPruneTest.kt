package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The health probe finds a large share of Insecam's directory dead. Hiding those
 * pins is not enough — the directory keeps listing them — so they are dropped
 * from the catalog itself. Two things can undo that: the bundled seed catalog,
 * which the repository merges back whenever the disk copy is smaller, and a crawl
 * that was already running when the prune happened. Both are covered here.
 */
class InsecamPruneTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun catalog(
        dir: File,
        ids: List<String>,
        complete: Boolean = true,
        sweptAt: Long = 111L,
        deltaAt: Long = 222L,
    ) {
        val arr = JSONArray()
        ids.forEachIndexed { index, id ->
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("name", "cam $id")
                    .put("lat", 45.0 + index)
                    .put("lon", 9.0)
                    .put("streamUrl", "http://10.0.0.$index:80/snapshot.jpg")
                    .put("country", "IT"),
            )
        }
        JSONObject()
            .put("complete", complete)
            .put("sweptAt", sweptAt)
            .put("deltaAt", deltaAt)
            .put("entries", arr)
            .toString()
            .let { File(dir, "insecam_catalog_v3.json").writeText(it) }
    }

    private fun cache(dir: File): JSONObject =
        JSONObject(File(dir, "insecam_catalog_v3.json").readText())

    private fun ids(dir: File): List<String> {
        val arr = cache(dir).getJSONArray("entries")
        return List(arr.length()) { arr.getJSONObject(it).getString("id") }
    }

    @Test
    fun removesOnlyTheDeadCameras() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1", "insecam:2", "insecam:3"))

        val removed = InsecamRepository(dir).retain(setOf("insecam:2"))

        assertEquals("one entry pruned", 1, removed)
        assertEquals(listOf("insecam:1", "insecam:3"), ids(dir))
    }

    @Test
    fun keepsTheSweepBookkeeping() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1", "insecam:2"), complete = true, sweptAt = 111L, deltaAt = 222L)

        InsecamRepository(dir).retain(setOf("insecam:1"))

        val root = cache(dir)
        assertTrue("still a complete catalog", root.getBoolean("complete"))
        assertEquals("sweep timestamp preserved", 111L, root.getLong("sweptAt"))
        assertEquals("delta timestamp preserved", 222L, root.getLong("deltaAt"))
    }

    @Test
    fun keepsTheRemainingEntriesIntact() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1", "insecam:2", "insecam:3"))

        InsecamRepository(dir).retain(setOf("insecam:3"))

        val first = cache(dir).getJSONArray("entries").getJSONObject(0)
        assertEquals("cam insecam:1", first.getString("name"))
        assertEquals(45.0, first.getDouble("lat"), 0.0)
        assertEquals("http://10.0.0.0:80/snapshot.jpg", first.getString("streamUrl"))
    }

    @Test
    fun nothingDeadLeavesTheCatalogAlone() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1", "insecam:2"))

        val removed = InsecamRepository(dir).retain(emptySet())

        assertEquals(0, removed)
        assertEquals(listOf("insecam:1", "insecam:2"), ids(dir))
    }

    @Test
    fun unknownIdsAreNotAnError() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1"))

        val removed = InsecamRepository(dir).retain(setOf("insecam:999"))

        assertEquals(0, removed)
        assertEquals(listOf("insecam:1"), ids(dir))
    }

    @Test
    fun aMissingCatalogIsNotWritten() {
        val dir = tmp.newFolder()

        val removed = InsecamRepository(dir).retain(setOf("insecam:1"))

        assertEquals(0, removed)
        assertTrue("no cache is created from a prune", !File(dir, "insecam_catalog_v3.json").exists())
    }

    // ── the delete has to outlive both writers ───────────────────────────────

    @Test
    fun aPruneSurvivesANewRepositoryInstance() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1", "insecam:2", "insecam:3"))
        InsecamRepository(dir).retain(setOf("insecam:2"))

        // A relaunch: nothing in memory, only what the catalog file records.
        val fresh = InsecamRepository(dir)
        assertEquals(
            "the blocklist is persisted with the catalog",
            listOf("insecam:1", "insecam:3"),
            fresh.readCache()!!.entries.map { it.id },
        )
    }

    @Test
    fun aStaleSnapshotCannotResurrectAPrunedCamera() {
        val dir = tmp.newFolder()
        catalog(dir, listOf("insecam:1", "insecam:2", "insecam:3"))
        val repo = InsecamRepository(dir)
        repo.retain(setOf("insecam:2"))

        // A crawl that started before the prune writes its own snapshot back.
        catalog(dir, listOf("insecam:1", "insecam:2", "insecam:3"))

        assertEquals(
            "the camera stays deleted",
            listOf("insecam:1", "insecam:3"),
            repo.readCache()!!.entries.map { it.id },
        )
    }

    @Test
    fun theSeedCatalogCannotBringACameraBack() {
        val dir = tmp.newFolder()
        // The disk copy is smaller than the bundled seed, which is the case the
        // repository merges the seed back in for — and the exact state a prune
        // leaves behind.
        catalog(dir, listOf("insecam:1", "insecam:2", "insecam:3"))
        val repo = InsecamRepository(dir)
        repo.retain(setOf("insecam:3"))

        val reread = repo.readCache()!!
        assertEquals(listOf("insecam:1", "insecam:2"), reread.entries.map { it.id })
        assertEquals("and it is recorded as blocked", 1, reread.blocked.size)
    }
}
