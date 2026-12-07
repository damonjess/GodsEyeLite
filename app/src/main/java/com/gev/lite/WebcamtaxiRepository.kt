package com.gev.lite

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.Locale

/** One camera from the Webcamtaxi directory. */
data class WebcamtaxiEntry(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val country: String,
    val region: String,
    /** Path on the directory's own site, for the credit line. */
    val pagePath: String,
    /** Absolute thumbnail URL, empty when the directory has none. */
    val thumbUrl: String,
    /**
     * How the camera is played:
     *  - `yt`: a YouTube live video id;
     *  - `ch`: a YouTube channel, which the embed follows to whatever is live;
     *  - anything else: the camera publishes no player, only a picture.
     */
    val videoKind: String,
    val videoRef: String,
)

/**
 * Webcamtaxi: a hand-picked worldwide directory of HD webcams.
 *
 * Unlike Insecam and Opentopia this catalog is **bundled**, not crawled on the
 * phone. Its HTML sits behind a Cloudflare challenge that only a real browser
 * passes: a plain GET with the app's user agent gets HTTP 403 with the "Just a
 * moment" interstitial, from the app and from a desktop client alike (the map
 * page, the country pages and every camera page). The camera coordinates, names
 * and page URLs are published in one GeoJSON on `/en/map.html`, and the player
 * lives in each camera page, so the catalog is built once when the release is
 * cut and shipped as an asset.
 *
 * The thumbnail images are not challenged (the files under
 * `/images/template/thumbs/` answer 200), so a pin has its poster even though
 * the page behind it cannot be fetched.
 *
 * Nearly every camera embeds a YouTube live player. Its HLS manifest can be
 * read without a browser, but googlevideo refuses the *segments* to anyone but
 * the player itself (HTTP 403, measured on both a phone and a desktop, with and
 * without the consent cookie), so playback goes through a WebView playing the
 * embed — the only keyless way to show the stream. A camera with no player, or
 * one that is off air, shows the directory's picture.
 */
class WebcamtaxiRepository(
    private val assetManager: android.content.res.AssetManager? = null,
) {

    constructor(context: Context) : this(context.assets)

    companion object {
        private const val TAG = "WebcamtaxiRepository"
        private const val ASSET = "webcamtaxi_catalog.json"
        const val SITE = "https://www.webcamtaxi.com"

        /** Autoplay, muted (a phone must not start talking), no related videos. */
        private const val EMBED_PARAMS = "autoplay=1&mute=1&playsinline=1&rel=0"
    }

    @Volatile private var cached: List<WebcamtaxiEntry>? = null

    /**
     * Reads the bundled catalog. Parsed once and kept: the globe reloads its
     * camera list whenever the page is recreated, and re-reading a few thousand
     * entries from the asset each time would be wasted work.
     */
    fun load(): List<WebcamtaxiEntry> {
        cached?.let { return it }
        val parsed = runCatching { parse(readAsset()) }.getOrElse {
            Log.w(TAG, "catalog unreadable: ${it.message}")
            emptyList()
        }
        cached = parsed
        Log.i(TAG, "loaded ${parsed.size} cameras")
        return parsed
    }

    private fun readAsset(): String? = runCatching {
        assetManager?.open(ASSET)?.use { input ->
            input.bufferedReader().use { it.readText() }
        }
    }.getOrNull()

    internal fun parse(jsonText: String?): List<WebcamtaxiEntry> {
        if (jsonText.isNullOrBlank()) return emptyList()
        return runCatching { parseOrThrow(jsonText) }.getOrElse {
            Log.w(TAG, "catalog parse failed: ${it.message}")
            emptyList()
        }
    }

    private fun parseOrThrow(jsonText: String): List<WebcamtaxiEntry> {
        val root = JSONObject(jsonText)
        val arr = root.optJSONArray("entries") ?: return emptyList()
        val out = ArrayList<WebcamtaxiEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lat = o.optDouble("lat", Double.NaN)
            val lon = o.optDouble("lon", Double.NaN)
            val id = o.optString("id", "").trim()
            // A camera without an id or a real coordinate cannot be pinned; the
            // directory has a handful of entries parked at 0,0.
            if (id.isEmpty() || !lat.isFinite() || !lon.isFinite()) continue
            if (lat == 0.0 && lon == 0.0) continue
            if (lat < -90 || lat > 90 || lon < -180 || lon > 180) continue
            val thumb = o.optString("thumb", "").trim()
            out.add(
                WebcamtaxiEntry(
                    id = id,
                    name = o.optString("name", "").trim().ifBlank { "Webcamtaxi camera" },
                    lat = lat,
                    lon = lon,
                    country = o.optString("country", "").trim(),
                    region = o.optString("region", "europe").trim().ifBlank { "europe" },
                    pagePath = o.optString("page", "").trim(),
                    thumbUrl = if (thumb.isEmpty()) "" else absolute(thumb),
                    videoKind = o.optString("kind", "").trim(),
                    videoRef = o.optString("ref", "").trim(),
                ),
            )
        }
        return out
    }

    /** The catalog stores site-relative paths; the app needs absolute ones. */
    internal fun absolute(path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("/") -> SITE + path
        else -> "$SITE/$path"
    }

    /** Page the camera's credit line refers to, or null when unknown. */
    fun pageUrl(entry: WebcamtaxiEntry): String? =
        entry.pagePath.takeIf { it.isNotBlank() }?.let(::absolute)

    /**
     * The player URL for a camera, or null when the directory publishes no
     * video for it. YouTube's embed page is what the directory itself uses, so
     * it shows the same stream the site shows.
     */
    internal fun embedUrl(entry: WebcamtaxiEntry): String? = when (entry.videoKind) {
        "yt" -> entry.videoRef.takeIf { it.isNotBlank() }
            ?.let { "https://www.youtube.com/embed/$it?$EMBED_PARAMS" }
        "ch" -> entry.videoRef.takeIf { it.isNotBlank() }
            ?.let { "https://www.youtube.com/embed/live_stream?channel=$it&$EMBED_PARAMS" }
        else -> null
    }

    /** True for a camera that has a player, so the drawer can count it live. */
    fun isLive(entry: WebcamtaxiEntry): Boolean = embedUrl(entry) != null

    /** `webcamtaxi:<id>` rather than storing the prefix on every entry. */
    internal fun cameraId(entry: WebcamtaxiEntry): String =
        if (entry.id.startsWith("webcamtaxi:")) entry.id else "webcamtaxi:${entry.id}"

    internal fun credit(entry: WebcamtaxiEntry): String =
        listOf("Webcamtaxi", entry.country.replaceFirstChar { it.uppercase(Locale.US) })
            .filter { it.isNotBlank() }
            .joinToString(" · ")
}
