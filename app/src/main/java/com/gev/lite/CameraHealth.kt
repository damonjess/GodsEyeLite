package com.gev.lite

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What one reachability probe saw.
 *
 * [LIVE] answered with a real picture; [BLANK] answered with the camera's own
 * "no video" card; [DEAD] refused the connection or never sent a frame. The two
 * failures are kept apart because only one of them is permanent enough to
 * delete a camera over: a card is what an encoder paints while it has no source
 * — at night, after a reboot, or because the camera is behind a recorder that
 * is offline — so it is hidden from the globe but stays in the catalog.
 */
internal enum class ProbeResult { LIVE, BLANK, DEAD }

/**
 * Reachability cache for IP-camera streams.
 *
 * The Insecam directory keeps listing cameras that have gone away: in a sweep on
 * a phone, 228 of 800 probes refused the connection outright, and a sample of 26
 * distinct hosts had 19 refusals. Pins for those promise a stream that can never
 * open, so each URL is probed once, the verdict is kept for a while, and the
 * globe hides the ones that refuse.
 *
 * A camera that answers is not necessarily a camera that paints. The directory
 * also lists encoders whose video source has died; they answer 200 with a valid
 * JPEG of their own "NO VIDEO" card. Probing only the status line called those
 * live, which is exactly how a city cluster filled up with pins that opened
 * onto a black rectangle. A probe therefore reads one whole frame and asks
 * [FrameQuality] whether it is a picture or a card.
 *
 * Two rules keep the cleanup from being worse than the mess. A sweep that cannot
 * reach a third of what it tried is treated as a blocked network and records
 * nothing — otherwise a flight-mode launch would mark the whole catalog dead.
 * And a camera has to fail twice in a row before it is deleted, so one slow
 * afternoon costs nothing.
 */
class CameraHealth(private val cacheDir: File) {

    constructor(context: Context) : this(context.cacheDir)

