package com.rokicinemon.monitor.camera.panasonic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics

/** Retrieves, decodes, and publishes the newest camera preview frames. */
class PreviewStreamWorker(
    private val camera: PanasonicCameraSession,
    private val onFrame: (Bitmap, PreviewImageFrame) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onStopped: () -> Unit = {},
) {
    @Volatile
    private var running = false

    @Volatile
    private var paused = false
    private val pauseLock = java.lang.Object()
    private var grabInFlight = false

    private var grabThread: Thread? = null
    private var decodeThread: Thread? = null
    private val slot = LatestFrameBuffer<PreviewImageFrame>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // Bitmap ring: each frame remains untouched for POOL_SIZE decode cycles so the GL upload, magnifier, and scopes can safely read it.
    private val bitmapPool = arrayOfNulls<Bitmap>(POOL_SIZE)
    private var poolIndex = 0
    private val decodeOptions = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    val isRunning: Boolean get() = running

    // When event diagnostics are enabled, records changes in the LiveView data-container header.
    private var lastHeaderSignature = Long.MIN_VALUE
    private var lastHeaderLogMs = 0L
    private var headerChangesSinceLog = 0
    private var headerLogCount = 0

    /** Records changes to the preview container header when detailed event diagnostics are enabled. */
    private fun logStreamHeaderChange(signature: Long, raw: ByteArray, nowMs: Long) {
        if (signature == lastHeaderSignature) return
        lastHeaderSignature = signature
        headerChangesSinceLog++
        if (headerLogCount >= HEADER_LOG_MAX || nowMs - lastHeaderLogMs < HEADER_LOG_MIN_INTERVAL_MS) return
        lastHeaderLogMs = nowMs
        headerLogCount++
        val formatHexBytes = raw.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        ConnectionDiagnostics.appendDiagnosticEntry("LIVEVIEW-HEADER geändert (#$headerLogCount, $headerChangesSinceLog Änderung(en)): ${raw.size} Bytes: $formatHexBytes")
        headerChangesSinceLog = 0
    }

    /** Starts the preview retrieval and decode workers. */
    fun launchPreviewWorker() {
        if (running) return
        running = true

        grabThread = Thread({ receiveFrameLoop() }, "lumix-liveview-grab").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        decodeThread = Thread({ frameDecodeLoop() }, "lumix-liveview-decode").apply {
            start()
        }
    }

    /** Pauses JPEG retrieval without stopping the camera-side PTP preview mode. */
    fun pauseStreamAndAwait() {
        var interrupted = false
        synchronized(pauseLock) {
            paused = true
            while (running && grabInFlight) {
                try {
                    pauseLock.wait()
                } catch (_: InterruptedException) {
                    // Do not continue while a USB transaction is still running.
                    interrupted = true
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Bildabruf für Kameraeinstellung pausiert")
    }

    /** Resumes preview retrieval after a temporary pause. */
    fun resumePreviewAcquisition() {
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
        ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Bildabruf fortgesetzt")
    }

    /** Stops preview retrieval and optionally waits for the worker to finish. */
    fun stopPreviewAcquisition(join: Boolean = false) {
        if (!running) return
        running = false
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
        slot.sealBuffer()
        grabThread?.interrupt()
        decodeThread?.interrupt()
        if (join) {
            try {
                grabThread?.join(STOP_JOIN_MS)
            } catch (_: InterruptedException) {
            }
            try {
                decodeThread?.join(STOP_JOIN_MS)
            } catch (_: InterruptedException) {
            }
        }
        grabThread = null
        decodeThread = null
    }

    /** Continuously requests camera preview containers while the stream is active. */
    private fun receiveFrameLoop() {
        var sampleCount = 0
        var sampleTotalMs = 0L
        var sampleMaxMs = 0L
        var consecutiveErrors = 0
        var lastFrameAtMs = 0L
        var emptyFrames = 0
        var maxFrameGapMs = 0L
        try {
            while (running) {
                synchronized(pauseLock) {
                    while (paused && running) pauseLock.wait()
                    if (!running) break
                    grabInFlight = true
                }
                val grabStarted = android.os.SystemClock.elapsedRealtime()
                val frame = try {
                    camera.requestPreviewImage()
                } catch (t: Throwable) {
                    if (running) {
                        consecutiveErrors++
                        Log.w(TAG, "Fehler beim Abrufen des Kamerabildes ($consecutiveErrors/3)", t)
                        ConnectionDiagnostics.appendDiagnosticEntry("USB/PTP-FEHLER $consecutiveErrors/3: ${t.javaClass.simpleName}: ${t.message}")
                        if (consecutiveErrors >= 3) {
                            reportStreamError(t)
                            break
                        }
                        // A single USB/PTP interruption does not stop the stream immediately.
                        Thread.sleep(150L * consecutiveErrors)
                        continue
                    } else break
                } finally {
                    synchronized(pauseLock) {
                        grabInFlight = false
                        pauseLock.notifyAll()
                    }
                }

                consecutiveErrors = 0
                val grabMs = android.os.SystemClock.elapsedRealtime() - grabStarted
                sampleCount++
                sampleTotalMs += grabMs
                sampleMaxMs = maxOf(sampleMaxMs, grabMs)
                if (sampleCount >= METRICS_INTERVAL) {
                    val report = "USB/PTP: $sampleCount Abrufe, Durchschnitt ${sampleTotalMs / sampleCount} ms, Maximum ${sampleMaxMs} ms"
                    Log.i(TAG, report)
                    ConnectionDiagnostics.appendDiagnosticEntry(report)
                    sampleCount = 0
                    sampleTotalMs = 0L
                    sampleMaxMs = 0L
                }

                if (frame != null) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (lastFrameAtMs != 0L) {
                        val gapMs = now - lastFrameAtMs
                        maxFrameGapMs = maxOf(maxFrameGapMs, gapMs)
                        if (gapMs >= FRAME_GAP_LOG_MS) {
                            ConnectionDiagnostics.appendDiagnosticEntry("LIVEVIEW-LÜCKE: ${gapMs} ms seit letztem Kamerabild; letzter USB/PTP-Abruf=${grabMs} ms; JPEG=${frame.jpeg.size} Byte")
                        }
                    }
                    lastFrameAtMs = now
                    frame.headerRaw?.let { raw -> logStreamHeaderChange(frame.headerSignature, raw, now) }
                    if (emptyFrames > 0) {
                        ConnectionDiagnostics.appendDiagnosticEntry("LEERE PTP-ABRUFE: $emptyFrames vor nächstem Bild; aktueller Abruf=${grabMs} ms")
                        emptyFrames = 0
                    }
                    slot.offerLatestFrame(frame)
                } else {
                    emptyFrames++
                    // DeviceBusy or an unavailable frame is a normal PTP state.
                    // Do not issue LIVEVIEW_START again; that would interrupt the
                    // active stream and create recurring short preview gaps.
                    Thread.sleep(BACKOFF_MS)
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            slot.sealBuffer()
            mainHandler.post {
                try {
                    onStopped()
                } catch (callbackError: Throwable) {
                    Log.e(TAG, "Fehler im LiveView-Stopp-Callback", callbackError)
                }
            }
        }
    }

    /**
     * Decodes JPEG data into reusable bitmaps rather than allocating a new bitmap for every frame.
     * This keeps the high-frequency preview path allocation-light; call only from the decode worker.
     */
    private fun decodeStreamFrame(jpeg: ByteArray): Bitmap? {
        val index = poolIndex
        poolIndex = (poolIndex + 1) % POOL_SIZE
        decodeOptions.inBitmap = bitmapPool[index]
        try {
            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, decodeOptions)
            bitmapPool[index] = decoded
            return decoded
        } catch (_: IllegalArgumentException) {
            // The dimensions or format do not match the previous bitmap, so allocate a replacement.
            decodeOptions.inBitmap = null
            bitmapPool[index] = null
            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, decodeOptions)
            bitmapPool[index] = decoded
            return decoded
        } finally {
            decodeOptions.inBitmap = null
        }
    }

    /** Decodes the newest queued preview image and publishes it to the monitor. */
    private fun frameDecodeLoop() {
        var sampleCount = 0
        var sampleTotalMs = 0L
        var sampleMaxMs = 0L
        var slowDecodeCount = 0
        var lastWidth = 0
        var lastHeight = 0
        try {
            while (true) {
                val frame = slot.takeLatestFrame() ?: break
                val decodeStarted = android.os.SystemClock.elapsedRealtime()
                val bitmap = try {
                    decodeStreamFrame(frame.jpeg)
                } catch (t: Throwable) {
                    Log.w(TAG, "Kamerabild konnte nicht dekodiert werden", t)
                    ConnectionDiagnostics.appendDiagnosticEntry("JPEG-FEHLER: ${t.javaClass.simpleName}: ${t.message}")
                    null
                }

                val decodeMs = android.os.SystemClock.elapsedRealtime() - decodeStarted
                sampleCount++
                sampleTotalMs += decodeMs
                sampleMaxMs = maxOf(sampleMaxMs, decodeMs)
                if (sampleCount >= METRICS_INTERVAL) {
                    val report = "JPEG: $sampleCount Dekodierungen, Durchschnitt ${sampleTotalMs / sampleCount} ms, Maximum ${sampleMaxMs} ms"
                    Log.i(TAG, report)
                    ConnectionDiagnostics.appendDiagnosticEntry(report)
                    sampleCount = 0
                    sampleTotalMs = 0L
                    sampleMaxMs = 0L
                }
                if (decodeMs >= SLOW_DECODE_LOG_MS) {
                    slowDecodeCount++
                    ConnectionDiagnostics.appendDiagnosticEntry("JPEG-LANGSAM: ${decodeMs} ms; Größe=${frame.jpeg.size} Byte; Auflösung=${bitmap?.width ?: 0}x${bitmap?.height ?: 0}")
                }
                if (bitmap != null) {
                    if (bitmap.width != lastWidth || bitmap.height != lastHeight) {
                        lastWidth = bitmap.width
                        lastHeight = bitmap.height
                        ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Bildgröße: ${bitmap.width}x${bitmap.height}, JPEG=${frame.jpeg.size} Byte")
                    }
                    val publishStarted = android.os.SystemClock.elapsedRealtime()
                    publishLatestPreview(bitmap, frame)
                    val publishMs = android.os.SystemClock.elapsedRealtime() - publishStarted
                    if (publishMs >= SLOW_PUBLISH_LOG_MS) {
                        ConnectionDiagnostics.appendDiagnosticEntry("FRAME-ÜBERGABE LANGSAM: ${publishMs} ms")
                    }
                }
            }
        } catch (_: InterruptedException) {
        }
    }

    /** Immediately forwards each decoded frame to the UI and OpenGL rendering path. */
    private fun publishLatestPreview(bitmap: Bitmap, frame: PreviewImageFrame) {
        // Deliver on the decode worker. Posting every frame to the main Looper
        // made UI/scope work accumulate behind a queue and caused periodic stalls.
        if (running) {
            try {
                onFrame(bitmap, frame)
            } catch (t: Throwable) {
                // UI, OpenGL, or scope callbacks run on this worker. Exceptions are caught so a callback cannot terminate the process.
                Log.e(TAG, "Fehler bei der Übergabe eines LiveView-Bildes", t)
                ConnectionDiagnostics.appendDiagnosticEntry("FRAME-CALLBACK-FEHLER: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** Reports a preview-stream failure to the registered error handler. */
    private fun reportStreamError(t: Throwable) {
        mainHandler.post {
            try {
                onError(t)
            } catch (callbackError: Throwable) {
                Log.e(TAG, "Fehler im LiveView-Fehler-Callback", callbackError)
            }
        }
    }

    companion object {
        private const val TAG = "PreviewStreamWorker"

        // Retry DEVICE_BUSY responses promptly; an artificial 200 ms delay creates visible gaps after the PTP channel is already available.
        // A 40 ms wait limit keeps latency low without continuously polling the camera.
        private const val BACKOFF_MS = 40L

        private const val STOP_JOIN_MS = 2_500L

        // Extra decode buffers give the background AF worker time to snapshot a frame
        // without ever holding up the JPEG decode/LiveView publication thread.
        private const val POOL_SIZE = 8
        private const val HEADER_LOG_MAX = 150
        private const val HEADER_LOG_MIN_INTERVAL_MS = 300L
        private const val METRICS_INTERVAL = 30
        private const val FRAME_GAP_LOG_MS = 150L
        private const val SLOW_DECODE_LOG_MS = 80L
        private const val SLOW_PUBLISH_LOG_MS = 40L
    }
}

/**
 * Single-item mailbox for JPEG preview frames. It keeps only the newest undecoded image,
 * preventing a slow decoder from building up a backlog of stale frames.
 */
private class LatestFrameBuffer<T> {
    private val lock = java.lang.Object()
    private var value: T? = null
    private var closed = false

    /**
     * Replaces any pending frame with the newest one so the consumer always receives current imagery.
     */
    fun offerLatestFrame(item: T) {
        synchronized(lock) {
            if (closed) return
            value = item
            lock.notifyAll()
        }
    }

    /** Returns the newest pending frame, waiting only while the buffer remains open. */
    fun takeLatestFrame(): T? {
        synchronized(lock) {
            while (value == null && !closed) {
                lock.wait()
            }
            val result = value
            value = null
            return result
        }
    }

    /** Marks the latest-frame buffer as closed and wakes any waiting consumer. */
    fun sealBuffer() {
        synchronized(lock) {
            closed = true
            value = null
            lock.notifyAll()
        }
    }
}
