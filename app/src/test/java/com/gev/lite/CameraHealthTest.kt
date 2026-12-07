package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The probe decides which cameras disappear, so its failure modes matter more
 * than its happy path. A sweep run on a plane, or against a blocked network,
 * must never be able to empty the catalog; a camera that is merely slow must not
 * be deleted on one bad probe.
 */
class CameraHealthTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val now = System.currentTimeMillis()
    private val hours = 60 * 60 * 1000L

    private fun verdictsFile(dir: File, vararg rows: JSONObject) {
        val arr = JSONArray()
        rows.forEach { arr.put(it) }
        File(dir, "camera_health_v1.json").writeText(JSONObject().put("verdicts", arr).toString())
    }

    private fun row(id: String, ok: Boolean, at: Long = now, fails: Int = 0) = JSONObject()
        .put("id", id)
        .put("ok", ok)
        .put("at", at)
        .put("fails", fails)

    // ── verdict lookups ──────────────────────────────────────────────────────

    @Test
    fun aFreshFailureIsKnownDead() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = false, fails = 1))

        assertTrue(CameraHealth(dir).isKnownDead("insecam:1"))
    }

    @Test
    fun aReachableCameraIsNotDead() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = true))

        assertFalse(CameraHealth(dir).isKnownDead("insecam:1"))
    }

    @Test
    fun aFailureOlderThanTheTtlIsForgotten() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = false, at = now - 13 * hours, fails = 5))

        assertFalse("a camera gets another chance after 12 h", CameraHealth(dir).isKnownDead("insecam:1"))
    }

    @Test
    fun noCacheMeansNothingIsDead() {
        assertFalse(CameraHealth(tmp.newFolder()).isKnownDead("insecam:1"))
    }

    @Test
    fun aStoredSecondFailureIsPrunableAfterReload() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = false, fails = 2))

        assertEquals(setOf("insecam:1"), CameraHealth(dir).prunable)
    }

    @Test
    fun aStoredFirstFailureIsNotPrunable() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = false, fails = 1))

        assertTrue(CameraHealth(dir).prunable.isEmpty())
        assertEquals(setOf("insecam:1"), CameraHealth(dir).unreachable)
    }

    // ── the rules that protect the catalog ───────────────────────────────────

    @Test
    fun aBlockedSweepRecordsNothing() {
        val health = CameraHealth(tmp.newFolder())

        // Nothing answers: the classic offline launch. Recording that as 40 dead
        // cameras would let the prune empty the whole layer.
        health.applyResults((1..40).associate { "insecam:$it" to false }, now)

        assertTrue("nothing hidden", health.unreachable.isEmpty())
        assertTrue("nothing prunable", health.prunable.isEmpty())
    }

    @Test
    fun aBlockedSweepDoesNotClearAnEarlierVerdict() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = true))
        val health = CameraHealth(dir)

        health.applyResults((1..40).associate { "insecam:$it" to false }, now)

        assertFalse("a good camera is not condemned by an offline launch", health.isKnownDead("insecam:1"))
    }

    @Test
    fun oneFailureHidesTheCameraButKeepsIt() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(
            mapOf("insecam:1" to true, "insecam:2" to true, "insecam:3" to false),
            now,
        )

        assertEquals("hidden straight away", setOf("insecam:3"), health.unreachable)
        assertTrue("but not deleted yet", health.prunable.isEmpty())
    }

    @Test
    fun aSecondFailureMakesItPrunable() {
        val health = CameraHealth(tmp.newFolder())
        val results = mapOf("insecam:1" to true, "insecam:2" to true, "insecam:3" to false)

        health.applyResults(results, now)
        health.applyResults(results, now + 1000)

        assertEquals(setOf("insecam:3"), health.prunable)
    }

    @Test
    fun reachingItAgainClearsTheFailureCount() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(mapOf("insecam:1" to true, "insecam:2" to true, "insecam:3" to false), now)
        health.applyResults(mapOf("insecam:1" to true, "insecam:2" to true, "insecam:3" to true), now + 1000)
        health.applyResults(mapOf("insecam:1" to true, "insecam:2" to true, "insecam:3" to false), now + 2000)

        assertTrue("a rebound does not count as a second strike", health.prunable.isEmpty())
    }

    @Test
    fun aHealthySweepStillReturnsWhatItFound() {
        val health = CameraHealth(tmp.newFolder())
        val results = HashMap<String, Boolean>()
        repeat(30) { results["insecam:ok$it"] = true }
        results["insecam:dead"] = false

        health.applyResults(results, now)
        health.applyResults(results, now + 1000)

        assertEquals(setOf("insecam:dead"), health.prunable)
    }

    @Test
    fun aSweepBelowTheSampleSizeIsStillTrusted() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(mapOf("insecam:1" to false), now)
        health.applyResults(mapOf("insecam:1" to false), now + 1000)

        assertEquals("a one-camera catalog still gets cleaned up", setOf("insecam:1"), health.prunable)
    }

    @Test
    fun anEmptyResultSetChangesNothing() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(emptyMap(), now)

        assertTrue(health.unreachable.isEmpty())
        assertTrue(health.prunable.isEmpty())
    }
}
