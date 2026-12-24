package com.rokicinemon.monitor.camera.protocol

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * Collects USB/PTP diagnostics without blocking the live preview path.
 * Entries are buffered in memory and written to disk by a dedicated background worker.
 */
object ConnectionDiagnostics {

    private const val HEAD_LIMIT = 160
    private const val MAX_ENTRIES = 600
    // Preserve property-scan output separately; continuous preview can otherwise fill the ring
    // buffer and evict the actual scan data.
    // 10,000 entries provide enough capacity for at least three complete scans.
    private const val MAX_PRESERVED_SCAN_ENTRIES = 10000
    private const val MAX_FILE_BYTES = 512 * 1024L
    private const val QUEUE_CAPACITY = 2000
    private const val FLUSH_INTERVAL_MS = 500L

    // The first HEAD_LIMIT entries (connection setup and preview mode) are always retained.
    private val head = ArrayList<String>()
    private val entries = ArrayDeque<String>()
    private val preservedScanEntries = ArrayList<String>()
    // Separate, quiet stream for the USB LIVE screen: only camera events and detected changes.
    private val liveEventEntries = ArrayDeque<String>()
    // Isolated angle-only measurement stream; never mixed with USB/event diagnostics.
    private val angleMeasurementEntries = ArrayList<String>()
    private var angleMeasurementCounter = 0
    private val shutterEventEntries = ArrayList<String>()
    @Volatile var shutterEventCaptureEnabled: Boolean = false
        private set
    private const val MAX_LIVE_EVENT_ENTRIES = 400
    private var dropped = 0
    // Counts entries that could not be queued for disk persistence because the writer queue was full.
    private var droppedFileEntries = 0
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val pending = LinkedBlockingQueue<String>(QUEUE_CAPACITY)

    @Volatile
    var detailedEventCaptureEnabled: Boolean = false
        private set

    @Volatile
    private var file: File? = null
    private var writer: Thread? = null

    @Synchronized
    /** Creates the diagnostic log file and starts the background writer. */
    fun initializeJournal(target: File) {
        try {
            target.parentFile?.mkdirs()
            if (target.exists() && target.length() > MAX_FILE_BYTES) {
                target.delete()
            }
            target.appendText("--- Diagnoseprotokoll gestartet ---\n")
        } catch (_: Throwable) {
            // Diagnostic logging is optional.
        }
        file = target
        if (writer?.isAlive != true) {
            writer = Thread({ writeQueuedEntries() }, "ptp-log-writer").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }
    }

    /** Enables or disables verbose event-poll diagnostics. Normal timeout polls are never logged. */
    fun setVerboseEventLogging(enabled: Boolean) {
        detailedEventCaptureEnabled = enabled
        appendLiveEventLine(if (enabled) "DETAILLIERTE EVENT-ROHDATEN: AN" else "DETAILLIERTE EVENT-ROHDATEN: AUS")
    }

