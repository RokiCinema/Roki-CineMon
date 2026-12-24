package com.rokicinemon.monitor.camera.protocol

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.util.Log

/** Represents a PTP response code and its parameters. */
class ProtocolReply(
    val resCode: Int,
    val parameters: IntArray = IntArray(0),
) {
    val isOk: Boolean get() = resCode == ProtocolResultCode.OK
}

/** Represents a PTP response together with its returned data payload. */
class ProtocolDataReply(
    val resCode: Int,
    val parameters: IntArray,
    val data: ByteArray,
)

/** Serializes PTP command, data, and response transfers over the USB endpoints. */
class UsbPtpChannel(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val endpointIn: UsbEndpoint,
    private val endpointOut: UsbEndpoint,
    private val endpointEvent: UsbEndpoint?,
) {
    /**
     * Shared priority queue for USB/PTP transactions. A request owns the channel from its command
     * through any data phase and final response. Priority aging prevents background requests from starving.
     */
    private val requestQueue = PtpTransactionQueue()
    private var transactionCounter = 0

    @Volatile
    private var closed = false

    /** Set when a PTP transaction loses synchronization with the USB endpoint. */
    @Volatile
    private var unusable = false

    private val eventBuffer = ByteArray(maxOf(endpointEvent?.maxPacketSize ?: 0, 1024))

    private var eventThread: Thread? = null

    private var verboseTransactions = true

    private var liveviewFrames = 0
    private var liveviewBusyResponses = 0

    var eventListener: ((ProtocolPacket) -> Unit)? = null

    val isOpen: Boolean get() = !closed

    /** Initializes the USB endpoints and prepares the PTP transport for transactions. */
    fun initializeUsbChannel() {
        logUsbDeviceDetails()

        if (MINIMAL_SETUP) {
            ConnectionDiagnostics.appendDiagnosticEntry("USB-SETUP: MINIMAL_SETUP aktiv; kein USB-Device-Reset wird ausgeführt")
            if (endpointEvent == null) {
                ConnectionDiagnostics.appendDiagnosticEntry("Kein Event-Endpoint vorhanden")
            } else if (EVENT_READER_ENABLED) {
                startCameraEventMonitor()
            } else {
                ConnectionDiagnostics.appendDiagnosticEntry("Separater Event-Reader deaktiviert; Event-Polling erfolgt synchron zwischen LiveView-Bildern")
            }
            waitForUsbStability(SETTLE_AFTER_OPEN_MS, "USB-Verbindungsaufbau")
            return
        }

        //
        val resetResult = connection.controlTransfer(
            REQUEST_TYPE_CLASS_INTERFACE,
            DEVICE_RESET_REQUEST,
            0,
            usbInterface.id,
            null,
            0,
            CONTROL_TIMEOUT_MS,
        )
        ConnectionDiagnostics.appendDiagnosticEntry("Device Reset Request (0x66) -> $resetResult")

        clearUsbEndpointHalt(endpointOut.address, "OUT")
        clearUsbEndpointHalt(endpointIn.address, "IN")

        if (endpointEvent == null) {
            ConnectionDiagnostics.appendDiagnosticEntry("USB-EVENT: kein Interrupt-IN-Event-Endpoint vorhanden")
        } else if (EVENT_READER_ENABLED) {
            startCameraEventMonitor()
        } else {
            ConnectionDiagnostics.appendDiagnosticEntry("USB-EVENT: separater Event-Reader deaktiviert; Events werden synchron abgefragt")
        }

        waitForUsbStability(SETTLE_AFTER_OPEN_MS, "USB-Verbindungsaufbau")
    }

    /** Clears a stalled USB endpoint before the next permitted transfer. */
    private fun clearUsbEndpointHalt(endpointAddress: Int, label: String) {
        val result = connection.controlTransfer(
            REQUEST_TYPE_STANDARD_ENDPOINT,
            CLEAR_FEATURE,
            FEATURE_ENDPOINT_HALT,
            endpointAddress,
            null,
            0,
            CONTROL_TIMEOUT_MS,
        )
        ConnectionDiagnostics.appendDiagnosticEntry("clearUsbEndpointHalt($label 0x%02X) -> %d".format(endpointAddress, result))
    }

    /** Waits for the requested settling interval after a USB state change. */
    private fun waitForUsbStability(millis: Long, what: String) {
        ConnectionDiagnostics.appendDiagnosticEntry(
            "USB-STABILITÄT: Warte %d ms nach %s".format(millis, what),
        )
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Records the USB device, interface, and endpoint details used by the PTP transport. */
    private fun logUsbDeviceDetails() {
        ConnectionDiagnostics.appendDiagnosticEntry(
            "USB-GERÄT: VID=0x%04X PID=0x%04X Produkt=%s Interfaces=%d".format(
                device.vendorId, device.productId, device.productName ?: "unbekannt", device.interfaceCount,
            ),
        )
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            ConnectionDiagnostics.appendDiagnosticEntry(
                "USB-INTERFACE[%d]: id=%d Klasse=0x%02X Subklasse=0x%02X Protokoll=0x%02X Endpunkte=%d".format(
                    i, iface.id, iface.interfaceClass, iface.interfaceSubclass,
                    iface.interfaceProtocol, iface.endpointCount,
                ),
            )
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "USB-ENDPOINT: Interface=%d Adresse=0x%02X Typ=%d Richtung=%s MaxPacket=%d".format(
                        i, ep.address, ep.type,
                        if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) "IN" else "OUT",
                        ep.maxPacketSize,
                    ),
                )
            }
        }
        ConnectionDiagnostics.appendDiagnosticEntry(
            "USB-PTP-ENDPOINTS: Bulk-IN=0x%02X Bulk-OUT=0x%02X Event-IN=%s".format(
                endpointIn.address, endpointOut.address,
                endpointEvent?.let { "0x%02X".format(it.address) } ?: "nicht vorhanden",
            ),
        )
    }

    /** Starts the camera event monitor when the USB interface exposes an event endpoint. */
    private fun startCameraEventMonitor() {
        val endpoint = endpointEvent ?: return

        eventThread = Thread({
            try {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-EVENT: separater Kamera-Event-Reader gestartet (Endpoint=0x%02X)".format(endpoint.address))
                while (!closed) {
                    val read = try {
                        connection.bulkTransfer(endpoint, eventBuffer, eventBuffer.size, EVENT_TIMEOUT_MS)
                    } catch (t: Throwable) {
                        if (!closed) ConnectionDiagnostics.appendDiagnosticEntry("USB-EVENT: Lesen am Event-Endpoint fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
                        break
                    }
                    if (read < ProtocolPacket.HEADER_SIZE) {
                        if (read < 0) {
                            try {
                                Thread.sleep(EVENT_POLL_PAUSE_MS)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        continue
                    }
                    try {
                        val header = ProtocolPacket.decodeProtocolHeader(eventBuffer)
                        val payloadLength = (header.length - ProtocolPacket.HEADER_SIZE)
                            .coerceIn(0, eventBuffer.size - ProtocolPacket.HEADER_SIZE)
                        val payload = eventBuffer.copyOfRange(
                            ProtocolPacket.HEADER_SIZE,
                            ProtocolPacket.HEADER_SIZE + payloadLength,
                        )
                        val container = ProtocolPacket(
                            header.type, header.code, header.transactionId, payload,
                        )
                        ConnectionDiagnostics.recordProtocolEvent(container, eventBuffer.copyOfRange(0, read))
                        eventListener?.invoke(container)
                    } catch (t: Throwable) {
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "USB-EVENT: ungültiger Event-Container: ${t.javaClass.simpleName}: ${t.message}",
                        )
                    }
                }
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "USB-EVENT: Event-Reader abgebrochen: ${t.javaClass.simpleName}: ${t.message}",
                )
            }
            ConnectionDiagnostics.appendDiagnosticEntry("USB-EVENT: separater Event-Reader beendet")
        }, "lumix-ptp-events").apply { isDaemon = true }
        eventThread?.start()
    }

    /**
     * Reads at most one event with a short timeout while the transaction lock is held.
     * This prevents the interrupt endpoint from blocking command transfers on the shared USB connection.
     */
    /** Reads a bounded batch of queued camera events between PTP command transfers to prevent event backlog. */
    private fun pollCameraEvents() {
        for (i in 0 until EVENT_POLL_MAX_PER_CYCLE) {
            if (!readSingleCameraEvent()) return
        }
    }

    /** Reads one event from the interrupt endpoint and reports whether a complete event was received. */
    private fun readSingleCameraEvent(): Boolean {
        val endpoint = endpointEvent ?: return false
        val read = try {
            connection.bulkTransfer(endpoint, eventBuffer, eventBuffer.size, EVENT_POLL_TIMEOUT_MS)
        } catch (t: Throwable) {
            if (ConnectionDiagnostics.detailedEventCaptureEnabled) {
                ConnectionDiagnostics.appendDiagnosticEntry("EVENT-POLL exception=${t.javaClass.simpleName}")
            }
            return false
        }
        // Empty/timeout polls are expected during normal operation; do not flood the log.
        if (read < ProtocolPacket.HEADER_SIZE) return false
        try {
            val header = ProtocolPacket.decodeProtocolHeader(eventBuffer)
            val payloadLength = (header.length - ProtocolPacket.HEADER_SIZE)
                .coerceIn(0, minOf(read, eventBuffer.size) - ProtocolPacket.HEADER_SIZE)
            val payload = eventBuffer.copyOfRange(
                ProtocolPacket.HEADER_SIZE,
                ProtocolPacket.HEADER_SIZE + payloadLength,
            )
                val container = ProtocolPacket(header.type, header.code, header.transactionId, payload)
            val rawEvent = eventBuffer.copyOfRange(0, read)
            ConnectionDiagnostics.recordProtocolEvent(container, rawEvent)
            if (ConnectionDiagnostics.shutterEventCaptureEnabled) {
                val eventParams = container.readParameterList()
                val isShutterPropertyEvent = eventParams.any { it == 0x02000030 }
                // Keep the capture read-only, but retain every received PTP event while the
                // diagnostic is active. Otherwise an event for another property is silently
                // discarded and an empty report cannot distinguish "no event" from "other event".
                ConnectionDiagnostics.appendShutterEventLine(
                    "EVENT code=0x%04X tid=%d target=%s params=[%s] raw=%s".format(
                        container.code, container.transactionId,
                        if (isShutterPropertyEvent) "0x02000030" else "NICHT-0x02000030",
                        eventParams.joinToString(",") { "0x%08X".format(it) },
                        rawEvent.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
                    ),
                )
            }
            eventListener?.invoke(container)
        } catch (t: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry("EVENT-Parsefehler: ${t.javaClass.simpleName}")
        }
        return true
    }

    /** Stops event polling and closes the PTP transport resources. */
    fun shutdownPtpChannel() {
        if (closed) return
        closed = true

        val thread = eventThread
        try {
            thread?.interrupt()
        } catch (_: Throwable) {
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(EVENT_THREAD_JOIN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Throwable) {
        }
        connection.close()
    }

    /** Executes one PTP command while preserving transaction ordering on the USB channel. */
    fun executePtpCommand(
        opcode: Int,
        parameters: IntArray = IntArray(0),
        expected: IntArray = intArrayOf(ProtocolResultCode.OK),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readAttempts: Int = BULK_IN_READ_ATTEMPTS,
    ): ProtocolReply {
        val lease = requestQueue.acquireTransactionSlot(getTransactionPriority(opcode), opcode)
        try {
            ensureChannelReady(opcode)
            verboseTransactions = opcode != LIVEVIEW_IMAGE_OPCODE
            var attempt = 0
            while (true) {
                attempt++
                val tid = createTransactionId()
                if (opcode != LIVEVIEW_IMAGE_OPCODE) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "PTP-BEGIN opcode=0x%04X tid=%d params=%s phase=COMMAND_OUT".format(
                            opcode, tid, parameters.joinToString(",") { "0x%08X".format(it) },
                        ),
                    )
                }
                writeCommandContainer(opcode, tid, parameters, timeoutMs)
                ConnectionDiagnostics.appendDiagnosticEntry("PTP-PHASE opcode=0x%04X tid=%d COMMAND_OUT=OK phase=RESPONSE_IN".format(opcode, tid))
                val container = awaitBulkInTransfer(tid, COMMAND_MAX_BYTES, timeoutMs, readAttempts, opcode)

                if (container.type != ProtocolPacketType.RESPONSE) {
                    throw ProtocolFailure(
                        "PTP-Antworttyp unerwartet: erwartet RESPONSE, empfangen type=0x%04X code=0x%04X tid=%d".format(
                            container.type, container.code, container.transactionId,
                        ),
                    )
                }
                if (retryWhenCameraBusy(container.code, expected, attempt, opcode)) continue

                return ProtocolReply(container.code, container.readParameterList())
            }
        } finally {
            lease.close()
        }
    }

    /** Sends a PTP data payload through the active USB bulk endpoint. */
    fun sendPtpPayload(
        opcode: Int,
        parameters: IntArray,
        payload: ByteArray,
        expected: IntArray = intArrayOf(ProtocolResultCode.OK),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readAttempts: Int = BULK_IN_READ_ATTEMPTS,
    ): ProtocolReply {
        val lease = requestQueue.acquireTransactionSlot(getTransactionPriority(opcode), opcode)
        try {
            ensureChannelReady(opcode)
            verboseTransactions = opcode != LIVEVIEW_IMAGE_OPCODE
            var attempt = 0
            while (true) {
                attempt++
                val tid = createTransactionId()
                if (opcode != LIVEVIEW_IMAGE_OPCODE) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "PTP-BEGIN opcode=0x%04X tid=%d params=%s phase=COMMAND_OUT".format(
                            opcode, tid, parameters.joinToString(",") { "0x%08X".format(it) },
                        ),
                    )
                }
                writeCommandContainer(opcode, tid, parameters, timeoutMs)
                ConnectionDiagnostics.appendDiagnosticEntry("PTP-PHASE opcode=0x%04X tid=%d COMMAND_OUT=OK phase=DATA_OUT".format(opcode, tid))
                writeDataContainer(opcode, tid, payload, timeoutMs)
                ConnectionDiagnostics.appendDiagnosticEntry("PTP-PHASE opcode=0x%04X tid=%d DATA_OUT=OK phase=RESPONSE_IN".format(opcode, tid))
                val container = awaitBulkInTransfer(tid, COMMAND_MAX_BYTES, timeoutMs, readAttempts, opcode)

                if (container.type != ProtocolPacketType.RESPONSE) {
                    throw ProtocolFailure("PTP-Datentransaktion erhielt keinen RESPONSE-Container (type=0x%04X code=0x%04X tid=%d)".format(container.type, container.code, container.transactionId))
                }
                if (retryWhenCameraBusy(container.code, expected, attempt, opcode)) continue

                return ProtocolReply(container.code, container.readParameterList())
            }
        } finally {
            lease.close()
        }
    }

    /** Receives a PTP data payload from the active USB bulk endpoint. */
    fun receivePtpPayload(
        opcode: Int,
        parameters: IntArray = IntArray(0),
        expected: IntArray = intArrayOf(ProtocolResultCode.OK),
        maxBytes: Int = DEFAULT_MAX_DATA_BYTES,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readAttempts: Int = BULK_IN_READ_ATTEMPTS,
    ): ProtocolDataReply {
        val lease = requestQueue.acquireTransactionSlot(getTransactionPriority(opcode), opcode)
        try {
            ensureChannelReady(opcode)
            val quietRecordingStatusPoll =
                opcode == 0x9414 && parameters.firstOrNull() == 0x12000013
            verboseTransactions = opcode != LIVEVIEW_IMAGE_OPCODE && !quietRecordingStatusPoll
            var attempt = 0
            while (true) {
                attempt++
                val tid = createTransactionId()
                val transactionStartedNs = System.nanoTime()

                // Phase 1: PTP command over USB OUT.
                if (opcode != LIVEVIEW_IMAGE_OPCODE && !quietRecordingStatusPoll) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "PTP-BEGIN opcode=0x%04X tid=%d params=%s phase=COMMAND_OUT".format(
                            opcode, tid, parameters.joinToString(",") { "0x%08X".format(it) },
                        ),
                    )
                }
                writeCommandContainer(opcode, tid, parameters, timeoutMs)
                val commandWrittenNs = System.nanoTime()
                if (!quietRecordingStatusPoll) {
                    ConnectionDiagnostics.appendDiagnosticEntry("PTP-PHASE opcode=0x%04X tid=%d COMMAND_OUT=OK phase=DATA_IN".format(opcode, tid))
                }

                // Phase 2: first USB IN container (usually the JPEG data container).
                val first = awaitBulkInTransfer(tid, maxBytes, timeoutMs, readAttempts, opcode)
                val dataReceivedNs = System.nanoTime()
                if (!quietRecordingStatusPoll) {
                    ConnectionDiagnostics.appendDiagnosticEntry("PTP-PHASE opcode=0x%04X tid=%d DATA_IN=OK container=%s code=0x%04X bytes=%d".format(opcode, tid, first.type, first.code, first.payload.size))
                }
                val outMs = (commandWrittenNs - transactionStartedNs) / 1_000_000L
                val dataInMs = (dataReceivedNs - commandWrittenNs) / 1_000_000L

                if (first.type == ProtocolPacketType.RESPONSE) {
                    val totalMs = (dataReceivedNs - transactionStartedNs) / 1_000_000L
                    if (opcode == LIVEVIEW_IMAGE_OPCODE) {
                        if (first.code == ProtocolResultCode.DEVICE_BUSY) {
                            liveviewBusyResponses++
                            if (liveviewBusyResponses == 1 || liveviewBusyResponses % 25 == 0) {
                                ConnectionDiagnostics.appendDiagnosticEntry("KAMERA NOCH BESCHÄFTIGT: ${liveviewBusyResponses} leere LiveView-Antworten")
                            }
                        }
                        if (totalMs >= SLOW_LIVEVIEW_TRANSACTION_MS || dataInMs >= SLOW_PTP_PHASE_MS) {
                            ConnectionDiagnostics.appendDiagnosticEntry("PTP-LANGSAM tid=$tid Antwort-ohne-Daten: OUT=${outMs}ms DATA-IN=${dataInMs}ms GESAMT=${totalMs}ms Code=0x%04X".format(first.code))
                        }
                    }
                    if (retryWhenCameraBusy(first.code, expected, attempt, opcode)) continue
                    return ProtocolDataReply(first.code, first.readParameterList(), ByteArray(0))
                }

                if (first.type != ProtocolPacketType.DATA) {
                    throw ProtocolFailure("Unerwarteter PTP-Container statt Daten")
                }

                // Phase 3: PTP response after the complete data payload.
                // Reference behavior: PTP responses are small containers (header plus up to five parameters).
// Read them using a 32-byte buffer and a single read attempt; the USB call itself
// still waits for the actual camera response and does not skip it.
// An empty USB read (Android occasionally returns 0 instead of -1) is
                // not sufficient evidence that the camera failed to send a PTP response.
                // RESPONSE_IN bekommt deshalb dieselben begrenzten Wiederholungen
                val second = awaitBulkInTransfer(tid, COMMAND_MAX_BYTES, timeoutMs, RESPONSE_IN_READ_ATTEMPTS, opcode)
                val responseReceivedNs = System.nanoTime()
                val responseMs = (responseReceivedNs - dataReceivedNs) / 1_000_000L
                val totalMs = (responseReceivedNs - transactionStartedNs) / 1_000_000L
                if (second.type != ProtocolPacketType.RESPONSE) {
                    ConnectionDiagnostics.appendDiagnosticEntry("PTP-FAIL opcode=0x%04X tid=%d phase=RESPONSE_IN container=%s code=0x%04X".format(opcode, tid, second.type, second.code))
                    throw ProtocolFailure("PTP opcode=0x%04X tid=%d: unerwarteter Container statt RESPONSE".format(opcode, tid))
                }
                if (!quietRecordingStatusPoll) {
                    ConnectionDiagnostics.appendDiagnosticEntry("PTP-PHASE opcode=0x%04X tid=%d RESPONSE_IN=OK code=0x%04X".format(opcode, tid, second.code))
                }

                if (opcode == LIVEVIEW_IMAGE_OPCODE) {
                    liveviewFrames++
                    if (liveviewFrames % 30 == 0) {
                        ConnectionDiagnostics.appendDiagnosticEntry("PTP-Phasen (Bild ${liveviewFrames}): OUT=${outMs}ms, DATA-IN=${dataInMs}ms, RESPONSE=${responseMs}ms, GESAMT=${totalMs}ms, JPEG=${first.payload.size}B")
                    }
                    // Log every unusually slow preview request instead of sampling only every thirtieth frame.
                    if (totalMs >= SLOW_LIVEVIEW_TRANSACTION_MS ||
                        outMs >= SLOW_PTP_PHASE_MS ||
                        dataInMs >= SLOW_PTP_PHASE_MS ||
                        responseMs >= SLOW_PTP_PHASE_MS
                    ) {
                        ConnectionDiagnostics.appendDiagnosticEntry("PTP-LANGSAM Bild=${liveviewFrames} tid=$tid OUT=${outMs}ms DATA-IN=${dataInMs}ms RESPONSE=${responseMs}ms GESAMT=${totalMs}ms JPEG=${first.payload.size}B Code=0x%04X".format(second.code))
                    }
                    if (liveviewFrames == 1) {
                        ConnectionDiagnostics.appendDiagnosticEntry("Erstes vollständiges USB-/PTP-LiveView-Bild empfangen")
                    } else if (liveviewFrames % 100 == 0) {
                        ConnectionDiagnostics.appendDiagnosticEntry("PTP-BILDER: ${liveviewFrames} vollständige LiveView-Bilder empfangen")
                        if (liveviewBusyResponses > 0) {
                            ConnectionDiagnostics.appendDiagnosticEntry("PTP-BUSY-ZWISCHENSTAND: ${liveviewBusyResponses} leere Antworten seit Verbindungsstart")
                        }
                    }
                }
                if (opcode == LIVEVIEW_IMAGE_OPCODE &&
                    !EVENT_READER_ENABLED &&
                    endpointEvent != null &&
                    liveviewFrames % EVENT_POLL_EVERY_FRAMES == 0
                ) {
                    pollCameraEvents()
                }
                if (retryWhenCameraBusy(second.code, expected, attempt, opcode)) continue
                return ProtocolDataReply(second.code, second.readParameterList(), first.payload)
            }
        } finally {
            lease.close()
        }
    }

    /** Retries a PTP request when the camera reports a temporary busy response. */
    private fun retryWhenCameraBusy(
        resCode: Int,
        expected: IntArray,
        attempt: Int,
        opcode: Int,
    ): Boolean {
        if (resCode != ProtocolResultCode.DEVICE_BUSY) return false
        if (expected.contains(ProtocolResultCode.DEVICE_BUSY)) return false
        if (attempt >= TRY_COUNT) {
            throw ProtocolFailure(
                "Kamera bleibt BUSY: PTP-Opcode=0x%04X nach %d Versuchen weiterhin DEVICE_BUSY".format(opcode, attempt),
            )
        }
        Thread.sleep(TRY_INTERVAL_MS)
        return true
    }

    /** Returns the scheduling priority for the supplied PTP request. */
    private fun getTransactionPriority(opcode: Int): Int = when (opcode) {
        // Preview requests and user-triggered actions share a priority; the older request wins.
        LIVEVIEW_IMAGE_OPCODE, 0x9404, 0x9405, 0x9108, 0x9402, 0x9403, 0x9414, 0x9415, 0x9416, 0x1015 -> 0
        0x9412 -> 1 // LiveView starten/stoppen
        0x1001 -> 3 // Hintergrundabfrage
        else -> 2 // übrige PTP-Operationen
    }

    /** Schedules exclusive PTP transactions according to request priority and age. */
    private class PtpTransactionQueue {
        /** Represents a transaction waiting for access to the USB PTP channel. */
        private data class PendingTransaction(val priority: Int, val sequence: Long, val enqueuedNs: Long, val opcode: Int)
        private val monitor = java.lang.Object()
        private val waiters = mutableListOf<PendingTransaction>()
        private var sequence = 0L
        private var active = false

        /** Acquires exclusive access for one complete PTP transaction. */
        fun acquireTransactionSlot(priority: Int, opcode: Int): AutoCloseable {
            val waiter: PendingTransaction
            synchronized(monitor) {
                waiter = PendingTransaction(priority, sequence++, System.nanoTime(), opcode)
                waiters.add(waiter)
                while (active || selectNextTransaction() !== waiter) {
                    try {
                        monitor.wait()
                    } catch (e: InterruptedException) {
                        waiters.remove(waiter)
                        monitor.notifyAll()
                        Thread.currentThread().interrupt()
                        throw ProtocolFailure("PTP-Auftrag in Warteschlange unterbrochen", e)
                    }
                }
                waiters.remove(waiter)
                active = true
            }
            val waitedMs = (System.nanoTime() - waiter.enqueuedNs) / 1_000_000L
            if (waitedMs >= 40L) {
                ConnectionDiagnostics.appendDiagnosticEntry("PTP-QUEUE: Opcode=0x%04X Priorität=%d Wartezeit=%dms".format(opcode, priority, waitedMs))
            }
            return AutoCloseable {
                synchronized(monitor) {
                    active = false
                    monitor.notifyAll()
                }
            }
        }

        // Priority aging improves a waiting request by one level for every 2.5 seconds.
        /** Selects the next queued transaction while applying priority aging. */
        private fun selectNextTransaction(): PendingTransaction? {
            val now = System.nanoTime()
            return waiters.minWithOrNull(compareBy<PendingTransaction> {
                it.priority - (((now - it.enqueuedNs) / 2_500_000_000L).toInt())
            }.thenBy { it.sequence })
        }
    }

    /** Allocates the next PTP transaction identifier while preserving the transport sequence. */
    private fun createTransactionId(): Int {
        transactionCounter += 1
        if (transactionCounter.toLong() > 0xFFFFFFFEL) {
            transactionCounter = 1
        }
        return transactionCounter
    }

    /** Writes the complete supplied buffer, handling short USB transfers. */
    private fun writeUsbBuffer(data: ByteArray, timeoutMs: Int, opcode: Int, tid: Int, phase: String) {
        ensureChannelReady(opcode)
        try {
            writeUsbChunk(data, timeoutMs, opcode, tid, phase)
        } catch (first: ProtocolFailure) {
            ConnectionDiagnostics.appendDiagnosticEntry("USB-OUT-RETRY opcode=0x%04X tid=%d phase=%s detail=%s".format(opcode, tid, phase, first.message))
            clearUsbEndpointHalt(endpointOut.address, "OUT")
            try {
                writeUsbChunk(data, timeoutMs, opcode, tid, phase + "_RETRY")
            } catch (second: Throwable) {
                unusable = true
                ConnectionDiagnostics.appendDiagnosticEntry("USB-RECOVERY: OUT-Fehler; USB/PTP-Verbindung wird verworfen")
                throw second
            }
        }
    }

    /** Checks that the USB PTP channel is still synchronized and usable. */
    private fun ensureChannelReady(opcode: Int) {
        if (closed || unusable) {
            throw ProtocolFailure("USB/PTP-Verbindung nicht mehr verwendbar (opcode=0x%04X)".format(opcode))
        }
    }

    /** Writes one bounded chunk to the USB endpoint. */
    private fun writeUsbChunk(data: ByteArray, timeoutMs: Int, opcode: Int, tid: Int, phase: String) {
        var offset = 0
        while (offset < data.size) {
            val requested = data.size - offset
            val startedNs = System.nanoTime()
            val written = connection.bulkTransfer(
                endpointOut, data, offset, requested, timeoutMs,
            )
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            if (written <= 0 || elapsedMs >= SLOW_USB_READ_MS) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-OUT opcode=0x%04X tid=%d phase=%s result=%d elapsed=%dms offset=%d total=%d requested=%d endpoint=0x%02X".format(opcode, tid, phase, written, elapsedMs, offset, data.size, requested, endpointOut.address))
            }
            if (written <= 0) {
                throw ProtocolFailure("USB-OUT fehlgeschlagen phase=%s offset=%d/%d result=%d".format(phase, offset, data.size, written))
            }
            offset += written
        }
        if (verboseTransactions) ConnectionDiagnostics.appendDiagnosticEntry("USB-OUT: vollständiger Transfer phase=%s opcode=0x%04X tid=%d bytes=%d".format(phase, opcode, tid, data.size))
    }

    /** Builds and sends the PTP command container for the active transaction. */
    private fun writeCommandContainer(opcode: Int, tid: Int, parameters: IntArray, timeoutMs: Int) {
        if (verboseTransactions) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "PTP-COMMAND-OUT: opcode=0x%04X tid=%d parameterCount=%d params=%s".format(
                    opcode, tid, parameters.size, parameters.joinToString(",") { "0x%08X".format(it) },
                ),
            )
        }
        writeUsbBuffer(ProtocolPacket.createCommandPacket(opcode, tid, parameters), timeoutMs, opcode, tid, "COMMAND_OUT")
    }

    /** Builds and sends the PTP data container for the active transaction. */
    private fun writeDataContainer(opcode: Int, tid: Int, payload: ByteArray, timeoutMs: Int) {
        ConnectionDiagnostics.appendDiagnosticEntry("PTP-DATA-OUT: opcode=0x%04X tid=%d payloadBytes=%d".format(opcode, tid, payload.size))
        writeUsbBuffer(ProtocolPacket.createDataPacket(opcode, tid, payload), timeoutMs, opcode, tid, "DATA_OUT")
    }

    /** Waits for data on the USB bulk-IN endpoint using the configured timeout. */
    private fun awaitBulkInTransfer(
        expectedTid: Int,
        maxBytes: Int,
        timeoutMs: Int,
        attempts: Int,
        opcode: Int,
    ): ProtocolPacket {
        var mismatches = 0
        while (true) {
            val container = try {
                readProtocolContainer(maxBytes, timeoutMs, attempts, opcode, expectedTid)
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("PTP-FAIL opcode=0x%04X tid=%d phase=DATA_IN/RESPONSE_IN error=%s: %s".format(opcode, expectedTid, t.javaClass.simpleName, t.message))
                // A timed-out IN phase leaves the PTP transaction boundary unknown.
                // Do not send another command on this session: clear both bulk endpoint
                // halts for diagnostics, then let the owner close/reopen the whole USB
                // connection and create a fresh PTP session.
                if (t is ProtocolTimeoutFailure || t.message?.contains("USB-IN") == true) {
                    // From this point, the camera may still be in DATA_IN,
                    // RESPONSE_IN, or the next transaction.
                    // Do not allow further PTP commands on this connection.
                    unusable = true
                    ConnectionDiagnostics.appendDiagnosticEntry("USB-RECOVERY: IN-Timeout; Verbindung als defekt markiert")
                    clearUsbEndpointHalt(endpointIn.address, "IN")
                    clearUsbEndpointHalt(endpointOut.address, "OUT")
                }
                throw t
            }

            if (container.transactionId == expectedTid) {
                if (verboseTransactions) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "PTP-CONTAINER-IN: type=0x%04X code=0x%04X tid=%d payloadBytes=%d".format(
                            container.type, container.code, container.transactionId, container.payload.size,
                        ),
                    )
                }
                return container
            }

            mismatches++
            ConnectionDiagnostics.appendDiagnosticEntry(
                "PTP-TID-MISMATCH: empfangen tid=%d erwartet tid=%d type=0x%04X code=0x%04X übersprungen=%d".format(
                    container.transactionId, expectedTid, container.type, container.code, mismatches,
                ),
            )

            if (container.type == ProtocolPacketType.EVENT) {
                try {
                    eventListener?.invoke(container)
                } catch (_: Throwable) {
                }
            }

            if (mismatches >= RESYNC_MAX_SKIPS) {
                throw ProtocolFailure(
                    "PTP-RESYNC fehlgeschlagen: %d unerwartete Container; erwartet tid=%d zuletzt type=0x%04X code=0x%04X".format(
                        mismatches, expectedTid, container.type, container.code,
                    ),
                )
            }
            if (mismatches % RESYNC_CLEAR_HALT_EVERY == 0) {
                clearUsbEndpointHalt(endpointIn.address, "IN")
            }
        }
    }

    /** Reads and validates one complete PTP container. */
    private fun readProtocolContainer(maxBytes: Int, timeoutMs: Int, attempts: Int, opcode: Int, expectedTid: Int): ProtocolPacket {
        // Read small PTP responses with a compact buffer, as in the reference implementation.
        // Large data containers keep the existing 32 KB initial transfer.
        val firstRequest = if (maxBytes <= COMMAND_MAX_BYTES) {
            ProtocolPacket.HEADER_SIZE + 20
        } else {
            minOf(
                BULK_IN_FIRST_REQUEST,
                alignPayloadBoundary(maxBytes + ProtocolPacket.HEADER_SIZE),
            )
        }
        val first = ByteArray(firstRequest)

        val phaseLabel = if (maxBytes <= COMMAND_MAX_BYTES) "RESPONSE_IN" else "DATA_IN"
        var firstRead = -1
        for (attempt in 1..attempts) {
            val readStartedNs = System.nanoTime()
            // Read camera responses (RESPONSE_IN) synchron through the same
            // bulkTransfer path used for data containers. The previous
            // UsbRequest/requestWait A/B path occasionally returned
            // a successful request with zero transferred bytes on the S5, causing
            // the entire PTP transaction to time out.
            firstRead = connection.bulkTransfer(endpointIn, first, 0, firstRequest, timeoutMs)
            val readElapsedMs = (System.nanoTime() - readStartedNs) / 1_000_000L
            if (readElapsedMs >= SLOW_USB_READ_MS || firstRead < 0) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-IN phase=%s opcode=0x%04X tid=%d attempt=%d result=%d elapsed=%dms requested=%d endpoint=0x%02X".format(phaseLabel, opcode, expectedTid, attempt, firstRead, readElapsedMs, firstRequest, endpointIn.address))
            }
            if (firstRead >= ProtocolPacket.HEADER_SIZE) break
            ConnectionDiagnostics.appendDiagnosticEntry("USB-IN-RETRY phase=%s opcode=0x%04X tid=%d attempt=%d/%d result=%d elapsed=%dms".format(phaseLabel, opcode, expectedTid, attempt, attempts, firstRead, readElapsedMs))
            if (closed) break
        }
        if (firstRead < ProtocolPacket.HEADER_SIZE) {
            throw ProtocolTimeoutFailure("USB-IN timeout phase=%s opcode=0x%04X tid=%d result=%d endpoint=0x%02X".format(phaseLabel, opcode, expectedTid, firstRead, endpointIn.address))
        }

        val header = ProtocolPacket.decodeProtocolHeader(first)
        if (header.length < ProtocolPacket.HEADER_SIZE ||
            header.length > maxBytes + ProtocolPacket.HEADER_SIZE
        ) {
            val formatHexBytes = first.take(16).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
            ConnectionDiagnostics.appendDiagnosticEntry("USB-IN-HEADER opcode=0x%04X tid=%d expectedTid=%d type=%d code=0x%04X length=%d max=%d".format(opcode, header.transactionId, expectedTid, header.type, header.code, header.length, maxBytes))
            throw ProtocolFailure("USB-IN ungültiger Container opcode=0x%04X tid=%d length=%d max=%d".format(opcode, expectedTid, header.length, maxBytes))
        }

        val totalLength = header.length
        val payloadLength = totalLength - ProtocolPacket.HEADER_SIZE
        val payload = ByteArray(payloadLength)

        val firstPayload = (minOf(firstRead, totalLength) - ProtocolPacket.HEADER_SIZE)
            .coerceAtLeast(0)
        if (firstPayload > 0) {
            System.arraycopy(first, ProtocolPacket.HEADER_SIZE, payload, 0, firstPayload)
        }
        var received = firstPayload

        while (received < payloadLength) {
            val remaining = payloadLength - received
            // Android UsbDeviceConnection.bulkTransfer() can be unreliable for large
            // single transfers on some host controllers.
            // The first transfer may remain at 32 KB (observed to work on the S5);
            // subsequent transfers are capped at 16 KB and continued after short reads
            // inside the transfer loop.
            val request = minOf(BULK_IN_CHUNK_MAX_BYTES, alignPayloadBoundary(remaining))
            val chunk = ByteArray(request)
            val chunkStartedNs = System.nanoTime()
            val read = connection.bulkTransfer(endpointIn, chunk, 0, request, timeoutMs)
            val chunkElapsedMs = (System.nanoTime() - chunkStartedNs) / 1_000_000L
            if (chunkElapsedMs >= SLOW_USB_READ_MS || read <= 0) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-IN-CHUNK phase=DATA_IN opcode=0x%04X tid=%d result=%d elapsed=%dms requested=%d remaining=%d endpoint=0x%02X".format(opcode, expectedTid, read, chunkElapsedMs, request, remaining, endpointIn.address))
            }
            if (read <= 0) {
                throw ProtocolFailure("USB-IN Datenblock fehlgeschlagen opcode=0x%04X tid=%d result=%d remaining=%d".format(opcode, expectedTid, read, remaining))
            }
            val copy = minOf(read, remaining)
            System.arraycopy(chunk, 0, payload, received, copy)
            received += copy
        }

        return ProtocolPacket(header.type, header.code, header.transactionId, payload)
    }

    /** Aligns the requested read size to the protocol container boundary. */
    private fun alignPayloadBoundary(byteLength: Int): Int {
        if (byteLength <= 0) return BULK_IN_ALIGNMENT
        return ((byteLength + BULK_IN_ALIGNMENT - 1) / BULK_IN_ALIGNMENT) * BULK_IN_ALIGNMENT
    }

    companion object {
        private const val TAG = "UsbPtpChannel"
        // Log individual preview transactions when the PTP phase exceeds 100 ms.
        private const val SLOW_LIVEVIEW_TRANSACTION_MS = 100L
        private const val SLOW_PTP_PHASE_MS = 80L

        const val DEFAULT_TIMEOUT_MS = 5_000
        const val CONTROL_TIMEOUT_MS = 2_000

        private const val MINIMAL_SETUP = true

        private const val EVENT_READER_ENABLED = false

        // Events are polled between preview requests using a very short
        // timeout (never in parallel with a command transfer).
        private const val EVENT_POLL_EVERY_FRAMES = 15
        private const val EVENT_POLL_MAX_PER_CYCLE = 8
        private const val EVENT_POLL_TIMEOUT_MS = 3

        private const val EVENT_TIMEOUT_MS = 500

        private const val EVENT_POLL_PAUSE_MS = 20L

        private const val EVENT_THREAD_JOIN_MS = 1_500L

        const val DEFAULT_MAX_DATA_BYTES = 10_000_000
        private const val COMMAND_MAX_BYTES = 12 + 4 * 5

        private const val TRY_COUNT = 30
        private const val TRY_INTERVAL_MS = 100L
        private const val RESYNC_MAX_SKIPS = 8
        private const val RESYNC_CLEAR_HALT_EVERY = 4

        private const val SLOW_USB_READ_MS = 80L

        // The first IN transfer succeeded at 32 KB in the S5 diagnostic log.
        // Larger subsequent requests (for example, 160 KB) failed immediately with -1.
        private const val BULK_IN_FIRST_REQUEST = 32 * 1024
        private const val BULK_IN_CHUNK_MAX_BYTES = 16 * 1024

        private const val BULK_IN_READ_ATTEMPTS = 2
        private const val RESPONSE_IN_READ_ATTEMPTS = 3

        private const val SETTLE_AFTER_OPEN_MS = 1_000L

        private const val BULK_IN_ALIGNMENT = 1024

        private const val LIVEVIEW_IMAGE_OPCODE = 0x9706

        private const val REQUEST_TYPE_CLASS_INTERFACE = 0x21
        private const val REQUEST_TYPE_STANDARD_ENDPOINT = 0x02
        private const val DEVICE_RESET_REQUEST = 0x66
        private const val CLEAR_FEATURE = 0x01
        private const val FEATURE_ENDPOINT_HALT = 0x0000

        const val USB_CLASS_STILL_IMAGE = 6
        const val USB_SUBCLASS_PTP = 1
        const val USB_PROTOCOL_PTP = 1

        /** Formats a byte sequence as a readable hexadecimal string. */
        fun formatHexBytes(value: Int, digits: Int = 4): String = "0x%0${digits}X".format(value)
    }
}