    private companion object {
        const val TAG = "CameraHealth"
        // v2: a verdict now distinguishes "answered with a picture" from
        // "answered with a card", and the probe reads a whole frame. A v1 cache
        // recorded every card as reachable, so it must not be read as if it
        // already knew the difference.
        const val FILE = "camera_health_v2.json"
        const val CONNECT_TIMEOUT_MS = 3_500
        const val READ_TIMEOUT_MS = 3_500
        /** How long one probe may spend pulling its first frame. */
        const val FRAME_BUDGET_MS = 4_000L
        /** A frame larger than this is not worth judging; the camera is kept. */
        const val MAX_FRAME_BYTES = 1_500_000
        const val THREADS = 24
        /**
         * Probes per batch. Every batch is folded into the cache, written to
         * disk and published before the next one starts, so a sweep that a
         * phone freezes halfway still leaves its verdicts — and its hidden pins
         * — behind.
         */
        const val PROBE_BATCH = 120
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

    private class Verdict(val result: ProbeResult, val atMs: Long, val fails: Int)

    /** One complete-or-truncated JPEG found in a stream. */
    private class Frame(val bytes: ByteArray, val complete: Boolean)

    /** What one sweep covered, so a caller can tell a full pass from a partial one. */
    internal class SweepReport(val probed: Int, val total: Int, val prunable: Set<String>)

    /**
     * Concurrent because the sweep writes while the UI thread reads
     * [unreachable] after every batch; a plain map would throw under that.
     */
    private val verdicts = ConcurrentHashMap<String, Verdict>()
    private val loaded = AtomicBoolean(false)

    /**
     * Ids whose last verdict was not a picture: a refused connection or a
     * stream that answered with a card. Hidden from the globe straight away,
     * which is what makes a sweep feel instant.
     *
     * The verdict is kept past its TTL on purpose. Re-probing the whole catalog
     * takes minutes, and treating an expired verdict as "unknown" put every
     * dead pin back on the globe for exactly that window on every launch after
     * the TTL — the clusters that could only open onto "NO VIDEO". A camera
     * that was dead twelve hours ago is far more likely to be dead now; the
     * sweep that runs on this launch clears it if it came back.
     */
    val unreachable: Set<String>
        get() {
            ensureLoaded()
            return verdicts.filterValues { it.result != ProbeResult.LIVE }.keys.toSet()
        }

    /**
     * Ids safe to delete from the catalog: failed to answer at least twice in a
     * row and still within the verdict's lifetime. A camera that only painted a
     * card is never in here.
     */
    val prunable: Set<String>
        get() {
            ensureLoaded()
            return verdicts
                .filterValues {
                    it.result == ProbeResult.DEAD &&
                        it.fails >= FAILS_BEFORE_PRUNE &&
                        isFresh(it)
                }
                .keys.toSet()
        }

    /**
     * True when the last probe found this camera refusing connections or
     * painting a card.
     *
     * The verdict is cached — and kept past its TTL, see [unreachable] — so a
     * camera the directory lists again after the catalog dropped it stays off
     * the globe until a probe actually reaches it rather than blinking back for
     * one launch.
     */
    fun isKnownDead(id: String): Boolean {
        ensureLoaded()
        return verdicts[id]?.result?.let { it != ProbeResult.LIVE } ?: false
    }

    private fun isFresh(verdict: Verdict): Boolean =
        System.currentTimeMillis() - verdict.atMs <= TTL_MS

    /**
     * Probes up to [MAX_PER_SWEEP] ids that have no fresh verdict. Blocking:
     * call it from a background thread.
     *
     * The catalog is checked in batches of [PROBE_BATCH], and each batch is
     * folded in, saved and announced through [onProgress] before the next one
     * starts. On a phone a full sweep takes minutes and Android may freeze the
     * app in the middle of it: saving only at the end meant an interrupted
     * sweep left every dead pin in place, and even a slow one published nothing
     * until the last probe returned.
     *
     * A probe that dies only loses its own camera. Waiting on the whole batch
     * together used to abandon the rest of the sweep the first time one future
     * failed, which is how a phone ended up with a cache holding a sixth of the
     * catalog and a globe still full of dead clusters.
     *
     * [probeUrl] is injectable so the batching and the blocked-network rules can
     * be tested without a network.
     */
    internal fun sweep(
        candidates: Map<String, String>,
        onProgress: () -> Unit = {},
        probeUrl: (String) -> ProbeResult = { probe(it) },
    ): SweepReport {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val due = candidates.entries
            .filter { (id, _) -> verdicts[id]?.let { now - it.atMs > TTL_MS } ?: true }
            .take(MAX_PER_SWEEP)
        if (due.isEmpty()) return SweepReport(0, 0, prunable)

        val pool = Executors.newFixedThreadPool(THREADS)
        var probed = 0
        var live = 0
        var cards = 0
        try {
            for (batch in due.chunked(PROBE_BATCH)) {
                val results = ConcurrentHashMap<String, ProbeResult>()
                val futures = batch.map { (id, url) ->
                    pool.submit {
                        results[id] = probeUrl(url)
                    }
                }
                for (future in futures) runCatching { future.get() }
                live += results.count { it.value == ProbeResult.LIVE }
                cards += results.count { it.value == ProbeResult.BLANK }
                probed += results.size
                applyResults(results, System.currentTimeMillis())
                save()
                runCatching { onProgress() }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "probe sweep stopped after $probed: ${t.message}")
        } finally {
            pool.shutdownNow()
            runCatching { pool.awaitTermination(1, TimeUnit.SECONDS) }
        }
        Log.i(
            TAG,
            "probed $probed of ${due.size} ($live live, $cards cards), " +
                "hidden=${unreachable.size}, prunable=${prunable.size}",
        )
        return SweepReport(probed, due.size, prunable)
    }

    /**
     * Folds one sweep's raw results into the cache.
     *
     * Split out from [sweep] so the dangerous cases are testable without a
     * network: a sweep where nothing answered must record nothing at all.
     */
    internal fun applyResults(results: Map<String, ProbeResult>, now: Long) {
        if (results.isEmpty()) return
        val live = results.count { it.value == ProbeResult.LIVE }
        val answered = results.count { it.value != ProbeResult.DEAD }
        // A blocked sweep says something about the network, not about the
        // cameras. So does a sweep where every single camera turns out to be
        // painting a card: thousands of encoders do not lose their source at
        // the same moment, that is a broken route or a captive portal.
        val blocked = results.size >= MIN_PROBE_SAMPLE &&
            (answered * HEALTHY_FRACTION < results.size || live == 0)
        for ((id, result) in results) {
            // Keep the verdicts a blocked sweep already had.
            if (blocked && result != ProbeResult.LIVE) continue
            val previous = verdicts[id]
            verdicts[id] = Verdict(
                result = result,
                atMs = now,
                // Answering — even with a card — clears the failure count: the
                // host is up, it is the picture that is missing.
                fails = if (result == ProbeResult.DEAD) (previous?.fails ?: 0) + 1 else 0,
            )
        }
        if (blocked) {
            Log.w(TAG, "only $live of ${results.size} painted a frame: treating the sweep as blocked")
        }
    }

    /**
     * Reads one frame from the camera and judges it.
     *
     * Anything that cannot be judged — a stream that opens and never sends a
     * full JPEG, an image format other than JPEG, a frame cut off by the size
     * cap — is treated as reachable. A probe is allowed to keep a camera it
     * does not understand; it is not allowed to delete one.
     */
    private fun probe(url: String): ProbeResult {
        var connection: HttpURLConnection? = null
        var answered = false
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
            }
            if (connection.responseCode !in 200..299) return ProbeResult.DEAD
            answered = true
            val type = connection.contentType.orEmpty().lowercase()
            val frame = readFrame(connection.inputStream)
            if (frame == null) {
                // The stream opened and then sent nothing that looks like a
                // frame. An image type is still worth trusting: not every
                // camera speaks JPEG.
                return if (type.startsWith("image/") || type.contains("multipart")) {
                    ProbeResult.LIVE
                } else {
                    ProbeResult.DEAD
                }
            }
            if (!frame.complete) return ProbeResult.LIVE
            val bitmap = FrameQuality.decode(frame.bytes) ?: return ProbeResult.LIVE
            val card = try {
                FrameQuality.isPlaceholder(bitmap)
            } finally {
                bitmap.recycle()
            }
            if (card) ProbeResult.BLANK else ProbeResult.LIVE
        } catch (t: Throwable) {
            // A camera that accepted the request and then failed while sending
            // its frame is reachable; only a failure before any response
            // condemns it.
            if (answered) ProbeResult.LIVE else ProbeResult.DEAD
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /**
     * Locates the first JPEG in a stream. Multipart boundaries, HTTP chunking
     * and camera preambles all arrive mixed in with it, so the frame is found
     * by its own start and end markers rather than by the content type.
     */
    private fun readFrame(input: InputStream): Frame? {
        val deadline = System.currentTimeMillis() + FRAME_BUDGET_MS
        val out = ByteArrayOutputStream(64 * 1024)
        val buffer = ByteArray(16 * 1024)
        var capturing = false
        var previous = -1
        var remaining = MAX_FRAME_BYTES
        while (remaining > 0 && System.currentTimeMillis() < deadline) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read <= 0) break
            remaining -= read
            for (index in 0 until read) {
                val byte = buffer[index].toInt() and 0xFF
                if (!capturing) {
                    if (previous == 0xFF && byte == 0xD8) {
                        out.reset()
                        out.write(0xFF)
                        out.write(0xD8)
                        capturing = true
                    }
                } else {
                    out.write(byte)
                    if (previous == 0xFF && byte == 0xD9) return Frame(out.toByteArray(), true)
                }
                previous = byte
            }
        }
        return if (out.size() > 0) Frame(out.toByteArray(), false) else null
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
                val ok = row.optBoolean("ok", false)
                verdicts[id] = Verdict(
                    result = when {
                        !ok -> ProbeResult.DEAD
                        row.optBoolean("blank", false) -> ProbeResult.BLANK
                        else -> ProbeResult.LIVE
                    },
                    atMs = row.optLong("at", 0L),
                    // Older files recorded no failure count; a single stored
                    // failure is enough to start counting from one.
                    fails = row.optInt("fails", if (ok) 0 else 1),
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
                        .put("ok", verdict.result != ProbeResult.DEAD)
                        .put("blank", verdict.result == ProbeResult.BLANK)
                        .put("at", verdict.atMs)
                        .put("fails", verdict.fails),
                )
            }
            File(cacheDir, FILE).writeText(JSONObject().put("verdicts", arr).toString())
        }.onFailure { Log.w(TAG, "health cache write failed: ${it.message}") }
    }
}
