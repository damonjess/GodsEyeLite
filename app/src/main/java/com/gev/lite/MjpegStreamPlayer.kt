package com.gev.lite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.ImageView
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams live MJPEG (multipart/x-mixed-replace) or refreshing single-JPEG IP cameras
 * directly into an ImageView without blocking on unbounded readBytes() calls.
 */
class MjpegStreamPlayer(
    private val target: ImageView,
    private val onStatus: (String) -> Unit,
) {
    companion object {
        private const val TAG = "MjpegStreamPlayer"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_FRAME_BYTES = 2 * 1024 * 1024
        /**
         * How long a stream may run without a decodable JPEG before it is called
         * out. Plenty of IP cameras accept the connection and then send bytes
         * that never form a frame; without this the panel sat on "Loading
         * frame…" over noise forever.
         */
        private const val FIRST_FRAME_TIMEOUT_MS = 12_000L
        /**
         * Consecutive synthetic "no video" cards that mean the camera has no
         * picture to send. One card can be a camera that is still starting.
         */
        private const val CARD_FRAMES_BEFORE_REPORT = 2
        /** Let a starting camera paint over its first card before judging it. */
        private const val CARD_GRACE_MS = 1_000L
        private const val MIN_FRAME_INTERVAL_MS = 120L // ~8 fps cap
        private const val SNAPSHOT_REFRESH_MS = 4_000L
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"
    }

    private val main = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean(false)
    @Volatile
    private var activeConnection: HttpURLConnection? = null
    private var worker: Thread? = null

    fun start(streamUrl: String) {
        stop()
        stopped.set(false)
        worker = Thread({ runLoop(streamUrl) }, "mjpeg-player").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped.set(true)
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
        worker?.interrupt()
        worker = null
    }

    private fun runLoop(streamUrl: String) {
        var gotAnyFrame = false
        // Card counting survives reconnects: a snapshot camera that only ever
        // sends its card reconnects every few seconds, so a per-connection
        // counter would never see a second frame.
        var cardFrames = 0
        var firstCardAt = 0L
        var judging = true
        var announcedLive = false
        while (!stopped.get()) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
                }
                activeConnection = connection
                if (connection.responseCode !in 200..299) {
                    if (!gotAnyFrame) postStatus("OFFLINE (HTTP ${connection.responseCode})")
                    return
                }

                val isMultipart = connection.contentType
                    ?.contains("multipart", ignoreCase = true) == true
                val input = BufferedInputStream(connection.inputStream, 16 * 1024)
                val frameOut = ByteArrayOutputStream(64 * 1024)

                var capturing = false
                var prev = -1
                var lastUiMs = 0L
                val openedAt = System.currentTimeMillis()

                while (!stopped.get()) {
                    if (!gotAnyFrame &&
                        System.currentTimeMillis() - openedAt > FIRST_FRAME_TIMEOUT_MS
                    ) {
                        postStatus("NO VIDEO (no frame received)")
                        return
                    }
                    val b = input.read()
                    if (b == -1) break

                    if (!capturing) {
                        if (prev == 0xFF && b == 0xD8) {
                            frameOut.reset()
                            frameOut.write(0xFF)
                            frameOut.write(0xD8)
                            capturing = true
                        }
                    } else {
                        frameOut.write(b)
                        if (frameOut.size() > MAX_FRAME_BYTES) {
                            capturing = false
                            frameOut.reset()
                        } else if (prev == 0xFF && b == 0xD9) {
                            capturing = false
                            val now = System.currentTimeMillis()
                            if (!gotAnyFrame || now - lastUiMs >= MIN_FRAME_INTERVAL_MS) {
                                val bytes = frameOut.toByteArray()
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                if (bmp != null) {
                                    lastUiMs = now
                                    gotAnyFrame = true
                                    // Only judge until the first real picture: a
                                    // camera that starts painting is live even
                                    // if a card follows it later.
                                    val card = judging && FrameQuality.isPlaceholder(bmp)
                                    if (card) {
                                        if (cardFrames == 0) firstCardAt = now
                                        cardFrames++
                                        postFrame(bmp)
                                        // A couple of seconds of cards means the
                                        // encoder has no picture to send at all.
                                        if (cardFrames >= CARD_FRAMES_BEFORE_REPORT &&
                                            now - firstCardAt >= CARD_GRACE_MS
                                        ) {
                                            postStatus("NO VIDEO (placeholder frame)")
                                            return
                                        }
                                    } else {
                                        judging = false
                                        cardFrames = 0
                                        if (!announcedLive) {
                                            announcedLive = true
                                            postStatus(
                                                if (isMultipart) "LIVE MJPEG" else "LIVE SNAPSHOT",
                                            )
                                        }
                                        postFrame(bmp)
                                    }
                                }
                            }
                            frameOut.reset()
                            if (!isMultipart) break
                        }
                    }
                    prev = b
                }

                // Single-frame JPEG cameras close after one image; sleep then re-poll.
                if (!stopped.get() && !isMultipart && gotAnyFrame) {
                    sleepInterruptible(SNAPSHOT_REFRESH_MS)
                } else {
                    break
                }
            } catch (error: Exception) {
                if (!stopped.get()) {
                    Log.w(TAG, "stream error ($streamUrl): ${error.message}")
                    if (!gotAnyFrame) postStatus("OFFLINE")
                }
                break
            } finally {
                runCatching { connection?.disconnect() }
                if (activeConnection === connection) activeConnection = null
            }
        }
    }

    private fun sleepInterruptible(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (!stopped.get() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun postFrame(bitmap: Bitmap) {
        main.post {
            if (!stopped.get()) target.setImageBitmap(bitmap)
        }
    }

    private fun postStatus(text: String) {
        main.post {
            if (!stopped.get()) onStatus(text)
        }
    }
}