    /** Records only actual packets received on the camera event endpoint; unknown IDs are retained. */
    fun recordProtocolEvent(container: ProtocolPacket, rawContainer: ByteArray) {
        val code = container.code
        val knownEvent = code == com.rokicinemon.monitor.camera.panasonic.PanasonicEventCode.DEVICE_PROP_CHANGED ||
            code == com.rokicinemon.monitor.camera.panasonic.PanasonicEventCode.OBJECT_ADDED
        val paramsList = container.readParameterList()
        val params = paramsList.joinToString(",") { "0x%08X".format(it) }
        val title = when (code) {
            com.rokicinemon.monitor.camera.panasonic.PanasonicEventCode.DEVICE_PROP_CHANGED -> {
                val property = paramsList.firstOrNull()
                "EINSTELLUNG GEÄNDERT" + (property?.let { " · Property 0x%04X".format(it and 0xFFFF) } ?: "")
            }
            com.rokicinemon.monitor.camera.panasonic.PanasonicEventCode.OBJECT_ADDED -> "NEUES OBJEKT"
            else -> "UNBEKANNTES KAMERA-EVENT"
        }
        val rawHex = rawContainer.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        val line = "%s  Event 0x%04X · tid=%d · Parameter=[%s]".format(title, code, container.transactionId, params)
        appendLiveEventLine(line)
        if (detailedEventCaptureEnabled) {
            val declaredLength = if (rawContainer.size >= ProtocolPacket.HEADER_SIZE) {
                java.nio.ByteBuffer.wrap(rawContainer, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            } else rawContainer.size
            appendLiveEventLine("  RAW: type=0x%04X length=%d bytes=%d data=%s".format(container.type, declaredLength, rawContainer.size, rawHex))
        }
        // Keep full raw events in the general export as well, but never log empty event polls.
        appendDiagnosticEntry("${if (knownEvent) "EVENT" else "EVENT-UNKNOWN"} 0x%04X tid=%d params=[%s]".format(code, container.transactionId, params))
        if (detailedEventCaptureEnabled) appendDiagnosticEntry("EVENT-RAW %s".format(rawHex))
    }

    /** Enables a narrowly filtered, read-only trace for Panasonic shutter property 0x02000030. */
    @Synchronized
    fun setShutterEventCaptureEnabled(enabled: Boolean) {
        shutterEventCaptureEnabled = enabled
        if (enabled) shutterEventEntries.clear()
        appendShutterEventLine(if (enabled) "SHUTTER-EVENT-DIAGNOSE START · nur 0x02000030 · READ ONLY" else "SHUTTER-EVENT-DIAGNOSE STOP")
    }

    @Synchronized
    fun appendShutterEventLine(message: String) {
        shutterEventEntries.add("${timeFormat.format(Date())}  $message")
        if (shutterEventEntries.size > 1200) shutterEventEntries.removeAt(0)
    }

    @Synchronized
    fun buildShutterEventReport(): String = buildString {
        append("LUMIX – SHUTTER-EVENT-DIAGNOSE\n")
        append("Ziel: PTP-Events mit Fokus auf Property 0x02000030 · ausschließlich Lesezugriffe · keine Kameraeinstellung geändert.\n\n")
        if (shutterEventEntries.isEmpty()) append("Keine PTP-Events am Event-Endpoint empfangen.\n")
        else shutterEventEntries.forEach { append(it).append("\n") }
    }

    /** Records one clean angle sample, isolated from the noisy USB journal. */
    @Synchronized
    fun appendAngleMeasurement(rawValue: Int?, error: String? = null) {
        angleMeasurementCounter++
        val valueText = rawValue?.let { "0x%08X (%d)".format(it, it) } ?: "NICHT LESBAR${error?.let { ": $it" } ?: ""}"
        angleMeasurementEntries.add("${timeFormat.format(Date())}  Messpunkt %02d  ANGLE-Rohwert: %s".format(angleMeasurementCounter, valueText))
    }

    @Synchronized
    fun buildAngleMeasurementReport(): String = buildString {
        append("LUMIX – WINKEL-MESSUNG\n")
        append("Nur Lesezugriff auf Property 0x02000031; keine Kameraeinstellung wird verändert.\n")
        append("Grad-Umrechnung ist noch nicht bestätigt.\n\n")
        if (angleMeasurementEntries.isEmpty()) append("Noch keine Messpunkte.\n")
        else angleMeasurementEntries.forEach { append(it).append("\n") }
    }

    /** Adds a concise entry to the dedicated USB LIVE event stream. */
    @Synchronized
    fun appendLiveEventLine(message: String) {
        val line = "${timeFormat.format(Date())}  $message"
        liveEventEntries.addLast(line)
        while (liveEventEntries.size > MAX_LIVE_EVENT_ENTRIES) liveEventEntries.removeFirst()
    }

    @Synchronized
    fun buildLiveEventReport(): String = if (liveEventEntries.isEmpty()) {
        "Warte auf Kamera-Events …\n\nNormale LiveView-Übertragungen und Event-Timeouts werden hier nicht angezeigt.\nÄndere jetzt eine Einstellung direkt an der Kamera."
    } else liveEventEntries.joinToString("\n", postfix = "\n")

    /** Clears the DEBUG journal in memory and on disk without changing diagnostic capture settings. */
    @Synchronized
    fun clearJournal() {
        head.clear()
        entries.clear()
        preservedScanEntries.clear()
        liveEventEntries.clear()
        // All diagnostic sub-logs belong to the same DEBUG session and must be cleared together.
        shutterEventEntries.clear()
        angleMeasurementEntries.clear()
        angleMeasurementCounter = 0
        dropped = 0
        droppedFileEntries = 0
        pending.clear()
        try {
            file?.writeText("--- Diagnoseprotokoll geleert ---\n")
        } catch (_: Throwable) {
            // Clearing the in-memory log must remain possible even if storage fails.
        }
    }

    /** Flushes queued entries and returns the complete persisted DEBUG journal for export. */
    @Synchronized
    fun buildExportReport(): String {
        val target = file
        if (target != null) {
            val batch = ArrayList<String>(pending.size)
            pending.drainTo(batch)
            if (batch.isNotEmpty()) {
                try {
                    val text = batch.joinToString(separator = "\n", postfix = "\n")
                    target.appendText(text)
                } catch (_: Throwable) {
                    // Include the drained entries in this export even if the journal file is unavailable.
                    val existing = try { target.readText() } catch (_: Throwable) { "" }
                    return withPreservedEntries(appendFileQueueLossNotice(existing + batch.joinToString(separator = "\n", postfix = "\n")))
                }
            }
            val report = try { target.readText() } catch (_: Throwable) { buildRealtimeReport() }
            return withPreservedEntries(appendFileQueueLossNotice(report))
        }
        return buildRealtimeReport()
    }

    /**
     * The journal file is wiped once it exceeds MAX_FILE_BYTES (about one minute of LiveView
     * traffic), which also removes important entries such as REC-TIME. The preserved entries
     * stay in memory, so every export starts with them and then appends the file contents.
     */
    private fun withPreservedEntries(report: String): String {
        if (preservedScanEntries.isEmpty()) return report
        val sb = StringBuilder()
        sb.append("=== DAUERHAFT GEHALTENE EINTRÄGE (REC-TIME, REC-STATUS, PANASONIC-9107, Scans) ===\n")
        preservedScanEntries.forEach { sb.append(it).append('\n') }
        sb.append("=== VOLLPROTOKOLL (Datei, kann gekürzt sein) ===\n")
        sb.append(report)
        return sb.toString()
    }

    /** Returns the current in-memory diagnostic journal for the live DEBUG viewer. */
    @Synchronized
    fun buildRealtimeReport(): String = buildString {
        append("ROKI CINEMON – LIVE DEBUG\n")
        append("Letzte Diagnoseeinträge · automatisch aktualisiert\n\n")
        val all = LinkedHashSet<String>()
        all.addAll(head)
        all.addAll(entries)
        // Preserve important scan and shutter-UI entries even if the normal ring buffer rolls over.
        all.addAll(preservedScanEntries)
        if (all.isEmpty()) append("Noch keine Diagnoseeinträge vorhanden.\n")
        else all.forEach { append(it).append('\n') }
        if (dropped > 0) append("\n[Hinweis: $dropped ältere Einträge aus dem Live-Puffer verdrängt]\n")
        if (droppedFileEntries > 0) append("\n[WARNUNG: $droppedFileEntries Logeinträge konnten wegen voller Schreibwarteschlange nicht in die Datei übernommen werden]\n")
    }

    /** Adds a diagnostic entry to the in-memory journal and non-blocking write queue. */
    fun appendDiagnosticEntry(message: String) {
        val line: String
        synchronized(this) {
            line = "${timeFormat.format(Date())}  $message"
            // Keep scan start, individual property descriptors, and scan end entries independent
            // vom normalen Ringpuffer behalten. So bleiben auch mehrere Scans erhalten.
            if (message.startsWith("=== PROP-SCAN") ||
                message.startsWith("PROP 0x") ||
                message.startsWith("PROP-SCAN") ||
                message.startsWith("=== VIDEO-PTP-SCAN") ||
                message.startsWith("VIDEO-PTP PROP") ||
                message.startsWith("=== SHUTTER-MODE-DIAGNOSE") ||
                message.startsWith("SHUTTER-MODE ") ||
                message.startsWith("=== PROP-READ A/B") ||
                message.startsWith("PROP-READ ") ||
                message.startsWith("SHUTTER-UI ") ||
                message.startsWith("SHUTTER-CONTROLLER ") ||
                message.startsWith("PROP-DIAG SET") ||
                message.startsWith("PROP-DIAG SET-RESULT") ||
                message.startsWith("SHUTTER-READBACK") ||
                message.startsWith("REC-TIME ") ||
                message.startsWith("PANASONIC-9107") ||
                message.startsWith("REC-STATUS:")
            ) {
                if (preservedScanEntries.size < MAX_PRESERVED_SCAN_ENTRIES) {
                    preservedScanEntries.add(line)
                }
            }
            if (head.size < HEAD_LIMIT) {
                head.add(line)
            } else {
                entries.addLast(line)
                while (entries.size > MAX_ENTRIES) {
                    entries.removeFirst()
                    dropped++
                }
            }
            // Never block the caller; account for entries that cannot be queued for disk persistence.
            if (file != null && !pending.offer(line)) droppedFileEntries++
        }
    }

    @Synchronized
    private fun appendFileQueueLossNotice(report: String): String {
        val notice = "[WARNUNG: $droppedFileEntries Logeinträge konnten wegen voller Schreibwarteschlange nicht in die Datei übernommen werden]"
        return if (droppedFileEntries > 0 && !report.contains(notice)) "$report\n$notice\n" else report
    }

    /** Writes queued diagnostic entries to disk in batches without blocking camera transfers. */
    private fun writeQueuedEntries() {
        val batch = ArrayList<String>(256)
        try {
            while (true) {
                Thread.sleep(FLUSH_INTERVAL_MS)
                batch.clear()
                synchronized(this) {
                    pending.drainTo(batch)
                    val target = file
                    if (batch.isNotEmpty() && target != null) {
                        try {
                            if (target.length() > MAX_FILE_BYTES) {
                                target.writeText("--- Protokoll gekürzt ---\n")
                            }
                            val text = batch.joinToString(separator = "\n", postfix = "\n")
                            target.appendText(text)
                        } catch (_: Throwable) {
                            // File errors must never interfere with live operation.
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
            // The worker thread has stopped.
        }
    }




}
