package com.gev.lite

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reachability cache for IP-camera streams.
 *
 * The Insecam directory keeps listing cameras that have gone away: in a sweep on
 * a phone, 228 of 800 probes refused the connection outright, and a sample of 26
 * distinct hosts had 19 refusals. Pins for those promise a stream that can never
 * open, so each URL is probed once, the verdict is kept for a while, and the
 * globe hides the ones that refuse.
 *
 * Two rules keep the cleanup from being worse than the mess. A sweep that cannot
 * reach a third of what it tried is treated as a blocked network and records
 * nothing — otherwise a flight-mode launch would mark the whole catalog dead. And
 * a camera has to fail twice in a row before it is deleted, so one slow afternoon
 * costs nothing.
 */
class CameraHealth(private val cacheDir: File) {

    constructor(context: Context) : this(context.cacheDir)

    private companion object {
        const val TAG = "CameraHealth"
        const val FILE = "camera_health_v1.json"
        const val CONNECT_TIMEOUT_MS = 3_500
        const val READ_TIMEOUT_MS = 3_500
        const val THREADS = 24
        /**
         * Budget per sweep. These probes go to the cameras themselves, never to
         * the directory, so a whole-catalog pass is cheap for the source and
         * finishes in a few minutes; a partial pass leaves dead pins on screen.
         */
        const val MAX_PER_SWEEP = 4_000
        /** A camera that was down is worth re-checking, but not on every launch. */
        const val TTL_MS = 12 * 60 * 60 * 1000L
        /** Consecutive failures before a camera is dropped from the catalog. */
        const val FAILS_BEFORE_PRUNE = 2
        /** Too small a sample to tell a blocked network from a dead camera. */
        const val MIN_PROBE_SAMPLE = 20
        /** Reaching fewer than one in HEALTHY_FRACTION means the sweep was blocked. */
        const val HEALTHY_FRACTION = 3
        const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"
    }

    private class Verdict(val reachable: Boolean, val atMs: Long, val fails: Int)

    private val verdicts = LinkedHashMap<String, Verdict>()
    private val loaded = AtomicBoolean(false)

    /**
     * Ids with a fresh failed probe. Hidden from the globe straight away, which
     * is what makes a sweep feel instant even though deletion waits for a second
     * failure.
     */
    val unreachable: Set<String>
        get() {
            ensureLoaded()
            return verdicts.filterValues { !it.reachable && isFresh(it) }.keys.toSet()
        }

    /**
     * Ids safe to delete from the catalog: failed at least twice in a row and
     * still within the verdict's lifetime.
     */
    val prunable: Set<String>
        get() {
            ensureLoaded()
            return verdicts
                .filterValues { !it.reachable && it.fails >= FAILS_BEFORE_PRUNE && isFresh(it) }
                .keys.toSet()
        }

    /**
     * True when a recent probe found this camera refusing connections.
     *
     * The verdict is cached, so a camera the directory lists again after the
     * catalog dropped it stays off the globe until a probe actually reaches it
     * rather than blinking back for one launch.
     */
    fun isKnownDead(id: String): Boolean {
        ensureLoaded()
        val verdict = verdicts[id] ?: return false
        return !verdict.reachable && isFresh(verdict)
    }

    private fun isFresh(verdict: Verdict): Boolean =
        System.currentTimeMillis() - verdict.atMs <= TTL_MS

    /**
     * Probes up to [MAX_PER_SWEEP] ids that have no fresh verdict. Blocking:
     * call it from a background thread.
     *
     * @return the ids safe to delete, per [prunable].
     */
    fun sweep(candidates: Map<String, String>): Set<String> {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val due = candidates.entries
            .filter { (id, _) -> verdicts[id]?.let { now - it.atMs > TTL_MS } ?: true }
            .take(MAX_PER_SWEEP)
        if (due.isEmpty()) return prunable

        val results = ConcurrentHashMap<String, Boolean>()
        val pool = Executors.newFixedThreadPool(THREADS)
        try {
            due.map { (id, url) ->
                pool.submit {
                    results[id] = probe(url)
                }
            }.forEach { it.get() }
        } catch (t: Throwable) {
            Log.w(TAG, "probe sweep stopped: ${t.message}")
        } finally {
            pool.shutdownNow()
            runCatching { pool.awaitTermination(1, TimeUnit.SECONDS) }
        }
        applyResults(results, now)
        save()
        Log.i(
            TAG,
            "probed ${results.size} (${results.count { it.value }} answered), " +
                "unreachable=${unreachable.size}, prunable=${prunable.size}",
        )
        return prunable
    }

    /**
     * Folds one sweep's raw results into the cache.
     *
     * Split out from [sweep] so the dangerous cases are testable without a
     * network: a sweep where nothing answered must record nothing at all.
     */
    internal fun applyResults(results: Map<String, Boolean>, now: Long) {
        if (results.isEmpty()) return
        val answered = results.count { it.value }
        val blocked = results.size >= MIN_PROBE_SAMPLE && answered * HEALTHY_FRACTION < results.size
        for ((id, reachable) in results) {
            // A blocked sweep says something about the network, not about the
            // cameras: keep the verdicts it already has.
            if (blocked && !reachable) continue
            val previous = verdicts[id]
            verdicts[id] = Verdict(
                reachable = reachable,
                atMs = now,
                fails = if (reachable) 0 else (previous?.fails ?: 0) + 1,
            )
        }
        if (blocked) {
            Log.w(TAG, "only $answered of ${results.size} answered: treating the sweep as blocked")
        }
    }

    /** True when the URL answers with something a camera would send. */
    private fun probe(url: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
            }
            if (connection.responseCode !in 200..299) return false
            // Read a few bytes whatever the headers claim: an empty 200 is a
            // camera that will never paint a frame.
            val input = connection.inputStream
            val head = ByteArray(4)
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n <= 0) break
                read += n
            }
            if (read <= 0) return false
            val type = connection.contentType.orEmpty().lowercase()
            // MJPEG multipart opens with a boundary line, so the body check below
            // would reject a perfectly good stream.
            if (type.contains("multipart")) return true
            val jpeg = head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()
            return jpeg || type.startsWith("image/")
        } catch (t: Throwable) {
            false
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun ensureLoaded() {
        if (!loaded.compareAndSet(false, true)) return
        runCatching {
            val file = File(cacheDir, FILE)
            if (!file.exists()) return@runCatching
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("verdicts") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.optString("id", "")
                if (id.isEmpty()) continue
                verdicts[id] = Verdict(
                    reachable = row.optBoolean("ok", false),
                    atMs = row.optLong("at", 0L),
                    // Older files recorded no failure count; a single stored
                    // failure is enough to start counting from one.
                    fails = row.optInt("fails", if (row.optBoolean("ok", false)) 0 else 1),
                )
            }
        }.onFailure { Log.w(TAG, "health cache read failed: ${it.message}") }
    }

    private fun save() {
        runCatching {
            val arr = JSONArray()
            for ((id, verdict) in verdicts) {
                arr.put(
                    JSONObject()
                        .put("id", id)
                        .put("ok", verdict.reachable)
                        .put("at", verdict.atMs)
                        .put("fails", verdict.fails),
                )
            }
            File(cacheDir, FILE).writeText(JSONObject().put("verdicts", arr).toString())
        }.onFailure { Log.w(TAG, "health cache write failed: ${it.message}") }
    }
}
