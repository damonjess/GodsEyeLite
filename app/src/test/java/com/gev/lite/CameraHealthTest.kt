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
        File(dir, "camera_health_v2.json").writeText(JSONObject().put("verdicts", arr).toString())
    }

    private fun row(
        id: String,
        ok: Boolean,
        at: Long = now,
        fails: Int = 0,
        blank: Boolean = false,
    ) = JSONObject()
        .put("id", id)
        .put("ok", ok)
        .put("at", at)
        .put("fails", fails)
        .put("blank", blank)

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
    fun aFailureOlderThanTheTtlStaysHiddenButIsNotPrunable() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = false, at = now - 13 * hours, fails = 5))

        val health = CameraHealth(dir)
        // Re-probing the catalog takes minutes; showing every dead pin until it
        // finishes is the bug this rule exists for.
        assertTrue("an old failure still hides the pin", health.isKnownDead("insecam:1"))
        assertTrue("but deletion needs a fresh verdict", health.prunable.isEmpty())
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

    @Test
    fun aStoredCardIsHiddenButKept() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = true, fails = 4, blank = true))

        val health = CameraHealth(dir)
        assertTrue("a card is not a camera to open", health.isKnownDead("insecam:1"))
        assertEquals(setOf("insecam:1"), health.unreachable)
        assertTrue("but it is never deleted for it", health.prunable.isEmpty())
    }

    // ── the rules that protect the catalog ───────────────────────────────────

    @Test
    fun aBlockedSweepRecordsNothing() {
        val health = CameraHealth(tmp.newFolder())

        // Nothing answers: the classic offline launch. Recording that as 40 dead
        // cameras would let the prune empty the whole layer.
        health.applyResults((1..40).associate { "insecam:$it" to ProbeResult.DEAD }, now)

        assertTrue("nothing hidden", health.unreachable.isEmpty())
        assertTrue("nothing prunable", health.prunable.isEmpty())
    }

    @Test
    fun aBlockedSweepDoesNotClearAnEarlierVerdict() {
        val dir = tmp.newFolder()
        verdictsFile(dir, row("insecam:1", ok = true))
        val health = CameraHealth(dir)

        health.applyResults((1..40).associate { "insecam:$it" to ProbeResult.DEAD }, now)

        assertFalse(
            "a good camera is not condemned by an offline launch",
            health.isKnownDead("insecam:1"),
        )
    }

    @Test
    fun oneFailureHidesTheCameraButKeepsIt() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(
            mapOf(
                "insecam:1" to ProbeResult.LIVE,
                "insecam:2" to ProbeResult.LIVE,
                "insecam:3" to ProbeResult.DEAD,
            ),
            now,
        )

        assertEquals("hidden straight away", setOf("insecam:3"), health.unreachable)
        assertTrue("but not deleted yet", health.prunable.isEmpty())
    }

    @Test
    fun aSecondFailureMakesItPrunable() {
        val health = CameraHealth(tmp.newFolder())
        val results = mapOf(
            "insecam:1" to ProbeResult.LIVE,
            "insecam:2" to ProbeResult.LIVE,
            "insecam:3" to ProbeResult.DEAD,
        )

        health.applyResults(results, now)
        health.applyResults(results, now + 1000)

        assertEquals(setOf("insecam:3"), health.prunable)
    }

    @Test
    fun reachingItAgainClearsTheFailureCount() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(
            mapOf(
                "insecam:1" to ProbeResult.LIVE,
                "insecam:2" to ProbeResult.LIVE,
                "insecam:3" to ProbeResult.DEAD,
            ),
            now,
        )
        health.applyResults(
            mapOf(
                "insecam:1" to ProbeResult.LIVE,
                "insecam:2" to ProbeResult.LIVE,
                "insecam:3" to ProbeResult.LIVE,
            ),
            now + 1000,
        )
        health.applyResults(
            mapOf(
                "insecam:1" to ProbeResult.LIVE,
                "insecam:2" to ProbeResult.LIVE,
                "insecam:3" to ProbeResult.DEAD,
            ),
            now + 2000,
        )

        assertTrue("a rebound does not count as a second strike", health.prunable.isEmpty())
    }

    // ── cards ────────────────────────────────────────────────────────────────

    @Test
    fun aCardIsHiddenStraightAwayButNeverPrunable() {
        val health = CameraHealth(tmp.newFolder())
        val results = HashMap<String, ProbeResult>()
        repeat(30) { results["insecam:ok$it"] = ProbeResult.LIVE }
        results["insecam:card"] = ProbeResult.BLANK

        health.applyResults(results, now)
        health.applyResults(results, now + 1000)

        assertEquals(setOf("insecam:card"), health.unreachable)
        assertTrue("a card is not a dead host", health.prunable.isEmpty())
    }

    @Test
    fun aCardClearsAnEarlierFailure() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(mapOf("insecam:1" to ProbeResult.DEAD), now)
        health.applyResults(mapOf("insecam:1" to ProbeResult.BLANK), now + 1000)
        health.applyResults(mapOf("insecam:1" to ProbeResult.DEAD), now + 2000)

        assertTrue(
            "the camera answered in between, so the strikes do not run together",
            health.prunable.isEmpty(),
        )
    }

    @Test
    fun aSweepWhereEveryCameraPaintsACardIsTreatedAsBlocked() {
        val health = CameraHealth(tmp.newFolder())

        // Thousands of encoders do not lose their source at once: that is a
        // broken route or a captive portal drawing the card, not the catalog.
        health.applyResults((1..40).associate { "insecam:$it" to ProbeResult.BLANK }, now)

        assertTrue(health.unreachable.isEmpty())
    }

    @Test
    fun aHealthySweepStillReturnsWhatItFound() {
        val health = CameraHealth(tmp.newFolder())
        val results = HashMap<String, ProbeResult>()
        repeat(30) { results["insecam:ok$it"] = ProbeResult.LIVE }
        results["insecam:dead"] = ProbeResult.DEAD

        health.applyResults(results, now)
        health.applyResults(results, now + 1000)

        assertEquals(setOf("insecam:dead"), health.prunable)
    }

    @Test
    fun aSweepBelowTheSampleSizeIsStillTrusted() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(mapOf("insecam:1" to ProbeResult.DEAD), now)
        health.applyResults(mapOf("insecam:1" to ProbeResult.DEAD), now + 1000)

        assertEquals(
            "a one-camera catalog still gets cleaned up",
            setOf("insecam:1"),
            health.prunable,
        )
    }

    // ── the sweep itself ─────────────────────────────────────────────────────

    private fun candidates(count: Int) =
        (1..count).associate { "insecam:$it" to "http://10.0.0.$it/" }

    @Test
    fun aSweepSavesAndPublishesAfterEveryBatch() {
        val dir = tmp.newFolder()
        val health = CameraHealth(dir)
        var published = 0

        val report = health.sweep(
            candidates(250),
            onProgress = {
                published++
                assertTrue(
                    "each batch is on disk before the next one starts",
                    File(dir, "camera_health_v2.json").exists(),
                )
            },
            probeUrl = { ProbeResult.LIVE },
        )

        assertEquals(250, report.probed)
        assertEquals("a finished sweep says it covered everything", 250, report.total)
        assertEquals("250 cameras at 120 per batch", 3, published)
        assertTrue(health.unreachable.isEmpty())
    }

    @Test
    fun oneFailingProbeDoesNotAbandonTheSweep() {
        val health = CameraHealth(tmp.newFolder())

        val report = health.sweep(
            candidates(250),
            probeUrl = { url ->
                if (url == "http://10.0.0.7/") error("this probe died")
                ProbeResult.LIVE
            },
        )

        assertEquals("the rest of the catalog is still checked", 249, report.probed)
        assertFalse("and the camera that killed its probe is not condemned", health.isKnownDead("insecam:7"))
    }

    @Test
    fun aSweepThatCoveredNothingReportsItselfAsUnfinished() {
        val health = CameraHealth(tmp.newFolder())

        val report = health.sweep(candidates(250), probeUrl = { error("all probes died") })

        assertEquals(0, report.probed)
        assertEquals("and the caller can tell it still has work left", 250, report.total)
    }

    @Test
    fun anEmptyResultSetChangesNothing() {
        val health = CameraHealth(tmp.newFolder())

        health.applyResults(emptyMap(), now)

        assertTrue(health.unreachable.isEmpty())
        assertTrue(health.prunable.isEmpty())
    }
}
