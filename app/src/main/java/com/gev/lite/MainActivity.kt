package com.gev.lite

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * A small 3D-globe viewer: photorealistic globe with 3D buildings plus public
 * traffic cameras.
 *
 * Layout of responsibilities:
 *  - Kotlin owns the network. Native HTTP has no CORS, so the public camera
 *    catalogs and frames are fetched directly, with no proxy and no server.
 *  - The WebView owns the rendering: Cesium draws the globe, the 3D buildings
 *    and the camera pins.
 *  - The bridge between them is [Bridge], plus `GEVLite.setCameras(...)` in the
 *    other direction.
 */
class MainActivity : Activity() {

    private companion object {
        const val TAG = "GodsEyeLite"
        const val PREFS = "gev-lite"
        const val PREF_ION_TOKEN = "ion_token"

        /** DelDOT's stream host is friendlier to a browser identity than the media stack's default UA. */
        const val BROWSER_MEDIA_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"

        /** How often an open snapshot panel re-fetches its frame. */
        const val STILL_REFRESH_MS = 10_000L

        /**
         * Placeholder video URL for a Webcamtaxi camera whose stream is only
         * resolved when the pin is opened. It marks the camera as live for the
         * drawer and the globe without pretending to be playable.
         */
        const val WEBCAMTAXI_LAZY = "webcamtaxi:lazy"

        /**
         * How many times one sweep may re-run to cover cameras that arrived
         * while it was probing. Each pass only probes ids without a verdict, so
         * the second pass is cheap and a third is almost always empty.
         */
        const val HEALTH_SWEEP_PASSES = 3
        /**
         * When a sweep has not finished by now, look again. A full pass over
         * the catalog takes minutes, and Android can freeze the app in the
         * middle of it; this is what makes the next check pick up the rest.
         */
        const val HEALTH_RETRY_MS = 15 * 60 * 1000L

        /**
         * Caltrans' HLS host can take half a minute to answer a playlist, which
         * is why the stream looks dead at the default couple of seconds. The
         * panel shows the still underneath while this is happening.
         */
        const val CALTRANS_CONNECT_TIMEOUT_MS = 20_000
        const val CALTRANS_READ_TIMEOUT_MS = 30_000
        const val CALTRANS_CLIP_TIMEOUT_MS = 40_000L

        /**
         * Served by WebViewAssetLoader. A real https origin (rather than
         * file://) is what gives the page a secure, stable origin, so Cesium's
         * blob-backed web workers work and the Cesium ion token can be scoped
         * to this exact origin.
         */
        const val APP_ORIGIN = "https://appassets.androidplatform.net"
        const val START_URL = "$APP_ORIGIN/assets/web/index.html"

        const val REQUEST_NOTIFICATIONS = 102
    }

    private lateinit var webView: WebView
    private lateinit var statusBar: LinearLayout
    private lateinit var status: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var ionTokenInput: EditText
    private lateinit var cameraPanel: LinearLayout
    private lateinit var frameMedia: FrameLayout
    private lateinit var frameImage: ImageView
    private lateinit var frameVideo: AspectRatioTextureView
    /** Plays the YouTube embed a Webcamtaxi camera ships with. */
    private lateinit var frameWeb: WebView
    private lateinit var cameraTitle: TextView
    private lateinit var cameraCredit: TextView
    private lateinit var cameraActions: LinearLayout
    private lateinit var fullscreenOverlay: LinearLayout
    private lateinit var fullscreenTitle: TextView
    private lateinit var favFrame: Button
    private lateinit var fullFav: Button
    private lateinit var opsWallController: OpsWallController
    private var fullscreen = false

    private val repository = CctvRepository()
    private val flights = FlightRepository()
    private val satellites = SatelliteRepository()
    private val events = EventsRepository()
    private val weather = WeatherRepository()
    private val radar = RadarRepository()
    private val vessels = VesselRepository()
    private val spaceWeather = SpaceWeatherRepository()
    private val skylineRepository by lazy {
        SkylineRepository(
            cacheFile = File(cacheDir, "skyline_catalog.json"),
            seedJson = runCatching {
                assets.open("skyline_cities.json").bufferedReader().use { it.readText() }
            }.getOrNull(),
        )
    }
    private val flightFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val satelliteFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val eventFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val weatherFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val radarFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val vesselFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val spaceWeatherFetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val detailsInFlight: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private val vesselDetailsInFlight: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private val io: ExecutorService = Executors.newFixedThreadPool(4)
    private val geocoder = GeocoderRepository()
    private val main = Handler(Looper.getMainLooper())

    private var geoCallback: android.webkit.GeolocationPermissions.Callback? = null
    private var geoOrigin: String? = null

    /** Cameras by id, so a tap in the globe can be resolved back to a frame URL. */
    private val cameras = LinkedHashMap<String, CctvCamera>()
    /** Cameras waiting for the next 400 ms WebView batch. */
    private val cameraBatch = ArrayList<CctvCamera>()
    private var cameraFlushScheduled = false
    /** Guards the drawer's manual refresh so two taps cannot run two sweeps. */
    private val insecamRefreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val opentopiaRefreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    private var selected: CctvCamera? = null
    private var globeReady = false
    private var pendingWatchAlertConfig: ServiceWatchConfig? = null
    private var watchAlertReceiverRegistered = false

