package com.gev.lite

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Handler
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.ExecutorService

/**
 * Payload sent from the WebView to the native Ops Wall.
 *
 * The bridge accepts either a bare JSON array of camera ids or the richer
 * `{ "ids": [...], "pool": [...] }` object used by the current web build. The
 * pool keeps the per-tile refresh and the quick-fill buttons inside the user's
 * current camera view instead of falling back to the entire world.
 */
internal data class OpsWallPayload(
    val ids: List<String> = emptyList(),
    val pool: List<String> = emptyList(),
) {
    companion object {
        fun parse(raw: String?): OpsWallPayload {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty() || text == "null") return OpsWallPayload()
            val value = runCatching { JSONTokener(text).nextValue() }.getOrNull()
            return fromValue(value)
        }

        private fun fromValue(value: Any?): OpsWallPayload = when (value) {
            is JSONArray -> OpsWallPayload(ids = strings(value))
            is JSONObject -> OpsWallPayload(
                ids = strings(value.optJSONArray("ids")),
                pool = strings(value.optJSONArray("pool")),
            )
            // WebView's evaluateJavascript returns a JSON-encoded value, so an
            // object returned by the page can arrive as a quoted string.
            is String -> parse(value)
            else -> OpsWallPayload()
        }

        private fun strings(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            val out = ArrayList<String>(array.length())
            for (index in 0 until array.length()) {
                val value = array.opt(index)
                if (value is String && value.isNotBlank()) out.add(value)
            }
            return out.distinct()
        }
    }
}

/**
 * Native four-up monitor.
 *
 * The wall deliberately shares the same media decisions as the single camera
 * panel: ExoPlayer + TextureView for HLS/MP4, MjpegStreamPlayer for IP cameras,
 * and the same 10-second snapshot refresh. Each tile owns its decoder and its
 * own generation number, so swapping one tile or closing the wall can only
 * cancel that tile's callbacks.
 */
internal class OpsWallController(
    private val activity: Activity,
    private val panel: View,
    private val cameras: Map<String, CctvCamera>,
    private val frameRepository: CctvRepository,
    private val skylineRepository: SkylineRepository,
    private val io: ExecutorService,
    private val main: Handler,
    private val onClose: () -> Unit,
    private val onPromote: (String) -> Unit,
    private val onSeed: (String) -> Unit,
) {
    private companion object {
        const val TAG = "OpsWall"
        const val STILL_REFRESH_MS = 10_000L
        const val CALTRANS_CONNECT_TIMEOUT_MS = 20_000
        const val CALTRANS_READ_TIMEOUT_MS = 30_000
        const val CALTRANS_CLIP_TIMEOUT_MS = 40_000L
        const val BROWSER_MEDIA_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"
    }

    private val tiles = ArrayList<Tile>(4)
    private var pool: MutableList<String> = mutableListOf()
    private var isOpen = false
    private var paused = false

    val isShowing: Boolean
        get() = isOpen

    init {
        val inflater = LayoutInflater.from(activity)
        val slots = intArrayOf(
            R.id.opsSlot0,
            R.id.opsSlot1,
            R.id.opsSlot2,
            R.id.opsSlot3,
        )
        for (slotId in slots) {
            val slot = panel.findViewById<FrameLayout>(slotId)
            val root = inflater.inflate(R.layout.ops_wall_tile, slot, false)
            slot.addView(root)
            tiles.add(Tile(root))
        }
        panel.findViewById<Button>(R.id.opsClose).setOnClickListener { close() }
        panel.findViewById<Button>(R.id.opsFavs).setOnClickListener { onSeed("favs") }
        panel.findViewById<Button>(R.id.opsRandom).setOnClickListener { onSeed("random") }
        panel.findViewById<Button>(R.id.opsNear).setOnClickListener { onSeed("near") }
    }

    /** Parses either the bridge's array or the web view's `{ids,pool}` object. */
    fun openJson(raw: String?) {
        open(OpsWallPayload.parse(raw))
    }

    fun open(payload: OpsWallPayload) {
        releaseAllTiles()
        panel.visibility = View.VISIBLE
        isOpen = true
        paused = false
        pool = payload.pool
            .filter { cameras.containsKey(it) }
            .distinct()
            .toMutableList()

        val chosen = complete(payload)
        for (index in 0 until 4) {
            bind(tiles[index], cameras[chosen.getOrNull(index)])
        }
        Log.i(TAG, "wall open: ${chosen.size} tiles")
    }

    private fun complete(payload: OpsWallPayload): List<String> {
        val chosen = LinkedHashSet<String>()
        for (id in payload.ids) {
            if (chosen.size >= 4) break
            if (cameras.containsKey(id)) chosen.add(id)
        }
        // A payload with at least one seed should still fill the wall. A
        // completely empty FAVS result leaves four NO FEED tiles instead of
        // silently replacing the user's favourites with unrelated cameras.
        if (payload.ids.isNotEmpty() || payload.pool.isNotEmpty()) {
            for (id in pool.shuffled()) {
                if (chosen.size >= 4) break
                chosen.add(id)
            }
            // If the current view had fewer than four cameras, prefer feeds
            // that actually publish video before filling with any still.
            for (camera in cameras.values.filter {
                !it.videoUrl.isNullOrBlank() || it.pageUrl != null
            }.shuffled()) {
                if (chosen.size >= 4) break
                if (!chosen.contains(camera.id)) chosen.add(camera.id)
            }
            for (camera in cameras.values.shuffled()) {
                if (chosen.size >= 4) break
                if (!chosen.contains(camera.id)) chosen.add(camera.id)
            }
        }
        return chosen.toList()
    }

    private fun bind(tile: Tile, camera: CctvCamera?) {
        tile.release()
        val generation = tile.generation
        tile.camera = camera
        tile.image.setImageDrawable(null)
        tile.image.visibility = View.VISIBLE
        tile.video.visibility = View.GONE
        tile.title.text = camera?.name ?: activity.getString(R.string.wall_no_feed)
        if (camera == null) {
            tile.setStatus(activity.getString(R.string.wall_offline), 0xFFFF6B6B.toInt())
            return
        }
        tile.setStatus(activity.getString(R.string.wall_loading), 0xFFFFC24B.toInt())
        showCamera(tile, camera, generation)
    }

    private fun showCamera(tile: Tile, camera: CctvCamera, generation: Int) {
        if (camera.pack == "skyline" && !camera.pageUrl.isNullOrBlank()) {
            if (camera.imageUrl.isNotBlank()) loadStill(tile, camera, generation, auto = false)
            tile.setStatus(activity.getString(R.string.wall_loading), 0xFFFFC24B.toInt())
            if (io.isShutdown) {
                showStill(tile, camera, generation)
                return
            }
            io.execute {
                val stream = runCatching { skylineRepository.resolveStream(camera.pageUrl) }.getOrNull()
                main.post {
                    if (!isCurrent(tile, camera, generation)) return@post
                    if (stream.isNullOrBlank()) {
                        Log.w(TAG, "skyline token unavailable for ${camera.id}")
                        showStill(tile, camera, generation)
                    } else {
                        playClip(tile, camera.copy(videoUrl = stream), generation)
                    }
                }
            }
            return
        }

        if (camera.pack == "insecam" && !camera.videoUrl.isNullOrBlank()) {
            playMjpeg(tile, camera, generation)
            return
        }

        if (camera.pack == "webcamtaxi") {
            // Its live feed is a YouTube embed, which the wall has no player
            // for: four WebViews is not something a phone should decode at
            // once. The tile shows the directory's picture and says STILL.
            loadStill(tile, camera, generation, auto = false)
            return
        }

        val clip = camera.videoUrl
        if (!clip.isNullOrBlank()) {
            if (camera.imageUrl.isNotBlank()) loadStill(tile, camera, generation, auto = false)
            playClip(tile, camera, generation)
            return
        }

        if (camera.imageUrl.isNotBlank()) {
            loadStill(tile, camera, generation, auto = false)
        } else {
            tile.setStatus(activity.getString(R.string.wall_offline), 0xFFFF6B6B.toInt())
        }
    }

    private fun playMjpeg(tile: Tile, camera: CctvCamera, generation: Int) {
        releasePlayer(tile)
        clearStillRefresh(tile)
        tile.video.visibility = View.GONE
        tile.image.visibility = View.VISIBLE
        tile.video.setAspectRatio(0f)
        tile.setStatus(activity.getString(R.string.wall_loading), 0xFFFFC24B.toInt())
        val player = MjpegStreamPlayer(tile.image) { state ->
            if (isCurrent(tile, camera, generation)) {
                val status = when {
                    state.contains("OFFLINE", ignoreCase = true) -> R.string.wall_offline
                    state.contains("LIVE", ignoreCase = true) -> R.string.wall_live
                    else -> R.string.wall_loading
                }
                val color = when (status) {
                    R.string.wall_live -> 0xFF63E6BE.toInt()
                    R.string.wall_offline -> 0xFFFF6B6B.toInt()
                    else -> 0xFFFFC24B.toInt()
                }
                tile.setStatus(activity.getString(status), color)
            }
        }
        tile.mjpeg = player
        player.start(camera.videoUrl.orEmpty())
    }

    private fun playClip(tile: Tile, camera: CctvCamera, generation: Int) {
        releasePlayer(tile)
        clearStillRefresh(tile)
        val url = camera.videoUrl ?: return
        tile.video.setAspectRatio(0f)
        tile.video.visibility = View.VISIBLE
        if (camera.imageUrl.isNotBlank()) {
            tile.image.visibility = View.VISIBLE
        } else {
            tile.image.visibility = View.GONE
        }

        val isCaltrans = url.startsWith("https://wzmedia.dot.ca.gov/")
        val isSkyline = url.startsWith("https://hd-auth.skylinewebcams.com/")
        val fallbackDelay = when {
            isCaltrans -> CALTRANS_CLIP_TIMEOUT_MS
            isSkyline -> 14_000L
            else -> 6_000L
        }
        val timeout = Runnable {
            val player = tile.player ?: return@Runnable
            if (
                isCurrent(tile, camera, generation) &&
                !player.isPlaying &&
                player.playbackState != Player.STATE_READY
            ) {
                Log.w(TAG, "tile playback timed out: ${camera.pack}")
                showStill(tile, camera, generation)
            }
        }

        try {
            val player = ExoPlayer.Builder(activity).build()
            tile.player = player
            player.setVideoTextureView(tile.video)
            player.volume = 0f
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (isCurrent(tile, camera, generation)) {
                        tile.video.setAspectRatio(videoSize.width, videoSize.height)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && isCurrent(tile, camera, generation)) {
                        main.removeCallbacks(timeout)
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && isCurrent(tile, camera, generation)) {
                        main.removeCallbacks(timeout)
                        tile.video.visibility = View.VISIBLE
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (!isCurrent(tile, camera, generation)) return
                    tile.setStatus(activity.getString(R.string.wall_live), 0xFF63E6BE.toInt())
                    tile.image.visibility = View.GONE
                    clearStillRefresh(tile)
                }

                override fun onPlayerError(error: PlaybackException) {
                    main.removeCallbacks(timeout)
                    Log.w(TAG, "tile clip failed (${camera.pack}): ${error.errorCodeName}")
                    if (isCurrent(tile, camera, generation)) showStill(tile, camera, generation)
                }
            })

            val http = DefaultHttpDataSource.Factory()
                .setUserAgent(BROWSER_MEDIA_USER_AGENT)
                .setConnectTimeoutMs(
                    when {
                        isCaltrans -> CALTRANS_CONNECT_TIMEOUT_MS
                        isSkyline -> 12_000
                        else -> 6_000
                    },
                )
                .setReadTimeoutMs(
                    when {
                        isCaltrans -> CALTRANS_READ_TIMEOUT_MS
                        isSkyline -> 12_000
                        else -> 6_000
                    },
                )
                .setAllowCrossProtocolRedirects(true)
            if (url.startsWith("https://video.deldot.gov/")) {
                http.setDefaultRequestProperties(mapOf("Referer" to "https://deldot.gov/map/"))
            }
            if (isSkyline) {
                http.setDefaultRequestProperties(
                    mapOf(
                        "Origin" to "https://www.skylinewebcams.com",
                        "Referer" to "https://www.skylinewebcams.com/",
                    ),
                )
            }
            val source = DefaultMediaSourceFactory(http)
                .createMediaSource(MediaItem.fromUri(url))
            player.setMediaSource(source)
            player.prepare()
            player.playWhenReady = true
            main.postDelayed(timeout, fallbackDelay)
        } catch (error: Exception) {
            main.removeCallbacks(timeout)
            Log.w(TAG, "tile clip failed to start: ${error.message}")
            showStill(tile, camera, generation)
        }
    }

    private fun showStill(tile: Tile, camera: CctvCamera, generation: Int) {
        if (!isCurrent(tile, camera, generation)) return
        releasePlayer(tile)
        clearStillRefresh(tile)
        tile.video.visibility = View.GONE
        tile.image.visibility = View.VISIBLE
        tile.video.setAspectRatio(0f)
        if (camera.imageUrl.isBlank()) {
            tile.setStatus(activity.getString(R.string.wall_offline), 0xFFFF6B6B.toInt())
            return
        }
        tile.setStatus(activity.getString(R.string.wall_still), 0xFF9AAAB5.toInt())
        loadStill(tile, camera, generation, auto = false)
    }

    private fun loadStill(tile: Tile, camera: CctvCamera, generation: Int, auto: Boolean) {
        if (!isCurrent(tile, camera, generation)) return
        clearStillRefresh(tile)
        if (camera.imageUrl.isBlank() || io.isShutdown) {
            tile.setStatus(activity.getString(R.string.wall_offline), 0xFFFF6B6B.toInt())
            return
        }
        if (!auto) tile.image.setImageDrawable(null)
        io.execute {
            val bytes = runCatching { frameRepository.fetchFrame(camera.imageUrl) }.getOrNull()
            val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            main.post {
                if (!isCurrent(tile, camera, generation)) return@post
                if (bitmap != null) {
                    tile.image.setImageBitmap(bitmap)
                    tile.image.visibility = View.VISIBLE
                    if (tile.player == null && tile.mjpeg == null) {
                        tile.setStatus(activity.getString(R.string.wall_still), 0xFF9AAAB5.toInt())
                    }
                } else if (!auto || tile.image.drawable == null) {
                    tile.setStatus(activity.getString(R.string.wall_offline), 0xFFFF6B6B.toInt())
                }
                if (tile.player == null && tile.mjpeg == null) {
                    scheduleStill(tile, camera, generation)
                }
            }
        }
    }

    private fun scheduleStill(tile: Tile, camera: CctvCamera, generation: Int) {
        clearStillRefresh(tile)
        val next = Runnable {
            if (isCurrent(tile, camera, generation) && tile.player == null && tile.mjpeg == null) {
                loadStill(tile, camera, generation, auto = true)
            }
        }
        tile.still = next
        main.postDelayed(next, STILL_REFRESH_MS)
    }

    fun replace(index: Int) {
        val tile = tiles.getOrNull(index) ?: return
        val used = tiles.mapNotNull { it.camera?.id }.toSet()
        val candidates = LinkedHashSet<String>()
        candidates.addAll(pool)
        candidates.addAll(cameras.keys)
        val next = candidates
            .filter { it != tile.camera?.id && !used.contains(it) && cameras.containsKey(it) }
            .shuffled()
            .firstOrNull()
        if (next != null) bind(tile, cameras[next])
    }

    private fun promote(tile: Tile) {
        val id = tile.camera?.id ?: return
        close()
        onPromote(id)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        paused = false
        releaseAllTiles()
        panel.visibility = View.GONE
        Log.i(TAG, "wall closed: all tiles released")
        onClose()
    }

    /** Stops all four decoders and snapshot refresh loops without closing the wall. */
    fun onPause() {
        if (!isOpen || paused) return
        paused = true
        releaseAllTiles()
        Log.i(TAG, "wall paused: all tiles released")
    }

    /** Rebuilds the wall after the Activity returns to the foreground. */
    fun onResume() {
        if (!isOpen || !paused) return
        paused = false
        val ids = tiles.mapNotNull { it.camera?.id }
        open(OpsWallPayload(ids = ids, pool = pool.toList()))
    }

    fun shutdown() {
        isOpen = false
        paused = false
        releaseAllTiles()
        panel.visibility = View.GONE
    }

    private fun releaseAllTiles() {
        for (tile in tiles) tile.release()
    }

    /** True only for the exact camera/generation still attached to this tile. */
    private fun isCurrent(tile: Tile, camera: CctvCamera, generation: Int): Boolean =
        tile.generation == generation &&
            tile.camera?.id == camera.id &&
            !activity.isFinishing

    private fun releasePlayer(tile: Tile) {
        clearStillRefresh(tile)
        tile.player?.let { player ->
            runCatching { player.clearVideoTextureView(tile.video) }
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        tile.player = null
        tile.mjpeg?.stop()
        tile.mjpeg = null
    }

    private fun clearStillRefresh(tile: Tile) {
        tile.still?.let { main.removeCallbacks(it) }
        tile.still = null
    }

    private inner class Tile(root: View) {
        val image: ImageView = root.findViewById(R.id.opsTileImage)
        val video: AspectRatioTextureView = root.findViewById(R.id.opsTileVideo)
        val status: TextView = root.findViewById(R.id.opsTileStatus)
        val title: TextView = root.findViewById(R.id.opsTileTitle)
        private val refresh: Button = root.findViewById(R.id.opsTileRefresh)
        private val promote: Button = root.findViewById(R.id.opsTilePromote)

        var generation = 0
        var camera: CctvCamera? = null
        var player: ExoPlayer? = null
        var mjpeg: MjpegStreamPlayer? = null
        var still: Runnable? = null

        init {
            refresh.setOnClickListener {
                val index = tiles.indexOf(this)
                if (index >= 0) replace(index)
            }
            promote.setOnClickListener { promote(this) }
        }

        fun setStatus(text: String, color: Int) {
            status.text = text
            status.setTextColor(color)
        }

        fun release() {
            generation++
            clearStillRefresh(this)
            player?.let { active ->
                runCatching { active.clearVideoTextureView(video) }
                runCatching { active.stop() }
                runCatching { active.release() }
            }
            player = null
            mjpeg?.stop()
            mjpeg = null
            image.setImageDrawable(null)
            image.visibility = View.VISIBLE
            video.visibility = View.GONE
            video.setAspectRatio(0f)
        }
    }
}