    private val watchAlertStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            pushServiceWatchAlertsState()
        }
    }
    private var clipPlayer: ExoPlayer? = null
    private val insecam by lazy { InsecamRepository(this) }
    private val opentopia by lazy { OpentopiaRepository(this) }
    private val webcamtaxi by lazy { WebcamtaxiRepository(this) }
    /** Webcamtaxi records by globe id, so a tap can resolve its live stream. */
    private val webcamtaxiById =
        java.util.concurrent.ConcurrentHashMap<String, WebcamtaxiEntry>()
    private val sanctions by lazy { SanctionsRepository(this) }
    private val sanctionsLoading = java.util.concurrent.atomic.AtomicBoolean(false)
    private val cameraHealth by lazy { CameraHealth(this) }
    private val healthProbing = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Set when cameras arrive while a health sweep is already running. */
    private val healthResweep = java.util.concurrent.atomic.AtomicBoolean(false)
    /** The scheduled resume for a sweep that stopped before finishing. */
    @Volatile private var healthRetry: Runnable? = null
    /**
     * The newest Insecam list. The catalog streams in waves, so the sweep that
     * started on the first wave has to be able to pick up the cameras that
     * landed while it was probing.
     */
    @Volatile private var insecamEntries: List<InsecamEntry> = emptyList()
    private var mjpegPlayer: MjpegStreamPlayer? = null
    private var stillRefresh: Runnable? = null
    private var skylineStarted = false

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private var ionToken: String
        get() = prefs.getString(PREF_ION_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(PREF_ION_TOKEN, value.trim()).apply()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Debug builds only: makes the globe inspectable over chrome://inspect
        // (adb forward to the webview_devtools_remote socket), which is how the
        // imagery and bridge problems in this app were diagnosed.
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        setContentView(R.layout.activity_main)

        statusBar = findViewById(R.id.statusBar)
        status = findViewById(R.id.status)
        settingsPanel = findViewById(R.id.settingsPanel)
        ionTokenInput = findViewById(R.id.ionTokenInput)
        cameraPanel = findViewById(R.id.cameraPanel)
        frameMedia = findViewById(R.id.frameMedia)
        applyNormalMediaSize()
        frameImage = findViewById(R.id.frameImage)
        frameVideo = findViewById(R.id.frameVideo)
        frameWeb = findViewById(R.id.frameWeb)
        with(frameWeb.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // Same identity as the globe's WebView: YouTube serves its player
            // only to a browser it recognises.
            userAgentString = WebSettings.getDefaultUserAgent(this@MainActivity)
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        frameWeb.setBackgroundColor(android.graphics.Color.BLACK)
        frameWeb.webChromeClient = android.webkit.WebChromeClient()
        // The player page is served from the app's own origin, the same one the
        // globe runs on: an embed loaded as the top-level document is rejected
        // by YouTube, and inside this page it gets the referrer it wants.
        val playerLoader = bundledAssetLoader()
        frameWeb.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val response = playerLoader.shouldInterceptRequest(request.url) ?: return null
                val headers = HashMap(response.responseHeaders ?: emptyMap())
                headers["Cache-Control"] = "no-store"
                response.responseHeaders = headers
                return response
            }

        }
        cameraTitle = findViewById(R.id.cameraTitle)
        cameraCredit = findViewById(R.id.cameraCredit)
        cameraActions = findViewById(R.id.cameraActions)
        fullscreenOverlay = findViewById(R.id.fullscreenOverlay)
        fullscreenTitle = findViewById(R.id.fullscreenTitle)
        favFrame = findViewById(R.id.favFrame)
        fullFav = findViewById(R.id.fullFav)

        opsWallController = OpsWallController(
            activity = this,
            panel = findViewById(R.id.opsWallPanel),
            cameras = cameras,
            frameRepository = repository,
            skylineRepository = skylineRepository,
            io = io,
            main = main,
            onClose = { onOpsWallClosed() },
            onPromote = { cameraId -> promoteOpsWallTile(cameraId) },
            onSeed = { mode -> requestOpsWallSeed(mode) },
        )

        setUpWebView()
        setUpButtons()
        loadCameras()
    }

    /** Serves the bundled assets on the app's own origin, for both WebViews. */
    private fun bundledAssetLoader(): WebViewAssetLoader =
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

    private fun setUpWebView() {
        webView = findViewById(R.id.webView)
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            // The bundled app is same-origin with itself; remote tiles are CORS-enabled.
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.setBackgroundColor(0xFF07070B.toInt())

        val assetLoader = bundledAssetLoader()

        webView.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val response = assetLoader.shouldInterceptRequest(request.url) ?: return null
                // Bundled assets are replaced wholesale on every install, but the
                // WebView caches them heuristically. Without this, an update keeps
                // running the PREVIOUS build's app.js until the cache expires —
                // which is exactly what hid a HUD change until a hard reload.
                // Only intercepted (bundled) responses are marked; remote requests
                // like the Cesium CDN keep their normal caching.
                val headers = HashMap(response.responseHeaders ?: emptyMap())
                headers["Cache-Control"] = "no-store"
                response.responseHeaders = headers
                return response
            }

            override fun onPageFinished(view: WebView, url: String) {
                Log.i(TAG, "page loaded: $url")
                // Push state as soon as the page is up; the bridge's onGlobeReady
                // covers the case where Cesium says hello first.
                pushToken()
                pushPacks()
                if (cameras.isNotEmpty()) pushCameras()
                // A reload builds a fresh page with an empty dead set, so the
                // cameras the probe has taken off the globe would all come back
                // until the next sweep. Re-send them with the rest of the state.
                pushCameraHealth()
            }
        }

        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: android.webkit.GeolocationPermissions.Callback
            ) {
                val hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (hasFine || hasCoarse) {
                    callback.invoke(origin, true, false)
                } else {
                    geoCallback = callback
                    geoOrigin = origin
                    androidx.core.app.ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(
                            android.Manifest.permission.ACCESS_FINE_LOCATION,
                            android.Manifest.permission.ACCESS_COARSE_LOCATION
                        ),
                        101
                    )
                }
            }
        }

        webView.addJavascriptInterface(Bridge(), "GEVAndroid")
        webView.loadUrl(START_URL)
    }

    private fun setUpButtons() {
        findViewById<Button>(R.id.keyButton).setOnClickListener {
            ionTokenInput.setText(ionToken)
            settingsPanel.visibility = View.VISIBLE
        }
        findViewById<Button>(R.id.saveKey).setOnClickListener {
            ionToken = ionTokenInput.text.toString()
            settingsPanel.visibility = View.GONE
            pushToken()
        }
        findViewById<Button>(R.id.closeKey).setOnClickListener {
            settingsPanel.visibility = View.GONE
        }
        fun reload() {
            selected?.let { camera ->
                cameraTitle.text = camera.name
                fullscreenTitle.text = camera.name
                cameraCredit.text = camera.credit
                if (camera.pack == "skyline" && !camera.pageUrl.isNullOrBlank()) {
                    // A Skyline token is session-bound: reload must fetch a new
                    // one rather than merely reusing the resolved URL.
                    openCamera(camera.id)
                } else {
                    // Through the same dispatch: a reload of a Webcamtaxi camera
                    // has to restart its embed, not drop back to a still.
                    showCameraMedia(camera)
                }
            }
        }
        findViewById<Button>(R.id.reloadFrame).setOnClickListener { reload() }
        findViewById<Button>(R.id.fullReload).setOnClickListener { reload() }
        favFrame.setOnClickListener {
            selected?.let { camera -> toggleFavorite(camera) }
        }
        fullFav.setOnClickListener {
            selected?.let { camera -> toggleFavorite(camera) }
        }
        findViewById<Button>(R.id.closeFrame).setOnClickListener { closeCameraPanel() }
        findViewById<Button>(R.id.exitFull).setOnClickListener { exitFullscreen() }
        findViewById<Button>(R.id.fullFrame).setOnClickListener { enterFullscreen() }
        findViewById<Button>(R.id.wallFrame).setOnClickListener { openWallFromCurrentCamera() }

        // Tapping the picture is the quickest fullscreen gesture; in fullscreen
        // it toggles the controls so the feed can be watched unobstructed.
        frameMedia.setOnClickListener {
            when {
                fullscreen -> {
                    fullscreenOverlay.visibility =
                        if (fullscreenOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
                selected != null -> enterFullscreen()
            }
        }
    }

    private fun loadCameras() {
        // Pack metadata is static. Pushing it first gives the drawer its rows,
        // credits and FLY TO targets before the first overseas host answers.
        pushPacks()
        io.execute {
            val loaded = repository.loadAll { pack, packCameras ->
                main.post {
                    if (isFinishing) return@post
                    for (camera in packCameras) cameras[camera.id] = camera
                    cameraBatch.addAll(packCameras)
                    Log.i(TAG, "camera pack ${pack.key}: ${packCameras.size} (${cameras.size} total)")
                    status.text = buildStatusLine(cameras.values)
                    scheduleCameraFlush()
                }
            }
            main.post {
                if (isFinishing) return@post
                flushCameraBatch()
                status.text = buildStatusLine(loaded)
                Log.i(TAG, "cameras loaded: ${loaded.size} (${cameras.size} unique)")
                // Skyline needs a first-run crawl plus city geocoding. It runs
                // after the ordinary packs so it can never delay their pins.
                loadSkyline()
            }
        }
        io.execute {
            insecam.load { entries -> pushInsecamEntries(entries) }
            // The last wave can land while a sweep is still running, and a wave
            // that arrives after the final pass used to wait for the next launch.
            // Ask once more now that the catalog has settled: ids with a verdict
            // are skipped, so this costs only the stragglers.
            probeInsecamHealth(insecamEntries)
            // Each stage above streams its own pins; this single push at the end
            // reconciles cameras whose name, stream or position changed.
            main.post { if (!isFinishing) pushCameras() }
        }
        io.execute {
            // Second keyless catalog. Its own thread, so a slow directory can
            // never delay the Insecam sweep or the bundled packs.
            val loaded = runCatching { opentopia.load { list -> pushCameraList(list) } }
                .getOrElse {
                    Log.w(TAG, "opentopia failed: ${it.message}")
                    emptyList()
                }
            if (loaded.isNotEmpty()) pushCameraList(loaded)
            pushOpentopiaHidden()
        }
        io.execute {
            // Third camera source, and the only bundled one: Webcamtaxi's pages
            // answer a plain GET with a Cloudflare challenge, so the catalog is
            // built at release time. Its thumbnails and its streams are served
            // without the challenge, which is all the pins need.
            val entries = runCatching { webcamtaxi.load() }.getOrElse {
                Log.w(TAG, "webcamtaxi failed: ${it.message}")
                emptyList()
            }
            if (entries.isEmpty()) return@execute
            val converted = entries.map { entry ->
                val id = webcamtaxi.cameraId(entry)
                webcamtaxiById[id] = entry
                val live = webcamtaxi.isLive(entry)
                CctvCamera(
                    id = id,
                    pack = "webcamtaxi",
                    name = entry.name,
                    lat = entry.lat,
                    lon = entry.lon,
                    imageUrl = entry.thumbUrl,
                    credit = webcamtaxi.credit(entry),
                    // Marks the pin as live for the drawer and the globe. The
                    // player URL is built from the entry when the camera is
                    // opened (see showWebcamtaxi); the marker only says the
                    // camera has one.
                    videoUrl = if (live) WEBCAMTAXI_LAZY else null,
                    region = entry.region,
                    category = "scenic",
                    pageUrl = webcamtaxi.pageUrl(entry),
                )
            }
            pushCameraList(converted)
            Log.i(TAG, "webcamtaxi: ${converted.size} cameras")
        }
        io.execute {
            // Treasury's sanctions list, used to flag ships and aircraft that
            // the app is already showing. Loaded after the pins so it can never
            // delay the globe; a failure just leaves the lookup empty.
            runCatching { sanctions.load() }
                .onFailure { Log.w(TAG, "sanctions load failed: ${it.message}") }
        }
    }

    /**
     * Streams one Insecam stage onto the globe.
     *
     * Only ids the globe has never seen are batched. Re-sending the whole
     * camera list on every stage made the WebView throw away and rebuild every
     * point primitive, which costs more the larger the catalog gets.
     */
    private fun pushInsecamEntries(entries: List<InsecamEntry>) {
        if (entries.isEmpty()) return
        // A camera the probe found dead stays off the globe even when the
        // directory lists it again: the verdict is cached for half a day, so an
        // interrupted prune cannot put a broken pin back on the next launch.
        val live = entries.filterNot { cameraHealth.isKnownDead(it.id) }
        if (live.isEmpty()) return
        val converted = live.map { e ->
            val region = when (e.country.trim().uppercase(Locale.US)) {
                "US", "UNITED STATES", "CA", "CANADA", "MX", "MEXICO" -> "na"
                "JP", "JAPAN", "AU", "AUSTRALIA", "NZ", "NEW ZEALAND", "SG", "SINGAPORE", "HK", "HONG KONG", "KR", "TW" -> "apac"
                else -> "europe"
            }
            CctvCamera(
                id = e.id,
                pack = "insecam",
                name = e.name,
                lat = e.lat,
                lon = e.lon,
                imageUrl = "",           // keep blank so HTTPS WebView never blocks http:// thumbs
                credit = "Insecam (GeoIP approx.)",
                videoUrl = e.streamUrl,  // routed to MjpegStreamPlayer below
                region = region,
                category = "scenic",
            )
        }
        pushCameraList(converted)
        probeInsecamHealth(entries)
    }

    /**
     * Checks whether the Insecam streams actually answer, then hides the ones
     * that do not. A large share of that directory is offline — in a sample of
     * 26 distinct hosts, 19 refused the connection — and a pin that can only
     * open onto "OFFLINE" is worse than no pin. Probes are cached for half a
     * day, so the cost is paid once.
     */
    private fun probeInsecamHealth(entries: List<InsecamEntry>) {
        if (entries.isEmpty() || io.isShutdown) return
        insecamEntries = entries
        // The cached verdicts are already on disk, so the drawer can say how
        // many cameras are held back from the first moments of the launch
        // rather than minutes later, when the sweep finishes.
        pushCameraHealth()
        if (!healthProbing.compareAndSet(false, true)) {
            // A sweep is running over an earlier, shorter list. The catalog is
            // still streaming in, so remember that another pass is owed instead
            // of dropping it; otherwise everything after the first wave stayed
            // unchecked — and its dead pins stayed on the globe — until the
            // next launch.
            healthResweep.set(true)
            return
        }
        io.execute {
            // A phone that freezes the app mid-sweep leaves the rest of the
            // catalog unprobed. Ask for another run while this one is still
            // going: the work is lost with the process, but a resume scheduled
            // from here survives a pause long enough to matter.
            healthRetry?.let { main.removeCallbacks(it) }
            val retry = Runnable { probeInsecamHealth(insecamEntries) }
            healthRetry = retry
            main.postDelayed(retry, HEALTH_RETRY_MS)
            try {
                var pass = 0
                do {
                    // sweep() hands back only cameras that failed twice running; a
                    // single failure is hidden from the globe but left in the
                    // catalog, so one bad afternoon cannot erase a working layer.
                    // Cameras with a fresh verdict are skipped, so a second pass
                    // only costs the ones that arrived mid-sweep. Each batch of
                    // probes is saved and published before the next one starts,
                    // so an interrupted sweep still leaves its verdicts behind.
                    val batch = insecamEntries
                    val report = cameraHealth.sweep(
                        batch.associate { it.id to it.streamUrl },
                        onProgress = { publishCameraHealth() },
                    )
                    // Hiding them is not enough: the directory keeps listing cameras
                    // that have gone away, so without this the same dead pins come
                    // back on every launch and the layer always looks half broken.
                    if (report.prunable.isNotEmpty()) insecam.retain(report.prunable)
                    publishCameraHealth()
                    // A sweep that stopped early — the app was frozen, the phone
                    // interrupted the thread — leaves cameras without a verdict.
                    // Take another pass at the rest now instead of waiting for
                    // the next launch to finish the job.
                    if (report.probed in 1 until report.total &&
                        pass + 1 < HEALTH_SWEEP_PASSES
                    ) {
                        healthResweep.set(true)
                    }
                    pass++
                } while (healthResweep.getAndSet(false) && pass < HEALTH_SWEEP_PASSES)
            } catch (t: Throwable) {
                Log.w(TAG, "camera health sweep failed", t)
            } finally {
                main.removeCallbacks(retry)
                healthRetry = null
                healthProbing.set(false)
                // Close the window where a camera arrived between the loop's
                // last check and this flag clearing: that request set the
                // pending flag but found the runner gone, so nothing would
                // have picked it up until the next launch.
                if (healthResweep.get()) probeInsecamHealth(insecamEntries)
            }
        }
    }

    /**
     * A camera that accepted the connection but never painted a frame is no more
     * useful than one that refused it. Count it the way the probe does, so a
     * repeat offender is deleted from the catalog, and take its pin off the globe
     * for this run.
     *
     * A placeholder frame is different: the camera answered and drew its own
     * "no video" card, which it also does while rebooting or at night with no
     * source. That hides the pin but never counts towards deletion.
     */
    private fun noteUnplayable(id: String, placeholder: Boolean = false) {
        if (io.isShutdown) return
        io.execute {
            val result = if (placeholder) ProbeResult.BLANK else ProbeResult.DEAD
            cameraHealth.applyResults(mapOf(id to result), System.currentTimeMillis())
            if (result == ProbeResult.DEAD && cameraHealth.prunable.contains(id)) {
                insecam.retain(setOf(id))
            }
            evaluate("window.GEVLite && GEVLite.markCameraDead(${JSONArray().put(id)})")
        }
    }

    /**
     * Publishes the probe's verdicts after a batch of them.
     *
     * The drawer's HIDDEN count comes from the same set, so this also keeps it
     * climbing while a sweep runs instead of jumping once at the end.
     */
    private fun publishCameraHealth() {
        val hidden = cameraHealth.unreachable
        main.post {
            if (isFinishing) return@post
            hidden.forEach { cameras.remove(it) }
            status.text = buildStatusLine(cameras.values.toList())
            pushCameraHealth()
        }
    }

    /** Sends the ids the probe found unreachable to the globe. */
    private fun pushCameraHealth() {
        val unreachable = cameraHealth.unreachable
        val json = JSONArray().apply { unreachable.forEach { put(it) } }
        evaluate("window.GEVLite && GEVLite.setCameraHealth($json)")
        // Dead Insecam cameras are filtered out before they are ever sent, so
        // the drawer cannot count them itself the way it counts a pack's own
        // pins. Tell it how many were held back.
        evaluate("window.GEVLite && GEVLite.setPackHidden('insecam', ${unreachable.size})")
    }

    /**
     * Merges one source's cameras into the globe.
     *
     * Only ids the globe has never seen are batched, the same way Insecam's
     * stages are handled: re-sending a whole list makes the WebView throw away
     * and rebuild every point primitive.
     */
    private fun pushCameraList(list: List<CctvCamera>) {
        if (list.isEmpty()) return
        main.post {
            if (isFinishing) return@post
            val fresh = ArrayList<CctvCamera>()
            for (camera in list) {
                if (cameras.put(camera.id, camera) == null) fresh.add(camera)
            }
            status.text = buildStatusLine(cameras.values.toList())
            if (fresh.isEmpty()) return@post
            cameraBatch.addAll(fresh)
            scheduleCameraFlush()
        }
    }

    /**
     * Manual refresh from the camera drawer. Insecam polls `/en/bynew/` first,
     * so newly added cameras land within seconds, then runs the full sweep.
     */
    private fun refreshInsecamCatalog() {
        if (io.isShutdown || !insecamRefreshing.compareAndSet(false, true)) return
        status.text = "Refreshing Insecam cameras..."
        io.execute {
            try {
                insecam.load(forceRefresh = true) { entries -> pushInsecamEntries(entries) }
                main.post {
                    if (!isFinishing) {
                        pushCameras()
                        status.text = buildStatusLine(cameras.values.toList())
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "insecam refresh failed", t)
            } finally {
                insecamRefreshing.set(false)
            }
        }
    }

    /** Drawer refresh for the second keyless catalog. */
    private fun refreshOpentopiaCatalog() {
        if (io.isShutdown || !opentopiaRefreshing.compareAndSet(false, true)) return
        io.execute {
            try {
                opentopia.load(forceRefresh = true) { list -> pushCameraList(list) }
                pushOpentopiaHidden()
            } catch (t: Throwable) {
                Log.w(TAG, "opentopia refresh failed", t)
            } finally {
                opentopiaRefreshing.set(false)
            }
        }
    }

    /**
     * Tells the drawer how many of the directory's cameras were dropped because
     * they sat on a coordinate that cannot locate them. Without this the pack
     * simply looks smaller than the last time it was opened.
     */
    private fun pushOpentopiaHidden() {
        val dropped = opentopia.lastDropped
        if (dropped <= 0) return
        evaluate("window.GEVLite && GEVLite.setPackHidden('opentopia', $dropped)")
    }

    private fun loadSkyline() {
        if (skylineStarted || io.isShutdown) return
        skylineStarted = true
        io.execute {
            val loaded = runCatching { skylineRepository.load() }
                .getOrElse {
                    Log.w(TAG, "skyline failed: ${it.message}")
                    emptyList()
                }
            main.post {
                if (isFinishing) return@post
                Log.i(TAG, "skyline cameras: ${loaded.size}")
                if (loaded.isEmpty()) return@post
                for (camera in loaded) cameras[camera.id] = camera
                cameraBatch.addAll(loaded)
                status.text = buildStatusLine(cameras.values)
                scheduleCameraFlush()
            }
        }
    }

    /**
     * The top bar used to list every city, which truncated into an unreadable
     * wall on a phone. A three-number summary fits on one line at any count.
     */
    private fun buildStatusLine(loaded: Collection<CctvCamera>): String {
        if (loaded.isEmpty()) return "No cameras reachable — check your connection"
        val packs = loaded.groupingBy { it.pack }.eachCount().size
        val live = loaded.count { it.isLive }
        return "${compactCount(loaded.size)} cams · ${compactCount(packs)} packs · ${compactCount(live)} live"
    }

    /** Keeps the header to one line even with the full world-wide catalog. */
    private fun compactCount(value: Int): String = when {
        value >= 1_000_000 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
        value >= 1_000 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
        else -> value.toString()
    }

    /** Batches pack completions so the bridge is not called once per camera. */
    private fun scheduleCameraFlush() {
        if (cameraFlushScheduled) return
        cameraFlushScheduled = true
        main.postDelayed({
            cameraFlushScheduled = false
            flushCameraBatch()
        }, 400L)
    }

    private fun flushCameraBatch() {
        if (cameraBatch.isEmpty()) return
        val batch = ArrayList(cameraBatch)
        cameraBatch.clear()
        val array = JSONArray()
        for (camera in batch) array.put(cameraJson(camera))
        evaluate("window.GEVLite && GEVLite.addCameras($array)")
    }

    private fun cameraJson(camera: CctvCamera): JSONObject = JSONObject()
        .put("id", camera.id)
        .put("pack", camera.pack)
        .put("name", camera.name)
        .put("lat", camera.lat)
        .put("lon", camera.lon)
        .put("region", camera.region)
        .put("category", camera.category)
        // The globe loads thumbnails from the publisher's CDN directly: a plain
        // <img> needs no CORS, and every pack serves https.
        .put("imageUrl", camera.imageUrl)
        // Lets the globe mark a camera card as live video; the native panel
        // itself already has the full camera record. Skyline cameras are
        // lazy-live: their token is not fetched until the pin is opened, but
        // they are still live streams and must appear under the LIVE filter.
        .put(
            "videoUrl",
            // Only Skyline is lazy-live: its token comes from the detail page.
            // A Webcamtaxi camera is marked live at load time and a still one
            // must stay still, so the fallback is keyed to the pack.
            camera.videoUrl
                ?: if (camera.pack == "skyline" && camera.pageUrl != null) "skyline:lazy" else "",
        )

    /** Sends the full globe camera list; used after a page reload. */
    private fun pushCameras() {
        if (cameras.isEmpty()) return
        val array = JSONArray()
        for (camera in cameras.values) array.put(cameraJson(camera))
        evaluate("window.GEVLite && GEVLite.setCameras($array)")
    }

    /** Fetches aircraft around the point the globe is looking at and pushes them back. */
    private fun loadFlights(lat: Double, lon: Double, radiusNm: Double) {
        if (io.isShutdown) return
        // One request at a time: a slow response must not stack up behind new ones.
        if (!flightFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val result = flights.fetchAround(lat, lon, radiusNm.toInt())
                if (result == null) {
                    evaluate("window.GEVLite && GEVLite.flightsFailed && GEVLite.flightsFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setFlights(${flights.toJson(result)})")
                    // Push the live planes immediately, then add service tags
                    // discovered from registration metadata. The lookup is
                    // cached per helicopter, so later polls do no network work.
                    val enriched = runCatching { flights.enrichEmergencyServices(result) }
                        .getOrDefault(result)
                    if (enriched !== result) {
                        evaluate("window.GEVLite && GEVLite.setFlights(${flights.toJson(enriched)})")
                    }
                }
            } finally {
                flightFetchInFlight.set(false)
            }
        }
    }

    /** Fetches the TLE catalog once and lets the WebView propagate the orbits locally. */
    private fun loadSatellites() {
        if (io.isShutdown || !satelliteFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val result = runCatching { satellites.load() }.getOrNull()
                if (result.isNullOrEmpty()) {
                    evaluate("window.GEVLite && GEVLite.satellitesFailed && GEVLite.satellitesFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setSatellites(${satellites.toJson(result)})")
                }
            } finally {
                satelliteFetchInFlight.set(false)
            }
        }
    }

    /** Fetches the keyless USGS + NASA EONET event feeds for the events layer. */
    private fun loadEvents() {
        if (io.isShutdown || !eventFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val result = runCatching { events.load() }.getOrNull()
                if (result.isNullOrEmpty()) {
                    evaluate("window.GEVLite && GEVLite.eventsFailed && GEVLite.eventsFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setEvents(${events.toJson(result)})")
                }
            } finally {
                eventFetchInFlight.set(false)
            }
        }
    }

    /** Fetches current conditions for the camera cities from Open-Meteo. */
    private fun loadWeather() {
        if (io.isShutdown || !weatherFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val result = runCatching { weather.load() }.getOrNull()
                if (result.isNullOrEmpty()) {
                    evaluate("window.GEVLite && GEVLite.weatherFailed && GEVLite.weatherFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setWeather(${weather.toJson(result)})")
                }
            } finally {
                weatherFetchInFlight.set(false)
            }
        }
    }

    /** Fetches the RainViewer frame manifest for the animated radar layer. */
    private fun loadRadar() {
        if (io.isShutdown || !radarFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val result = runCatching { radar.load() }.getOrNull()
                if (result == null) {
                    evaluate("window.GEVLite && GEVLite.radarFailed && GEVLite.radarFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setRadar($result)")
                }
            } finally {
                radarFetchInFlight.set(false)
            }
        }
    }

    /**
     * Fetches the keyless Digitraffic AIS feed for the ships layer. The layer
     * starts off, so this only runs after the globe asks for it and every 30 s
     * after that; nothing is downloaded at startup.
     */
    private fun loadVessels() {
        if (io.isShutdown || !vesselFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val result = runCatching { vessels.load() }.getOrNull()
                if (result.isNullOrEmpty()) {
                    evaluate("window.GEVLite && GEVLite.vesselsFailed && GEVLite.vesselsFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setVessels(${vessels.toJson(result)})")
                }
            } finally {
                vesselFetchInFlight.set(false)
            }
        }
    }

    /**
     * Fetches the keyless NOAA SWPC space-weather bundle for the aurora layer.
     * The layer starts off, so nothing is requested at startup: this only runs
     * after the globe asks, and every five minutes while the layer is active.
     */
    private fun loadSpaceWeather() {
        if (io.isShutdown || !spaceWeatherFetchInFlight.compareAndSet(false, true)) return
        io.execute {
            try {
                val payload = runCatching { spaceWeather.load() }.getOrNull()
                if (payload == null) {
                    evaluate("window.GEVLite && GEVLite.spaceWeatherFailed && GEVLite.spaceWeatherFailed()")
                } else {
                    evaluate("window.GEVLite && GEVLite.setSpaceWeather($payload)")
                }
            } finally {
                spaceWeatherFetchInFlight.set(false)
            }
        }
    }

    /** Fetches the photo and route for one tapped plane and pushes each to the globe as it arrives. */
    private fun loadFlightDetails(hex: String, callsign: String, lat: Double, lon: Double) {
        // A hex code is 6 hex digits. Anything else never reaches a URL or script.
        if (io.isShutdown || !Regex("^[0-9a-fA-F]{6}$").matches(hex)) return
        if (!detailsInFlight.add(hex)) return

        val pending = java.util.concurrent.atomic.AtomicInteger(2)
        val done: () -> Unit = {
            if (pending.decrementAndGet() == 0) {
                detailsInFlight.remove(hex)
            }
        }
        io.execute {
            try {
                flights.photoFor(hex)?.let { pushFlightDetail(hex, "photo", it) }
            } finally {
                done()
            }
        }
        io.execute {
            try {
                flights.routeFor(callsign, lat, lon)?.let { pushFlightDetail(hex, "route", it) }
            } finally {
                done()
            }
        }
    }

    private fun pushFlightDetail(hex: String, key: String, value: org.json.JSONObject) {
        evaluate("window.GEVLite && GEVLite.setFlightDetails('$hex', {$key: $value})")
    }

    /**
     * On-demand registry/voyage/photo enrichment for one tapped ship. Runs off
     * the AIS poll entirely: Portnet, Wikidata and Commons are only contacted
     * after a tap, and VesselRepository caches each result for six hours.
     */
    private fun loadVesselDetails(mmsi: String, imo: Int, name: String) {
        if (io.isShutdown || !Regex("^[0-9]{6,9}$").matches(mmsi)) return
        if (!vesselDetailsInFlight.add(mmsi)) return
        io.execute {
            try {
                val payload = runCatching {
                    vessels.detailsFor(mmsi.toLong(), imo, name)
                }.getOrNull()
                if (payload == null) {
                    evaluate("window.GEVLite && GEVLite.vesselDetailsFailed && GEVLite.vesselDetailsFailed('$mmsi')")
                } else {
                    evaluate("window.GEVLite && GEVLite.setVesselDetails('$mmsi', $payload)")
                }
            } finally {
                vesselDetailsInFlight.remove(mmsi)
            }
        }
    }

    /** Sends per-pack labels and required attributions. */
    private fun pushPacks() {
        val array = JSONArray()
        array.put(
            JSONObject()
                .put("key", "insecam")
                .put("label", "Insecam (IP Cams)")
                .put("credit", "Insecam (GeoIP approx.)")
                .put("region", "world")
                .put("category", "scenic")
                .put("centerLat", 52.5)
                .put("centerLon", -1.5)
                .put("flyHeightM", 1_800_000.0),
        )
        array.put(
            JSONObject()
                .put("key", "opentopia")
                .put("label", "Open Webcams")
                .put("credit", "Opentopia (public webcams)")
                .put("region", "world")
                .put("category", "scenic")
                .put("centerLat", 52.5)
                .put("centerLon", -1.5)
                .put("flyHeightM", 1_800_000.0),
        )
        array.put(
            JSONObject()
                .put("key", "webcamtaxi")
                .put("label", "Webcamtaxi")
                .put("credit", "Webcamtaxi (public webcams)")
                .put("region", "world")
                .put("category", "scenic")
                .put("centerLat", 20.0)
                .put("centerLon", 10.0)
                .put("flyHeightM", 1_800_000.0),
        )
        for (pack in CctvRepository.PACKS) {
            array.put(
                JSONObject()
                    .put("key", pack.key)
                    .put("label", pack.label)
                    .put("credit", pack.credit)
                    .put("region", pack.region)
                    .put("category", pack.category)
                    .put("centerLat", pack.centerLat)
                    .put("centerLon", pack.centerLon)
                    .put("flyHeightM", pack.flyHeightM),
            )
        }
        evaluate("window.GEVLite && GEVLite.setPacks($array)")
    }

    private fun pushToken() {
        evaluate("window.GEVLite && GEVLite.setIonToken(${JSONObject.quote(ionToken)})")
    }

    private fun evaluate(script: String) {
        main.post { if (!isFinishing) webView.evaluateJavascript(script, null) }
    }

    private fun evalJavascript(script: String, callback: (String?) -> Unit) {
        main.post {
            if (!isFinishing) webView.evaluateJavascript(script) { value -> callback(value) }
        }
    }

    private fun closeCameraPanel() {
        if (fullscreen) setFullscreen(false)
        cameraPanel.visibility = View.GONE
        clearStillRefresh()
        releaseWebPlayer()
        stopClip()
        mjpegPlayer?.stop()
        mjpegPlayer = null
        selected = null
    }

    private fun enterFullscreen() {
        if (selected == null || cameraPanel.visibility != View.VISIBLE) return
        setFullscreen(true)
    }

    private fun exitFullscreen() {
        setFullscreen(false)
    }

    /**
     * Expands the existing panel in place. The player, TextureView and still
     * remain attached; only layout parameters and the control chrome change,
     * so rotating or entering fullscreen never restarts the stream.
     */
    private fun setFullscreen(on: Boolean) {
        if (fullscreen == on) return
        fullscreen = on
        val panelParams = cameraPanel.layoutParams as FrameLayout.LayoutParams
        val mediaParams = frameMedia.layoutParams as LinearLayout.LayoutParams
        if (on) {
            statusBar.visibility = View.GONE
            panelParams.height = FrameLayout.LayoutParams.MATCH_PARENT
            panelParams.gravity = Gravity.TOP
            cameraPanel.layoutParams = panelParams
            cameraPanel.setBackgroundColor(0xFF000000.toInt())
            cameraPanel.setPadding(0, 0, 0, 0)
            mediaParams.height = 0
            mediaParams.weight = 1f
            frameMedia.layoutParams = mediaParams
            cameraTitle.visibility = View.GONE
            cameraCredit.visibility = View.GONE
            cameraActions.visibility = View.GONE
            fullscreenTitle.text = selected?.name.orEmpty()
            fullscreenOverlay.visibility = View.VISIBLE
        } else {
            panelParams.height = FrameLayout.LayoutParams.WRAP_CONTENT
            panelParams.gravity = Gravity.BOTTOM
            cameraPanel.layoutParams = panelParams
            cameraPanel.setBackgroundColor(0xF00A0A0F.toInt())
            cameraPanel.setPadding(dp(12), dp(12), dp(12), dp(12))
            mediaParams.height = normalMediaHeight()
            mediaParams.weight = 0f
            frameMedia.layoutParams = mediaParams
            cameraTitle.visibility = View.VISIBLE
            cameraCredit.visibility = View.VISIBLE
            cameraActions.visibility = View.VISIBLE
            fullscreenOverlay.visibility = View.GONE
            if (!opsWallController.isShowing) statusBar.visibility = View.VISIBLE
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    /** Leaves room for the action row when the phone is in landscape. */
    private fun normalMediaHeight(): Int {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return dp(if (landscape) 160 else 240)
    }

    private fun applyNormalMediaSize() {
        if (fullscreen) return
        val params = frameMedia.layoutParams as? LinearLayout.LayoutParams ?: return
        params.height = normalMediaHeight()
        params.weight = 0f
        frameMedia.layoutParams = params
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // configChanges keeps playback alive; only the normal panel needs its
        // media row shortened so its buttons remain reachable in landscape.
        applyNormalMediaSize()
    }

    private fun onOpsWallClosed() {
        statusBar.visibility = View.VISIBLE
    }

    /** Camera-panel WALL: pin this camera, then fill from the current view. */
    private fun openWallFromCurrentCamera() {
        val camera = selected ?: return
        val currentId = camera.id
        evalJavascript(
            "window.GEVLite && GEVLite.opsWallSeed ? " +
                "JSON.stringify(GEVLite.opsWallSeed('current', ${JSONObject.quote(currentId)})) : null",
        ) { raw ->
            main.post {
                if (selected?.id != currentId) return@post
                val payload = OpsWallPayload.parse(raw)
                if (payload.ids.isNotEmpty() || payload.pool.isNotEmpty()) {
                    showOpsWall(payload)
                } else {
                    showOpsWall(fallbackOpsWallPayload("current", currentId))
                }
            }
        }
    }

    private fun requestOpsWallSeed(mode: String) {
        if (!opsWallController.isShowing) return
        evalJavascript(
            "window.GEVLite && GEVLite.opsWallSeed ? " +
                "JSON.stringify(GEVLite.opsWallSeed(${JSONObject.quote(mode)})) : null",
        ) { raw ->
            main.post {
                if (!opsWallController.isShowing) return@post
                val payload = OpsWallPayload.parse(raw)
                when {
                    payload.ids.isNotEmpty() || payload.pool.isNotEmpty() ->
                        opsWallController.open(payload)
                    mode == "favs" ->
                        opsWallController.open(OpsWallPayload())
                    else ->
                        opsWallController.open(fallbackOpsWallPayload(mode, null))
                }
            }
        }
    }

    private fun showOpsWall(payload: OpsWallPayload) {
        closeCameraPanel()
        statusBar.visibility = View.GONE
        opsWallController.open(payload)
    }

    private fun openOpsWallFromJson(raw: String) {
        showOpsWall(OpsWallPayload.parse(raw))
    }

    private fun promoteOpsWallTile(cameraId: String) {
        openCamera(cameraId)
        enterFullscreen()
    }

    private fun fallbackOpsWallPayload(mode: String, currentId: String?): OpsWallPayload {
        val all = cameras.values.toList()
        val preferred = all.filter {
            it.playsInWall
        }.ifEmpty { all }
        val current = currentId?.let { cameras[it] }
        val ordered = when (mode) {
            "near" -> {
                val origin = current ?: selected
                if (origin == null) preferred.shuffled() else preferred.sortedBy {
                    haversineKm(origin.lat, origin.lon, it.lat, it.lon)
                }
            }
            else -> preferred.shuffled()
        }
        val ids = LinkedHashSet<String>()
        current?.let { ids.add(it.id) }
        for (camera in ordered) {
            if (ids.size >= 4) break
            ids.add(camera.id)
        }
        val pool = LinkedHashSet<String>()
        current?.let { pool.add(it.id) }
        for (camera in preferred) {
            if (pool.size >= 96) break
            pool.add(camera.id)
        }
        return OpsWallPayload(ids = ids.toList(), pool = pool.toList())
    }

    private fun haversineKm(
        lat1: Double, lon1: Double, lat2: Double, lon2: Double,
    ): Double {
        val rad = Math.PI / 180
        val dLat = (lat2 - lat1) * rad
        val dLon = (lon2 - lon1) * rad
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(lat1 * rad) * Math.cos(lat2 * rad) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    private fun openCamera(id: String) {
        val camera = cameras[id] ?: return
        // A camera opened from the globe or search takes over from the wall.
        if (opsWallController.isShowing) opsWallController.close()
        selected = camera
        cameraTitle.text = camera.name
        fullscreenTitle.text = camera.name
        cameraCredit.text = camera.credit
        cameraPanel.visibility = View.VISIBLE
        showCameraMedia(camera)
        refreshFavoriteButton(camera)
    }

    /**
     * Picks the player a camera needs. Kept in one place because a resume, a
     * favourite and a tap all have to land on the same branch: Skyline resolves
     * a token, Webcamtaxi plays an embed, everything else is a clip or a still.
     */
    private fun showCameraMedia(camera: CctvCamera) {
        when {
            camera.pack == "skyline" && !camera.pageUrl.isNullOrBlank() -> showSkyline(camera)
            // Includes the cameras the directory publishes without a player:
            // showWebcamtaxi falls back to the picture and says so.
            camera.pack == "webcamtaxi" -> showWebcamtaxi(camera)
            else -> showMedia(camera)
        }
    }

    /**
     * SkylineWebcams tokens are session-bound, so the poster is shown first and
     * a fresh detail page is fetched on every open/reload. The stream is played
     * only after the token has been rewritten to the real live endpoint.
     */
    private fun showSkyline(camera: CctvCamera) {
        releaseWebPlayer()
        stopClip()
        clearStillRefresh()
        frameVideo.setAspectRatio(0f)
        frameVideo.visibility = View.GONE
        frameImage.visibility = View.VISIBLE
        if (camera.imageUrl.isNotBlank()) loadFrame(camera)
        cameraCredit.text = "${camera.credit}  ·  ${getString(R.string.skyline_resolving)}"
        val pageUrl = camera.pageUrl ?: return
        io.execute {
            val stream = runCatching { skylineRepository.resolveStream(pageUrl) }.getOrNull()
            main.post {
                if (isFinishing || selected?.id != camera.id) return@post
                if (stream == null) {
                    cameraCredit.text =
                        "${camera.credit}  ·  ${getString(R.string.skyline_unavailable)}"
                    showStill(camera)
                } else {
                    val live = camera.copy(videoUrl = stream)
                    selected = live
                    showMedia(live)
                }
            }
        }
    }

    /**
     * Opens a Webcamtaxi camera.
     *
     * The directory plays its cameras through a YouTube embed, which ExoPlayer
     * cannot drive and whose segments googlevideo refuses outside the player, so
     * the embed runs in the panel's WebView (see player.html for the wrapper
     * that gives it the referrer it insists on). A camera with no player, or a
     * page with no stream at all, is shown as the directory's picture and the
     * credit line says so.
     */
    private fun showWebcamtaxi(camera: CctvCamera) {
        val embed = webcamtaxiById[camera.id]?.let { webcamtaxi.embedUrl(it) }
        if (embed == null) {
            // A camera the directory publishes without a player (Twitch, or a
            // page with no stream at all) is shown as its picture. Say so on the
            // credit line, so a still is not read as a stream that never starts.
            val still = camera.copy(
                credit = "${camera.credit}  ·  ${getString(R.string.webcamtaxi_still)}"
            )
            selected = still
            showMedia(still)
            // showMedia leaves the credit line alone for a still, so the note
            // about it has to be written here.
            cameraCredit.text = still.credit
            return
        }
        stopClip()
        clearStillRefresh()
        mjpegPlayer?.stop()
        mjpegPlayer = null
        frameVideo.setAspectRatio(0f)
        frameVideo.visibility = View.GONE
        frameImage.visibility = View.GONE
        // The poster is only needed when the player has to boot; the embed
        // paints its own frame within a second or two.
        frameWeb.visibility = View.VISIBLE
        cameraCredit.text = camera.credit
        frameWeb.loadUrl(
            "https://appassets.androidplatform.net/assets/player.html?src=" +
                android.net.Uri.encode(embed)
        )
    }

    /** Stops the embedded player; leaving it loaded would keep decoding. */
    private fun releaseWebPlayer() {
        if (!this::frameWeb.isInitialized) return
        if (frameWeb.visibility == View.VISIBLE) {
            frameWeb.loadUrl("about:blank")
        }
        frameWeb.visibility = View.GONE
    }

    /**
     * Favorites live in the WebView's localStorage so the drawer and the native
     * panel share one list. The native button mirrors that state for the camera
     * that is currently open.
     */
    private fun refreshFavoriteButton(camera: CctvCamera) {
        setFavoriteButtons(false)
        webView.evaluateJavascript(
            "window.GEVLite && GEVLite.isCameraFavorite ? " +
                "GEVLite.isCameraFavorite(${JSONObject.quote(camera.id)}) : false",
        ) { value ->
            if (selected?.id == camera.id) setFavoriteButtons(value == "true")
        }
    }

    private fun toggleFavorite(camera: CctvCamera) {
        webView.evaluateJavascript(
            "window.GEVLite && GEVLite.toggleCameraFavorite ? " +
                "GEVLite.toggleCameraFavorite(${JSONObject.quote(camera.id)}) : false",
        ) { value ->
            if (selected?.id == camera.id) setFavoriteButtons(value == "true")
        }
    }

    private fun setFavoriteButtons(saved: Boolean) {
        val label = getString(if (saved) R.string.fav_saved else R.string.fav_save)
        favFrame.text = label
        fullFav.text = label
    }

    /** Shows the clip when the feed publishes one, otherwise the still. */
    private fun showMedia(camera: CctvCamera) {
        releaseWebPlayer()
        stopClip()
        clearStillRefresh()
        mjpegPlayer?.stop()
        mjpegPlayer = null
        frameVideo.setAspectRatio(0f)
        if (camera.pack == "insecam" && !camera.videoUrl.isNullOrBlank()) {
            frameVideo.visibility = View.GONE
            frameImage.visibility = View.VISIBLE
            // The previous camera's last frame would otherwise stay on screen
            // until this one paints, and a stale "NO VIDEO" card under the new
            // camera's name reads as if every camera were broken.
            frameImage.setImageDrawable(null)
            cameraCredit.text = "${camera.credit}  ·  ${getString(R.string.frame_loading)}"
            mjpegPlayer = MjpegStreamPlayer(frameImage) { stateText ->
                if (selected?.id == camera.id) {
                    cameraCredit.text = "${camera.credit}  ·  $stateText"
                }
                if (stateText.startsWith("NO VIDEO")) {
                    noteUnplayable(
                        camera.id,
                        placeholder = stateText.contains("placeholder"),
                    )
                } else if (stateText.startsWith("LIVE")) {
                    evaluate(
                        "window.GEVLite && GEVLite.clearCameraDead(${JSONObject.quote(camera.id)})",
                    )
                }
            }.also { it.start(camera.videoUrl) }
            return
        }
        frameImage.setImageDrawable(null)
        val clip = camera.videoUrl
        if (clip == null) {
            frameVideo.visibility = View.GONE
            frameImage.visibility = View.VISIBLE
            loadFrame(camera)
            return
        }

        // TextureView must be laid out before ExoPlayer attaches its Surface.
        // A GONE TextureView has no surface; the decoder then initializes and
        // fails with a rendered-output error on some Android GPUs.
        frameVideo.visibility = View.VISIBLE
        if (camera.imageUrl.isNotBlank()) {
            frameImage.visibility = View.VISIBLE
            loadFrame(camera)
        } else {
            frameImage.visibility = View.GONE
        }
        playClip(clip, camera)
    }

    /**
     * Plays a live HLS clip, muted.
     *
     * ExoPlayer + TextureView rather than VideoView: VideoView renders into a
     * SurfaceView, which does not composite correctly in the same window as a
     * hardware-accelerated WebView — the clip decoded (the codec logged frames)
     * but the panel showed nothing but its background colour. A TextureView is
     * an ordinary view, so it composites with the rest of the layout.
     *
     * If the clip cannot be played, this falls back to the still frame so the
     * panel never ends up empty.
     */
    private fun playClip(url: String, camera: CctvCamera) {
        releasePlayer()
        cameraCredit.text = "${camera.credit}  \u00b7  ${getString(R.string.frame_loading)}"
        // ExoPlayer attaches its own TextureView listener and waits for the
        // surface, so this is safe even while the panel is still being laid out.
        startClip(url, camera)
    }

    private fun startClip(url: String, camera: CctvCamera) {
        val player = ExoPlayer.Builder(this).build()
        clipPlayer = player
        val isCaltrans = url.startsWith("https://wzmedia.dot.ca.gov/")
        val isSkyline = url.startsWith("https://hd-auth.skylinewebcams.com/")
        val fallbackDelay = when {
            isCaltrans -> CALTRANS_CLIP_TIMEOUT_MS
            isSkyline -> 14_000L
            else -> 6_000L
        }
        val timeoutRunnable = Runnable {
            if (clipPlayer == player && selected?.id == camera.id && !player.isPlaying && player.playbackState != Player.STATE_READY) {
                Log.w(TAG, "clip playback timed out, falling back to still image")
                showStill(camera)
            }
        }
        try {
            player.setVideoTextureView(frameVideo)
            player.volume = 0f
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (selected?.id == camera.id) {
                        frameVideo.setAspectRatio(videoSize.width, videoSize.height)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && selected?.id == camera.id) {
                        main.removeCallbacks(timeoutRunnable)
                        cameraCredit.text = camera.credit
                        // The still stays as the poster until the first frame
                        // is decoded, so there is never a black gap.
                        frameVideo.visibility = View.VISIBLE
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && selected?.id == camera.id) {
                        main.removeCallbacks(timeoutRunnable)
                        cameraCredit.text = camera.credit
                        frameVideo.visibility = View.VISIBLE
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (selected?.id == camera.id) {
                        Log.i(TAG, "clip first frame: ${camera.pack}")
                        clearStillRefresh()
                        frameImage.visibility = View.GONE
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    main.removeCallbacks(timeoutRunnable)
                    val httpError =
                        error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
                    Log.w(
                        TAG,
                        "clip failed: ${error.errorCodeName} (${error.cause?.message})" +
                            (httpError?.let { " code=${it.responseCode} at ${it.dataSpec.uri}" } ?: ""),
                    )
                    if (selected?.id == camera.id) showStill(camera)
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
                // Its own map sends a browser identity and referer.
                http.setDefaultRequestProperties(mapOf("Referer" to "https://deldot.gov/map/"))
            }
            if (isSkyline) {
                // The Skyline CDN checks the embedding site. These headers are
                // attached to the playlist and every segment request.
                http.setDefaultRequestProperties(
                    mapOf(
                        "Origin" to "https://www.skylinewebcams.com",
                        "Referer" to "https://www.skylinewebcams.com/",
                    ),
                )
            }
            // Infers HLS for .m3u8 (DelDOT/Norway) and progressive MP4 for
            // TfL's short clips; forcing HlsMediaSource would break the clips.
            val source = DefaultMediaSourceFactory(http)
                .createMediaSource(MediaItem.fromUri(url))
            Log.i(
                TAG,
                "clip start: ${camera.pack} ${if (isSkyline) "skyline" else "generic"}",
            )
            player.setMediaSource(source)
            player.prepare()
            player.playWhenReady = true
            main.postDelayed(timeoutRunnable, fallbackDelay)
        } catch (error: Exception) {
            main.removeCallbacks(timeoutRunnable)
            Log.w(TAG, "clip failed: ${error.message}")
            showStill(camera)
        }
    }

    /** Falls back to the still image for a feed whose clip will not play. */
    private fun showStill(camera: CctvCamera) {
        releasePlayer()
        clearStillRefresh()
        frameVideo.setAspectRatio(0f)
        frameVideo.visibility = View.GONE
        frameImage.visibility = View.VISIBLE
        // DelDOT publishes no still. Without this guard the fallback tried to
        // fetch "", which threw on a worker thread and took the app down.
        if (camera.imageUrl.isBlank()) {
            frameImage.setImageDrawable(null)
            cameraCredit.text = "${camera.credit}  \u00b7  ${getString(R.string.frame_failed)}"
            return
        }
        loadFrame(camera)
    }

    private fun stopClip() {
        releasePlayer()
    }

    /** Cancels the pending auto-refresh of a snapshot frame. */
    private fun clearStillRefresh() {
        stillRefresh?.let { main.removeCallbacks(it) }
        stillRefresh = null
    }

    private fun releasePlayer() {
        clipPlayer?.let { player ->
            runCatching { player.clearVideoTextureView(frameVideo) }
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        clipPlayer = null
        frameVideo.setAspectRatio(0f)
    }

    private fun loadFrame(camera: CctvCamera, auto: Boolean = false) {
        clearStillRefresh()
        if (!auto) {
            cameraCredit.text = "${camera.credit}  ·  ${getString(R.string.frame_loading)}"
        }
        io.execute {
            val bytes = repository.fetchFrame(camera.imageUrl)
            val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            main.post {
                if (isFinishing || selected?.id != camera.id) return@post
                if (bitmap != null) {
                    frameImage.setImageBitmap(bitmap)
                    cameraCredit.text = camera.credit
                } else if (!auto || frameImage.drawable == null) {
                    // A failed refresh keeps the last good frame on screen.
                    frameImage.setImageDrawable(null)
                    cameraCredit.text = "${camera.credit}  ·  ${getString(R.string.frame_failed)}"
                }

                val clipPlaying = camera.videoUrl != null && clipPlayer?.isPlaying == true
                if (cameraPanel.visibility != View.VISIBLE || clipPlaying) return@post
                // WSDOT, DriveBC and the other snapshot packs publish stills
                // only. Refreshing while the panel is open is what makes them
                // a live view instead of one frozen frame.
                val next = Runnable {
                    if (!isFinishing && selected?.id == camera.id && cameraPanel.visibility == View.VISIBLE) {
                        loadFrame(camera, auto = true)
                    }
                }
                stillRefresh = next
                main.postDelayed(next, STILL_REFRESH_MS)
            }
        }
    }

    /** The WebView calls into these; they arrive on a background thread. */
    private inner class Bridge {
        @JavascriptInterface
        fun onGlobeReady() {
            main.post {
                globeReady = true
                pushToken()
                pushPacks()
                pushCameras()
                pushServiceWatchAlertsState()
                pushServiceWatchAlertHistory()
                loadSatellites()
            }
        }

        @JavascriptInterface
        fun startServiceWatchAlerts(
            lat: Double,
            lon: Double,
            radiusKm: Double,
            roles: String,
        ) {
            main.post { this@MainActivity.startServiceWatchAlerts(lat, lon, radiusKm, roles) }
        }

        @JavascriptInterface
        fun stopServiceWatchAlerts() {
            main.post { this@MainActivity.stopServiceWatchAlerts() }
        }

        @JavascriptInterface
        fun clearServiceWatchAlertHistory() {
            main.post {
                ServiceWatchAlertStore.clear(this@MainActivity)
                pushServiceWatchAlertHistory()
            }
        }

        @JavascriptInterface
        fun openCamera(id: String) {
            // Must be qualified: an unqualified call here resolves to THIS method
            // (the nearest enclosing declaration), which posts itself again and
            // spins the main thread forever without ever opening the panel.
            main.post { this@MainActivity.openCamera(id) }
        }

        /** WebView drawer's WALL entry point: JSON array or {ids,pool}. */
        @JavascriptInterface
        fun openOpsWall(cameraIdsJson: String) {
            main.post { this@MainActivity.openOpsWallFromJson(cameraIdsJson) }
        }

        /** Camera drawer's Insecam refresh action. */
        @JavascriptInterface
        fun refreshCameras() {
            main.post {
                this@MainActivity.refreshInsecamCatalog()
                this@MainActivity.refreshOpentopiaCatalog()
            }
        }

        /** Vessel IMOs on the SDN list, so the globe can ring those hulls. */
        @JavascriptInterface
        fun sanctionedImos(): String {
            val repo = this@MainActivity.sanctions
            if (!repo.ready) return ""
            return try {
                repo.imoArrayJson()
            } catch (t: Throwable) {
                Log.w(TAG, "sanctions index failed", t)
                ""
            }
        }

        /**
         * OFAC cross-check for one tapped ship or aircraft. The index is built
         * once at startup; if it is not ready yet this loads it, then answers.
         * Returns `{}` when the subject is not listed.
         */
        @JavascriptInterface
        fun checkSanctions(queryJson: String): String {
            val repo = this@MainActivity.sanctions
            // Never download on the WebView thread. Until the index is in memory
            // an empty string means "not ready": the caller skips the badge and
            // asks again later, instead of caching a miss that would be wrong.
            if (!repo.ready) {
                if (this@MainActivity.sanctionsLoading.compareAndSet(false, true)) {
                    this@MainActivity.io.execute {
                        try {
                            repo.load()
                        } catch (t: Throwable) {
                            Log.w(TAG, "sanctions load failed", t)
                        } finally {
                            this@MainActivity.sanctionsLoading.set(false)
                        }
                    }
                }
                return ""
            }
            return try {
                repo.matchJson(queryJson)
            } catch (t: Throwable) {
                Log.w(TAG, "sanctions lookup failed", t)
                ""
            }
        }

        @JavascriptInterface
        fun requestFlights(lat: Double, lon: Double, radiusNm: Double) {
            loadFlights(lat, lon, radiusNm)
        }

        @JavascriptInterface
        fun requestSatellites() {
            loadSatellites()
        }

        @JavascriptInterface
        fun requestEvents() {
            loadEvents()
        }

        @JavascriptInterface
        fun requestWeather() {
            loadWeather()
        }

        @JavascriptInterface
        fun requestRadar() {
            loadRadar()
        }

        @JavascriptInterface
        fun requestVessels() {
            loadVessels()
        }

        @JavascriptInterface
        fun requestSpaceWeather() {
            loadSpaceWeather()
        }

        /**
         * Command-panel place lookup. The WebView debounces, so this sees at
         * most one call per settled query; the repository owns the cache.
         * Results go back as JSON text because the array can contain quotes.
         */
        @JavascriptInterface
        fun searchPlaces(query: String, requestId: Int) {
            val trimmed = query.trim()
            if (trimmed.length < 2 || io.isShutdown) return
            io.execute {
                val results = runCatching { geocoder.search(trimmed) }.getOrElse { JSONArray() }
                evaluate(
                    "window.GEVLite && GEVLite.setPlaceSearchResults(" +
                        "$requestId, ${JSONObject.quote(results.toString())})",
                )
            }
        }

        @JavascriptInterface
        fun requestVesselDetails(mmsi: String, imo: Int, name: String) {
            loadVesselDetails(mmsi, imo, name)
        }

        @JavascriptInterface
        fun requestFlightDetails(hex: String, callsign: String, lat: Double, lon: Double) {
            loadFlightDetails(hex, callsign, lat, lon)
        }

        /** Opens an allow-listed external attribution/photo page in the browser. */
        @JavascriptInterface
        fun openLink(url: String) {
            val uri = android.net.Uri.parse(url)
            val host = uri.host.orEmpty()
            val allowed = host == "planespotters.net" || host.endsWith(".planespotters.net") ||
                host == "open-meteo.com" || host.endsWith(".open-meteo.com") ||
                host == "commons.wikimedia.org" || host.endsWith(".wikimedia.org") ||
                host == "wikidata.org" || host.endsWith(".wikidata.org") ||
                host == "en.wikipedia.org" || host.endsWith(".wikipedia.org") ||
                host == "vesselfinder.com" || host.endsWith(".vesselfinder.com") ||
                host == "marinetraffic.com" || host.endsWith(".marinetraffic.com")
            if (uri.scheme != "https" || !allowed) return
            this@MainActivity.runOnUiThread {
                runCatching {
                    this@MainActivity.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, uri),
                    )
                }
            }
        }

        @JavascriptInterface
        fun log(message: String) {
            Log.i(TAG, "globe: $message")
        }
    }

    @Deprecated("Framework Activity back handling")
    override fun onBackPressed() {
        when {
            opsWallController.isShowing -> opsWallController.close()
            fullscreen -> exitFullscreen()
            settingsPanel.visibility == View.VISIBLE -> settingsPanel.visibility = View.GONE
            cameraPanel.visibility == View.VISIBLE -> closeCameraPanel()
            else -> super.onBackPressed()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        when (requestCode) {
            101 -> {
                val granted = grantResults.isNotEmpty() &&
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                geoCallback?.invoke(geoOrigin, granted, false)
                geoCallback = null
                geoOrigin = null
            }
            REQUEST_NOTIFICATIONS -> {
                val config = pendingWatchAlertConfig
                pendingWatchAlertConfig = null
                val granted = grantResults.isNotEmpty() &&
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                if (config != null) {
                    if (granted) {
                        launchServiceWatchAlerts(config)
                    } else {
                        pushServiceWatchAlertsState(false, "DENIED", null)
                    }
                }
            }
            else -> super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    private fun registerWatchAlertReceiver() {
        if (watchAlertReceiverRegistered) return
        val filter = IntentFilter(ServiceWatchService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(watchAlertStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(watchAlertStateReceiver, filter)
        }
        watchAlertReceiverRegistered = true
    }

    private fun unregisterWatchAlertReceiver() {
        if (!watchAlertReceiverRegistered) return
        runCatching { unregisterReceiver(watchAlertStateReceiver) }
        watchAlertReceiverRegistered = false
    }

    private fun startServiceWatchAlerts(
        lat: Double,
        lon: Double,
        radiusKm: Double,
        rolesText: String,
    ) {
        val roles = ServiceWatchRole.parseCsv(rolesText)
        if (!lat.isFinite() || !lon.isFinite() || !radiusKm.isFinite() || radiusKm <= 0) {
            pushServiceWatchAlertsState(false, "ERROR", null)
            return
        }
        if (roles.isEmpty()) {
            pushServiceWatchAlertsState(false, "PICK ROLE", null)
            return
        }
        val config = ServiceWatchConfig(
            lat = lat,
            lon = lon,
            radiusKm = radiusKm,
            roles = roles,
        )
        if (
            Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingWatchAlertConfig = config
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS,
            )
            return
        }
        launchServiceWatchAlerts(config)
    }

    private fun launchServiceWatchAlerts(config: ServiceWatchConfig) {
        val intent = Intent(this, ServiceWatchService::class.java).apply {
            action = ServiceWatchService.ACTION_START
            putExtra(ServiceWatchService.EXTRA_LAT, config.lat)
            putExtra(ServiceWatchService.EXTRA_LON, config.lon)
            putExtra(ServiceWatchService.EXTRA_RADIUS_KM, config.radiusKm)
            putExtra(
                ServiceWatchService.EXTRA_ROLES,
                config.roles.joinToString(",") { it.wire },
            )
        }
        try {
            startForegroundService(intent)
            pushServiceWatchAlertsState(true, "", config)
        } catch (error: Exception) {
            Log.w(TAG, "could not start Service Watch alerts: ${error.message}")
            pushServiceWatchAlertsState(false, "ERROR", null)
        }
    }

    private fun stopServiceWatchAlerts() {
        pendingWatchAlertConfig = null
        runCatching { stopService(Intent(this, ServiceWatchService::class.java)) }
        pushServiceWatchAlertsState(false, "", null)
    }

    /** Restores the alert UI from the service after the WebView reloads or the app resumes. */
    private fun pushServiceWatchAlertsState(
        on: Boolean = ServiceWatchService.isRunning,
        message: String = "",
        config: ServiceWatchConfig? = ServiceWatchService.activeConfig,
    ) {
        // onCreate marks the service running just before onStartCommand stores its
        // config. The start broadcast will follow; do not flip the UI off in between.
        if (on && config == null && ServiceWatchService.isRunning) return
        val activeConfig = config.takeIf { on }
        val configJson = if (activeConfig == null) {
            "null"
        } else {
            JSONObject()
                .put("lat", activeConfig.lat)
                .put("lon", activeConfig.lon)
                .put("radiusKm", activeConfig.radiusKm)
                .put("roles", JSONArray(activeConfig.roles.map { it.wire }))
                .toString()
        }
        val enabled = activeConfig != null
        evaluate(
            "window.GEVLite && typeof GEVLite.setServiceWatchAlertsState === 'function' " +
                "&& GEVLite.setServiceWatchAlertsState($enabled, " +
                "${JSONObject.quote(message)}, $configJson)"
        )
    }

    private fun pushServiceWatchAlertHistory() {
        val history = ServiceWatchAlertStore.load(this)
        evaluate(
            "window.GEVLite && typeof GEVLite.setServiceWatchAlertHistory === 'function' " +
                "&& GEVLite.setServiceWatchAlertHistory(${ServiceWatchAlertStore.encode(history)})"
        )
    }

    override fun onPause() {
        ServiceWatchService.appVisible = false
        unregisterWatchAlertReceiver()
        super.onPause()
        webView.onPause()
        if (this::frameWeb.isInitialized) frameWeb.onPause()
        opsWallController.onPause()
        clearStillRefresh()
        mjpegPlayer?.stop()
        mjpegPlayer = null
        // Do not keep streaming a clip (or holding the decoder) in the background.
        clipPlayer?.let { player -> runCatching { if (player.isPlaying) player.pause() } }
    }

    override fun onResume() {
        super.onResume()
        ServiceWatchService.appVisible = true
        registerWatchAlertReceiver()
        webView.onResume()
        if (this::frameWeb.isInitialized) frameWeb.onResume()
        // Coming back from the background is where Android can hand the WebView
        // a GPU surface that Cesium's context cannot draw into. The page checks
        // for that and rebuilds itself; see checkRender() in app.js.
        evaluate("window.GEVLite && GEVLite.checkRender && GEVLite.checkRender()")
        pushServiceWatchAlertsState()
        pushServiceWatchAlertHistory()
        opsWallController.onResume()
        if (cameraPanel.visibility == View.VISIBLE) {
            selected?.let { camera ->
                // An embed survives a trip to the background (frameWeb.onResume
                // above already resumed it); reloading would restart the stream
                // and lose seconds of it to a black frame.
                val embedSurvived = camera.pack == "webcamtaxi" &&
                    frameWeb.visibility == View.VISIBLE
                if (!embedSurvived) showCameraMedia(camera)
            }
        }
    }

    override fun onDestroy() {
        ServiceWatchService.appVisible = false
        unregisterWatchAlertReceiver()
        pendingWatchAlertConfig = null
        opsWallController.shutdown()
        clearStillRefresh()
        stopClip()
        mjpegPlayer?.stop()
        mjpegPlayer = null
        io.shutdownNow()
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        if (this::frameWeb.isInitialized) {
            (frameWeb.parent as? android.view.ViewGroup)?.removeView(frameWeb)
            frameWeb.destroy()
        }
        super.onDestroy()
    }
}
