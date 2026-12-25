package com.rokicinemon.monitor.camera.panasonic

import com.rokicinemon.monitor.camera.protocol.ProtocolFailure
import com.rokicinemon.monitor.camera.protocol.ProtocolPacket
import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics
import com.rokicinemon.monitor.camera.protocol.ProtocolOperationCode
import com.rokicinemon.monitor.camera.protocol.ProtocolResultCode
import com.rokicinemon.monitor.camera.protocol.UsbPtpChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Manages a Panasonic camera session and its PTP operations. */
class PanasonicCameraSession(private val transport: UsbPtpChannel) {

    var onDevicePropChanged: ((Int) -> Unit)? = null

    /** Called for each camera event with its code and parameters; keep this callback non-blocking. */
    var onEvent: ((Int, IntArray) -> Unit)? = null

    var onObjectAdded: ((Int) -> Unit)? = null

    private var standardSessionOpen = false
    private var panasonicSessionOpen = false
    private var touchAfOriginalArea: Int? = null

    val isSessionOpen: Boolean get() = standardSessionOpen || panasonicSessionOpen

    var deviceInfo: CameraDeviceIdentity? = null
        private set

    val modelName: String? get() = deviceInfo?.model?.takeIf { it.isNotBlank() }

    /** Opens the camera PTP session, registers event handling, and reads the device identity. */
    fun openCameraSession() {
        transport.eventListener = ::handleIncomingProtocolEvent

        openSessionSafely(
            label = "OpenSession (0x1002)",
            opcode = ProtocolOperationCode.OPEN_SESSION,
            parameters = intArrayOf(STANDARD_SESSION_ID),
            staleCloseOpcode = ProtocolOperationCode.CLOSE_SESSION,
            staleCloseParameters = IntArray(0),
        )
        standardSessionOpen = true

        loadDeviceIdentity()

        openSessionSafely(
            label = "OpenSession (0x9102)",
            opcode = PanasonicOperationCode.OPEN_SESSION,
            parameters = intArrayOf(PanasonicParameterCode.SESSION_ID),
            staleCloseOpcode = PanasonicOperationCode.CLOSE_SESSION,
            staleCloseParameters = intArrayOf(PanasonicParameterCode.SESSION_ID),
        )
        panasonicSessionOpen = true
    }

    /**
     * Dispatches one event received from the camera.
     * The callback runs on the event-poll path, so client listeners must remain non-blocking.
     */
    private fun handleIncomingProtocolEvent(container: ProtocolPacket) {
        val parameters = container.readParameterList()
        try {
            onEvent?.invoke(container.code, parameters)
        } catch (error: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "Camera event callback failed: ${error.javaClass.simpleName}: ${error.message}"
            )
        }

        when (container.code) {
            PanasonicEventCode.DEVICE_PROP_CHANGED -> {
                val propertyCode = container.getFirstParameter()
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Camera property changed: 0x%08X".format(propertyCode)
                )
                onDevicePropChanged?.invoke(propertyCode)
            }
            PanasonicEventCode.OBJECT_ADDED -> {
                val objectHandle = container.getFirstParameter()
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Camera object added: 0x%08X".format(objectHandle)
                )
                onObjectAdded?.invoke(objectHandle)
            }
            else -> {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Camera event 0x%04X: parameters=%s".format(
                        container.code,
                        parameters.joinToString(",") { "0x%08X".format(it) },
                    )
                )
            }
        }
    }

    /** Opens a PTP session and explicitly recovers a stale session left by a previous app process. */
    private fun openSessionSafely(
        label: String,
        opcode: Int,
        parameters: IntArray,
        staleCloseOpcode: Int,
        staleCloseParameters: IntArray,
    ) {
        var lastError: Throwable? = null

        for (attempt in 1..OPEN_SESSION_ATTEMPTS) {
            try {
                val response = transport.executePtpCommand(
                    opcode = opcode,
                    parameters = parameters,
                    expected = intArrayOf(
                        ProtocolResultCode.OK,
                        ProtocolResultCode.SESSION_ALREADY_OPEN,
                    ),
                    timeoutMs = SESSION_TIMEOUT_MS,
                )
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "$label -> ${ProtocolResultCode.labelForCode(response.resCode)} " +
                        "params=${parameters.joinToString(",") { "0x%08X".format(it) }}",
                )
                if (response.resCode == ProtocolResultCode.OK) return

                // A previous CineMon process may have disappeared without sending CloseSession.
                // Do not silently adopt that stale PTP session: close it, then establish a fresh
                // session on this transport so transaction IDs and camera state are synchronized.
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "$label: veraltete Sitzung erkannt (SessionAlreadyOpen); schließe sie vor Neuaufbau",
                )
                val close = transport.executePtpCommand(
                    opcode = staleCloseOpcode,
                    parameters = staleCloseParameters,
                    expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.SESSION_NOT_OPEN),
                    timeoutMs = SESSION_TIMEOUT_MS,
                )
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "$label: stale CloseSession -> ${ProtocolResultCode.labelForCode(close.resCode)}",
                )
                if (attempt < OPEN_SESSION_ATTEMPTS) Thread.sleep(OPEN_SESSION_RETRY_DELAY_MS)
            } catch (t: Throwable) {
                lastError = t
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "$label Versuch $attempt/$OPEN_SESSION_ATTEMPTS fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}; " +
                        "params=${parameters.joinToString(",") { "0x%08X".format(it) }}",
                )
                if (attempt < OPEN_SESSION_ATTEMPTS) {
                    try {
                        Thread.sleep(OPEN_SESSION_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }

        throw ProtocolFailure(
            "$label nach $OPEN_SESSION_ATTEMPTS Versuchen fehlgeschlagen: ${lastError?.message ?: "Kamera-Sitzung konnte nicht neu geöffnet werden"}",
            lastError,
        )
    }

    /** Reads and stores the identity information reported by the camera. */
    private fun loadDeviceIdentity() {
        try {
            val response = transport.receivePtpPayload(
                opcode = ProtocolOperationCode.GET_DEVICE_INFO,
                maxBytes = DEVICE_INFO_MAX_BYTES,
            )
            if (response.resCode != ProtocolResultCode.OK) {
                ConnectionDiagnostics.appendDiagnosticEntry("GetDeviceInfo -> ${ProtocolResultCode.labelForCode(response.resCode)}")
                return
            }
            // Preserve the actual DeviceInfo bytes so a failed model decode can be
            // diagnosed from the exported log without needing access to the locked UI.
            ConnectionDiagnostics.appendDiagnosticEntry(
                "GET_DEVICE_INFO_RAW: ${response.data.size} Bytes; HEX=" +
                    response.data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
            )
            val info = CameraIdentityDecoder.decodeInput(response.data)
            deviceInfo = info
            if (info != null) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Kamera erkannt: Hersteller=${info.manufacturer} Modell=${info.model} Geräteversion=${info.deviceVersion} Seriennummer=${info.serialNumber} unterstützteOperationen=${info.operationsSupported.size}",
                )
            } else {
                ConnectionDiagnostics.appendDiagnosticEntry("GetDeviceInfo: Antwort konnte nicht dekodiert werden (Payload=${response.data.size} Bytes)")
            }
        } catch (t: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry("GetDeviceInfo fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Closes both Panasonic and standard PTP sessions so a relaunch can claim a clean camera state. */
    fun closeCameraSession() {
        // Restore the camera's original AF-area setting before closing the PTP session.
        touchAfOriginalArea?.let { original ->
            try {
                val current = readRawUnsignedPropertyValue(PanasonicParameterCode.TOUCH_AF_AREA, 2, logResult = false)
                if (current == PanasonicParameterCode.TOUCH_AF_ALL_POINTS || current == original) {
                    writePropertyValue(PanasonicParameterCode.TOUCH_AF_AREA, 2, original)
                    ConnectionDiagnostics.appendDiagnosticEntry("Touch-AF: ursprünglichen AF-Bereich $original wiederhergestellt")
                }
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Touch-AF: AF-Bereich konnte nicht wiederhergestellt werden: ${t.message}")
            }
            touchAfOriginalArea = null
        }
        if (panasonicSessionOpen) {
            try {
                val response = transport.executePtpCommand(
                    opcode = PanasonicOperationCode.CLOSE_SESSION,
                    parameters = intArrayOf(PanasonicParameterCode.SESSION_ID),
                    expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.SESSION_NOT_OPEN),
                )
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Panasonic CloseSession (0x9103) -> ${ProtocolResultCode.labelForCode(response.resCode)}",
                )
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Panasonic CloseSession fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                panasonicSessionOpen = false
            }
        }

        if (standardSessionOpen) {
            try {
                val response = transport.executePtpCommand(
                    opcode = ProtocolOperationCode.CLOSE_SESSION,
                    parameters = IntArray(0),
                    expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.SESSION_NOT_OPEN),
                )
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Standard PTP CloseSession (0x1003) -> ${ProtocolResultCode.labelForCode(response.resCode)}",
                )
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Standard PTP CloseSession fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                standardSessionOpen = false
            }
        }
    }

    // ------------------------------------------------------------------ liveview

    /** Starts the camera-side preview stream. */
    fun startPreviewStream() {
        val response = transport.executePtpCommand(
            opcode = PanasonicOperationCode.LIVEVIEW,
            parameters = intArrayOf(PanasonicParameterCode.LIVEVIEW_START),
            // If Android terminated CineMon without a graceful shutdown, the camera may
            // still have LiveView active. DEVICE_BUSY is then a reusable active stream,
            // not a reason to abandon the new USB connection.
            expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.DEVICE_BUSY),
        )
        if (response.resCode == ProtocolResultCode.DEVICE_BUSY) {
            ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Start -> DEVICE_BUSY; vorhandenen Kamerastream weiterverwenden")
        } else {
            ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Start -> OK")
        }
    }

    /** Stops the camera-side preview stream. */
    fun stopPreviewStream() {
        try {
            transport.executePtpCommand(
                opcode = PanasonicOperationCode.LIVEVIEW,
                parameters = intArrayOf(PanasonicParameterCode.LIVEVIEW_STOP),
                expected = intArrayOf(
                    ProtocolResultCode.OK,
                    ProtocolResultCode.DEVICE_BUSY,
                ),
            )
        } catch (t: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Stopp fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Requests the next JPEG preview image from the camera. */
    fun requestPreviewImage(timeoutMs: Int = LIVEVIEW_TIMEOUT_MS): PreviewImageFrame? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.LIVEVIEW_IMAGE,
            expected = intArrayOf(
                ProtocolResultCode.OK,
                ProtocolResultCode.DEVICE_BUSY,
            ),
            maxBytes = LIVEVIEW_MAX_BYTES,
            timeoutMs = timeoutMs,
        )

        if (response.resCode != ProtocolResultCode.OK) return null
        if (response.data.isEmpty()) return null
        return PreviewImageDecoder.decodeInput(response.data)
    }

    /** Returns the preview modes supported by the connected camera. */
    fun getSupportedPreviewModes(): List<PreviewStreamMode> {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_LIVEVIEW_SETTINGS,
            parameters = intArrayOf(PanasonicParameterCode.LIVEVIEW_RECOM_IMG),
            maxBytes = SETTINGS_MAX_BYTES,
        )
        requireSuccessfulResponse(response.resCode, "GetLiveViewSettings (empfohlene Modi, Property=0x%08X)".format(PanasonicParameterCode.LIVEVIEW_RECOM_IMG))
        val payload = response.data
        if (payload.size < 12) {
            ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Modusliste: Antwort zu kurz (${payload.size} Byte)")
            return emptyList()
        }

        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val propCode = bb.int
        val dataSize = bb.int
        val count = bb.short.toInt() and 0xFFFF
        val structSize = bb.short.toInt() and 0xFFFF
        if (propCode != PanasonicParameterCode.LIVEVIEW_RECOM_IMG) {
            throw ProtocolFailure("LiveView-Modusliste: unerwarteter Property-Code 0x%08X".format(propCode))
        }
        if (structSize != LIVEVIEW_SETTING_STRUCT_SIZE) {
            throw ProtocolFailure("LiveView-Modusliste: Struct-Größe $structSize statt 8")
        }
        val requiredDataSize = 4 + count * structSize
        if (count == 0 || dataSize < requiredDataSize || payload.size < 8 + dataSize) {
            throw ProtocolFailure(
                "LiveView-Modusliste inkonsistent: count=$count struct=$structSize dataSize=$dataSize payload=${payload.size}",
            )
        }

        val result = ArrayList<PreviewStreamMode>(count)
        repeat(count) {
            val height = bb.short.toInt() and 0xFFFF
            val width = bb.short.toInt() and 0xFFFF
            val x = bb.short.toInt() and 0xFFFF
            val fps = bb.short.toInt() and 0xFFFF
            result.add(PreviewStreamMode(width, height, x, fps))
        }
        ConnectionDiagnostics.appendDiagnosticEntry(
            "Empfohlene LiveView-Einstellungen: " + result.joinToString {
                "${it.width}x${it.height}@${it.fps}fps x=${it.frameSize}"
            },
        )
        return result
    }

    /** Reads the currently active camera preview mode. */
    fun getCurrentPreviewMode(): PreviewStreamMode? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_LIVEVIEW_SETTINGS,
            parameters = intArrayOf(PanasonicParameterCode.LIVEVIEW_TRANS_IMG),
            maxBytes = SETTINGS_MAX_BYTES,
        )
        requireSuccessfulResponse(response.resCode, "GetLiveViewSettings (aktiver Modus, Property=0x%08X)".format(PanasonicParameterCode.LIVEVIEW_TRANS_IMG))
        val payload = response.data
        if (payload.size < 16) {
            ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Readback: Antwort zu kurz (${payload.size} Byte)")
            return null
        }

        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val propCode = bb.int
        val dataSize = bb.int
        if (propCode != PanasonicParameterCode.LIVEVIEW_TRANS_IMG || dataSize < 8 || payload.size < 8 + dataSize) {
            throw ProtocolFailure(
                "LiveView-Readback inkonsistent: prop=0x%08X dataSize=$dataSize payload=${payload.size}".format(propCode),
            )
        }
        val height = bb.short.toInt() and 0xFFFF
        val width = bb.short.toInt() and 0xFFFF
        val x = bb.short.toInt() and 0xFFFF
        val fps = bb.short.toInt() and 0xFFFF
        return PreviewStreamMode(width, height, x, fps)
    }

    /** Applies the selected camera preview-stream mode. */
    fun setPreviewMode(setting: PreviewStreamMode): Boolean {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(PanasonicParameterCode.LIVEVIEW_TRANS_IMG)
        payload.putInt(8)
        payload.putShort(setting.height.toShort())
        payload.putShort(setting.width.toShort())
        payload.putShort(setting.frameSize.toShort())
        payload.putShort(setting.fps.toShort())

        val response = transport.sendPtpPayload(
            opcode = PanasonicOperationCode.SET_LIVEVIEW_SETTINGS,
            parameters = intArrayOf(PanasonicParameterCode.LIVEVIEW_TRANS_IMG),
            payload = payload.array(),
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "SetLiveviewSettings ${setting.width}x${setting.height} x=${setting.frameSize} " +
                "fps=${setting.fps} -> ${ProtocolResultCode.labelForCode(response.resCode)} " +
                "(gesendet: ${payload.array().joinToString(" ") { "%02X".format(it) }})",
        )
        return response.resCode == ProtocolResultCode.OK
    }

    private var batteryUnsupported = false

    /**
     * Reads the battery percentage through the standard PTP BatteryLevel property (0x5001).
     * If the camera does not report this value, the condition is logged once and is not queried repeatedly.
     */
    fun readBatteryPercentage(): Int? {
        if (batteryUnsupported) return null
        return try {
            val response = transport.receivePtpPayload(
                opcode = STANDARD_GET_DEVICE_PROP_VALUE,
                parameters = intArrayOf(STANDARD_BATTERY_LEVEL),
                expected = intArrayOf(ProtocolResultCode.OK, 0x2002, 0x2005, 0x200A),
                maxBytes = 64,
            )
            if (response.resCode == ProtocolResultCode.OK && response.data.isNotEmpty()) {
                (response.data[0].toInt() and 0xFF).coerceIn(0, 100)
            } else {
                batteryUnsupported = true
                ConnectionDiagnostics.appendDiagnosticEntry("Akkustand per USB nicht verfügbar: ${ProtocolResultCode.labelForCode(response.resCode)}")
                null
            }
        } catch (t: Throwable) {
            batteryUnsupported = true
            ConnectionDiagnostics.appendDiagnosticEntry("Akkustand per USB nicht lesbar: ${t.message}")
            null
        }
    }

    /** Reads standard PTP storage IDs and the selected SD target's free byte capacity. */
    fun readFreeStorageBytes(): Long? {
        return try {
            val captureTarget = readPanasonicCaptureTarget()
            // libgphoto2's set-capture-target mapping: 0 = SD, 1 = RAM, 2 = BOTH.
            // A failed/unknown target read must not suppress the independent PTP storage query.
            if (captureTarget == 1) {
                ConnectionDiagnostics.appendDiagnosticEntry("SD-KAPAZITÄT: Aufnahmeziel=RAM (0x08000091=1), keine SD-Restzeit")
                return null
            }

            val idsReply = transport.receivePtpPayload(
                opcode = STANDARD_GET_STORAGE_IDS,
                maxBytes = 1024,
                timeoutMs = 3000,
            )
            if (idsReply.resCode != ProtocolResultCode.OK) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SD-KAPAZITÄT: GetStorageIDs -> ${ProtocolResultCode.labelForCode(idsReply.resCode)}",
                )
                return null
            }
            ConnectionDiagnostics.appendDiagnosticEntry(
                "SD-KAPAZITÄT: GetStorageIDs bytes=${idsReply.data.size} raw=${idsReply.data.take(80).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }}",
            )
            val ids = PtpStorageInfoCodec.decodeStorageIds(idsReply.data)
            if (ids.isEmpty()) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SD-KAPAZITÄT: GetStorageIDs lieferte keine StorageIDs; keine GetStorageInfo-Abfrage möglich",
                )
                return null
            }

            val infos = ids.mapNotNull { storageId ->
                val reply = transport.receivePtpPayload(
                    opcode = STANDARD_GET_STORAGE_INFO,
                    parameters = intArrayOf(storageId.toInt()),
                    maxBytes = 4096,
                    timeoutMs = 3000,
                )
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SD-KAPAZITÄT: GetStorageInfo id=0x%08X rc=0x%04X bytes=%d raw=%s".format(
                        storageId, reply.resCode, reply.data.size,
                        reply.data.take(48).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
                    ),
                )
                if (reply.resCode != ProtocolResultCode.OK) return@mapNotNull null
                val decoded = PtpStorageInfoCodec.decode(storageId, reply.data)
                if (decoded == null) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "SD-KAPAZITÄT: GetStorageInfo id=0x%08X Antwort nicht als gültiger PTP-StorageInfo-Datensatz dekodierbar".format(storageId),
                    )
                } else {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "SD-KAPAZITÄT: DECODE id=0x%08X type=0x%04X max=%d free=%d images=%d".format(
                            storageId, decoded.storageType, decoded.maxCapacityBytes, decoded.freeSpaceBytes, decoded.freeSpaceImages,
                        ),
                    )
                }
                decoded
            }
            if (infos.isEmpty()) return null

            // PTP StorageType 0x0006 is removable RAM (typical SD-card storage).
            // If the camera exposes only one store, retain it as a conservative fallback.
            val removable = infos.filter { it.storageType == 0x0006 }
            val candidates = when {
                removable.isNotEmpty() -> removable
                infos.size == 1 -> infos
                else -> emptyList()
            }
            if (candidates.isEmpty()) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SD-KAPAZITÄT: kein eindeutig entfernbarer Speicher; stores=" + infos.joinToString { "id=0x%08X/type=0x%04X".format(it.storageId, it.storageType) },
                )
                return null
            }
            val selected = candidates.minByOrNull { it.freeSpaceBytes } ?: return null
            ConnectionDiagnostics.appendDiagnosticEntry(
                "SD-KAPAZITÄT: target=${captureTarget?.toString() ?: "unbekannt"} storage=0x%08X type=0x%04X free=%d bytes (%d stores)".format(
                    selected.storageId, selected.storageType, selected.freeSpaceBytes, infos.size,
                ),
            )
            selected.freeSpaceBytes
        } catch (t: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry("SD-KAPAZITÄT: Lesen fehlgeschlagen: ${t.message}")
            null
        }
    }

    /** Mirrors libgphoto2 ptp_panasonic_getcapturetarget(): 0x940A / selector 0x08000090. */
    private fun readPanasonicCaptureTarget(): Int? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_CAPTURE_TARGET,
            parameters = intArrayOf(0x08000090),
            maxBytes = 64,
            timeoutMs = 3000,
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "CAPTURE-TARGET: opcode=0x940A selector=0x08000090 rc=0x%04X bytes=%d raw=%s".format(
                response.resCode, response.data.size,
                response.data.take(32).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
            ),
        )
        if (response.resCode != ProtocolResultCode.OK || response.data.size < 10) return null
        val bb = ByteBuffer.wrap(response.data).order(ByteOrder.LITTLE_ENDIAN)
        val property = bb.int
        val width = bb.int
        if (property != 0x08000091 || width != 2) return null
        return bb.short.toInt() and 0xFFFF
    }

    /**
     * Reads the current Quality_Mode value from Panasonic's successful 0x9108 descriptor.
     * The S5 rejects both 0x9402 and standard 0x1015 for this property; the descriptor
     * path is also the one used by the quality menu and its selected-mode marker.
     */
    fun readCurrentMovieQualityCode(): Int? {
        val descriptor = readPropertyDescriptor(PanasonicPropertyCode.MOVIE_QUALITY_MODE, 2)
        val current = descriptor?.current
        ConnectionDiagnostics.appendDiagnosticEntry(
            "MOVIE-QUALITY-VALUE: source=0x9108 prop=0x%08X current=%s allowed=%d".format(
                PanasonicPropertyCode.MOVIE_QUALITY_MODE,
                current?.let { "0x%04X(%d)".format(it, it) } ?: "unbekannt",
                descriptor?.allowed?.size ?: 0,
            ),
        )
        return current
    }

    /**
     * Reads the aggregate Panasonic MovConfig payload (0x06000010) using 0x9408.
     * Important: libgphoto2 uses 0x9409 with DATA_OUT as a setter, not DATA_IN.
     * Therefore 0x9409 is deliberately not exposed through this read-only method.
     */
    fun readRawMovieConfigProperty(propCode: Int): ByteArray? {
        if (propCode != 0x06000010) return null
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_MOVIE_CONFIG,
            parameters = intArrayOf(propCode),
            maxBytes = PROP_DESC_MAX_BYTES,
        )
        if (response.resCode != ProtocolResultCode.OK) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "VIDEO-PTP Panasonic-GET 0x%04X für 0x%08X -> %s".format(
                    PanasonicOperationCode.GET_MOVIE_CONFIG,
                    propCode,
                    ProtocolResultCode.labelForCode(response.resCode),
                ),
            )
            return null
        }
        return response.data
    }

    /** Writes a Panasonic movie-quality item using the dedicated 0x9409 DATA_OUT operation.
     * Payload layout follows libgphoto2: property (u32 LE), type/width (u32 LE), value (u16 LE).
     */
    fun writeMovieQualityMode(value: Int): Boolean {
        require(value in 0..0xFFFF) { "Movie quality value must fit in 16 bits" }
        val payload = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(PanasonicPropertyCode.MOVIE_QUALITY_MODE)
            .putInt(2)
            .putShort(value.toShort())
            .array()
        ConnectionDiagnostics.appendDiagnosticEntry(
            "VIDEO-PTP 0x9409 DATA_OUT: prop=0x%08X value=0x%04X payload=%s".format(
                PanasonicPropertyCode.MOVIE_QUALITY_MODE, value,
                payload.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
            ),
        )
        val response = transport.sendPtpPayload(
            opcode = PanasonicOperationCode.SET_MOVIE_CONFIG_ITEM,
            parameters = intArrayOf(PanasonicPropertyCode.MOVIE_QUALITY_MODE),
            payload = payload,
            expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.DEVICE_BUSY),
            timeoutMs = 5000,
        )
        val ok = response.resCode == ProtocolResultCode.OK
        ConnectionDiagnostics.appendDiagnosticEntry(
            "VIDEO-PTP 0x9409 QUALITY 0x%04X -> %s".format(
                value, ProtocolResultCode.labelForCode(response.resCode),
            ),
        )
        return ok
    }

    /**
     * Sets the Panasonic exposure/record mode using the exact libgphoto2
     * ptp_panasonic_recordmode() transaction: 0x9409 DATA_OUT, 10-byte payload
     * { property u32 LE, type u32 LE (=2), mode u16 LE }.
     * The camera-advertised enum is checked before writing and read back afterwards.
     */
    fun writeExposureMode(value: Int): Pair<Boolean, String> {
        require(value in 0..3) { "Ungültiger Belichtungsmodus" }
        val propCode = PanasonicPropertyCode.EXPOSURE_MODE
        val before = readPropertyDescriptor(propCode, 2)
            ?: return false to "Belichtungsmodus-Descriptor nicht lesbar"
        // Do not reject a documented Panasonic mode merely because the S5's
        // descriptor omits it from the advertised list (observed for M). The
        // authoritative result is the 0x9409 response plus the current-value readback.
        val advertisedExposureModes = before.allowed.filter { it in 0..3 }
        ConnectionDiagnostics.appendDiagnosticEntry(
            "EXPOSURE-MODE descriptor current=${before.current} advertised=${advertisedExposureModes.joinToString(",")} requested=$value",
        )
        val payload = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(propCode)
            .putInt(2)
            .putShort(value.toShort())
            .array()
        ConnectionDiagnostics.appendDiagnosticEntry(
            "EXPOSURE-MODE 0x9409 DATA_OUT prop=0x%08X value=%d payload=%s".format(
                propCode, value, payload.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
            ),
        )
        val response = transport.sendPtpPayload(
            opcode = PanasonicOperationCode.SET_MOVIE_CONFIG_ITEM,
            parameters = intArrayOf(propCode),
            payload = payload,
            expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.DEVICE_BUSY),
            timeoutMs = 5000,
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "EXPOSURE-MODE 0x9409 result=0x%04X(%s)".format(
                response.resCode, ProtocolResultCode.labelForCode(response.resCode),
            ),
        )
        // Re-read the same 16-bit enum that libgphoto2 uses. Never optimistically
        // update the UI: only a camera-confirmed value counts as success.
        val after = try { readPropertyDescriptor(propCode, 2)?.current } catch (_: Throwable) { null }
        val label = PanasonicProtocolCatalog.exposureMode.firstOrNull { it.first == after }?.second ?: "unbekannt"
        ConnectionDiagnostics.appendDiagnosticEntry(
            "EXPOSURE-MODE readback=$label raw=${after?.let { "0x%04X".format(it) } ?: "null"} target=$value",
        )
        val ok = after == value && response.resCode == ProtocolResultCode.OK
        return ok to if (ok) "Belichtungsmodus $label bestätigt" else
            "Kamera hat den Modus nicht bestätigt (Antwort ${ProtocolResultCode.labelForCode(response.resCode)}, Readback $label)"
    }

    /**
     * Reads Panasonic's current recording state through the read-only PollEvents request.
     * This intentionally shares opcode 0x9414 with LiveView settings; the selector parameter
     * 0x12000013 distinguishes the recording-status request from LiveView selectors.
     */
    fun readPanasonicRecordingStatus(): PanasonicRecordingStatusRead {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.POLL_EVENTS,
            parameters = intArrayOf(PanasonicParameterCode.RECORDING_STATUS),
            maxBytes = 64,
            timeoutMs = RECORDING_STATUS_TIMEOUT_MS,
        )
        val status = if (response.resCode == ProtocolResultCode.OK) {
            PanasonicRecordingStatusCodec.decode(response.data)
        } else {
            null
        }
        return PanasonicRecordingStatusRead(response.resCode, status)
    }

    /**
     * Diagnostic-only Panasonic 0x9107 probe. libmtp sends [propCode, 0, 0] and
     * receives a data phase, but does not document the payload as a free-space value.
     * We therefore preserve/log the complete response and validate only the header fields
     * explicitly checked by libmtp; no capacity or recording-time value is inferred.
     */
    fun diagnosePanasonicPropertySize(propCode: Int) {
        val response = try {
            transport.receivePtpPayload(
                opcode = PanasonicOperationCode.GET_DEVICE_PROP_SIZE,
                parameters = intArrayOf(propCode, 0, 0),
                expected = intArrayOf(
                    ProtocolResultCode.OK,
                    ProtocolResultCode.GENERAL_ERROR,
                    ProtocolResultCode.PARAMETER_NOT_SUPPORTED,
                    ProtocolResultCode.OPERATION_NOT_SUPPORTED,
                    ProtocolResultCode.DEVICE_BUSY,
                ),
                maxBytes = 4096,
                timeoutMs = 3000,
            )
        } catch (t: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "PANASONIC-9107 prop=0x%08X TRANSPORT-ERROR %s: %s".format(
                    propCode, t.javaClass.simpleName, t.message ?: "",
                ),
            )
            return
        }

        val raw = response.data
        val hex = raw.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        if (response.resCode != ProtocolResultCode.OK) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "PANASONIC-9107 prop=0x%08X rc=0x%04X(%s) bytes=%d raw=%s".format(
                    propCode, response.resCode, ProtocolResultCode.labelForCode(response.resCode), raw.size, hex,
                ),
            )
            return
        }

        // libmtp reads headerLength at byte offset 4 and propertyCode at byte offset 28.
        if (raw.size < 32) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "PANASONIC-9107 prop=0x%08X rc=OK bytes=%d HEADER-TOO-SHORT raw=%s".format(
                    propCode, raw.size, hex,
                ),
            )
            return
        }
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val containerLength = bb.int.toLong() and 0xFFFFFFFFL
        val headerLength = bb.getInt(4).toLong() and 0xFFFFFFFFL
        val returnedProp = bb.getInt(28)
        val requiredLength = headerLength * 4L + 8L
        val headerValid = headerLength in 1..1024 && requiredLength <= raw.size.toLong()
        ConnectionDiagnostics.appendDiagnosticEntry(
            "PANASONIC-9107 prop=0x%08X rc=OK bytes=%d containerLen=%d headerLen=%d returnedProp=0x%08X headerValid=%s raw=%s".format(
                propCode, raw.size, containerLength, headerLength, returnedProp, headerValid, hex,
            ),
        )
    }

    /**
     * Remaining recording time in seconds as reported by the camera (PollEvents 0x9414,
     * selector 0x12000012). Returns null if the camera reports "not available" or fails.
     */
    fun readRemainingRecordingSeconds(): Long? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.POLL_EVENTS,
            parameters = intArrayOf(PanasonicRemainingTimeCodec.SELECTOR),
            expected = intArrayOf(
                ProtocolResultCode.OK,
                ProtocolResultCode.GENERAL_ERROR,
                ProtocolResultCode.PARAMETER_NOT_SUPPORTED,
                ProtocolResultCode.OPERATION_NOT_SUPPORTED,
                ProtocolResultCode.DEVICE_BUSY,
            ),
            maxBytes = 64,
            timeoutMs = 3000,
        )
        if (response.resCode != ProtocolResultCode.OK) return null
        return PanasonicRemainingTimeCodec.decode(response.data)
    }

    /**
     * Read-only investigation of the Panasonic block 0x12000010..0x12000017.
     * 0x9402 answers 0x12000010 with GeneralError on the S5 (log 1.6.94), while 0x12000013
     * (recording status) is already read successfully through PollEvents 0x9414. The same
     * opcode is therefore probed with the neighbouring selectors. Each reply is logged raw and
     * split into [propCode u32][width u32][value] records. Nothing is interpreted as storage
     * size or recording time. Log lines start with "REC-TIME ".
     */
    fun diagnoseFreeSpaceBlock(label: String) {
        val selectors = intArrayOf(
            0x12000010, 0x12000011, 0x12000012, 0x12000013,
            0x12000014, 0x12000015, 0x12000016, 0x12000017,
        )
        for (selector in selectors) {
            val response = try {
                transport.receivePtpPayload(
                    opcode = PanasonicOperationCode.POLL_EVENTS,
                    parameters = intArrayOf(selector),
                    expected = intArrayOf(
                        ProtocolResultCode.OK,
                        ProtocolResultCode.GENERAL_ERROR,
                        ProtocolResultCode.PARAMETER_NOT_SUPPORTED,
                        ProtocolResultCode.OPERATION_NOT_SUPPORTED,
                        ProtocolResultCode.DEVICE_BUSY,
                    ),
                    maxBytes = 4096,
                    timeoutMs = 3000,
                )
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "REC-TIME [%s] sel=0x%08X TRANSPORT-ERROR %s: %s".format(
                        label, selector, t.javaClass.simpleName, t.message ?: "",
                    ),
                )
                continue
            }
            val raw = response.data
            ConnectionDiagnostics.appendDiagnosticEntry(
                "REC-TIME [%s] sel=0x%08X rc=0x%04X(%s) bytes=%d raw=%s".format(
                    label, selector, response.resCode, ProtocolResultCode.labelForCode(response.resCode), raw.size,
                    raw.take(512).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
                ),
            )
            if (response.resCode != ProtocolResultCode.OK) continue

            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            var index = 0
            while (bb.remaining() >= 8 && index < 32) {
                val code = bb.int
                val width = bb.int
                if (width < 0 || width > bb.remaining()) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "REC-TIME [%s] sel=0x%08X rec#%d code=0x%08X width=%d ungueltig (Rest=%d Bytes)".format(
                            label, selector, index, code, width, bb.remaining(),
                        ),
                    )
                    break
                }
                val value = ByteArray(width)
                bb.get(value)
                var unsigned = 0L
                if (width in 1..8) {
                    for (i in width - 1 downTo 0) unsigned = (unsigned shl 8) or (value[i].toLong() and 0xFFL)
                }
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "REC-TIME [%s] sel=0x%08X rec#%d code=0x%08X width=%d value=%s dez=%d".format(
                        label, selector, index, code, width,
                        value.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
                        unsigned,
                    ),
                )
                index++
            }
            if (bb.remaining() > 0) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "REC-TIME [%s] sel=0x%08X Restbytes=%d nach %d Datensaetzen".format(
                        label, selector, bb.remaining(), index,
                    ),
                )
            }
        }
    }

    /** Reads the raw current value bytes for a camera property via Panasonic GET_DEVICE_PROP_VALUE. */
    fun readRawPropertyValue(propCode: Int): ByteArray? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_DEVICE_PROP_VALUE,
            parameters = intArrayOf(propCode),
            maxBytes = 4096,
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "PROP-DIAG VALUE prop=0x%08X opcode=0x%04X response=0x%04X(%s) bytes=%d raw=%s".format(
                propCode, PanasonicOperationCode.GET_DEVICE_PROP_VALUE, response.resCode,
                ProtocolResultCode.labelForCode(response.resCode), response.data.size,
                response.data.take(64).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
            ),
        )
        if (response.resCode != ProtocolResultCode.OK) return null
        return response.data
    }

    /** Quiet, validated read for the isolated shutter-angle measurement screen. */
    fun readAngleMeasurementValue(): Int? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_DEVICE_PROP_VALUE,
            parameters = intArrayOf(PanasonicPropertyCode.SHUTTER_SPEED_PARAM),
            maxBytes = 64,
        )
        if (response.resCode != ProtocolResultCode.OK) return null
        val raw = response.data
        if (raw.size < 12) return null
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val prop = bb.int
        val width = bb.int
        if (prop != PanasonicPropertyCode.SHUTTER_SPEED_PARAM || width != 4 || raw.size < 12) return null
        return bb.int
    }

    /** Reads the scalar value from a Panasonic GetDevicePropValue response (0x9402). */
    fun readRawUnsignedPropertyValue(propCode: Int, expectedWidth: Int, logResult: Boolean = true): Int? {
        val raw = readRawPropertyValue(propCode) ?: return null
        if (raw.size < 8) {
            if (logResult) ConnectionDiagnostics.appendDiagnosticEntry("PROP-DIAG VALUE-DECODE prop=0x%08X: Antwort zu kurz (%d Bytes)".format(propCode, raw.size))
            return null
        }
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val returnedProp = bb.int
        val width = bb.int
        if (returnedProp != propCode || width != expectedWidth || width !in 1..4 || raw.size < 8 + width) {
            if (logResult) ConnectionDiagnostics.appendDiagnosticEntry(
                "PROP-DIAG VALUE-DECODE prop=0x%08X: Header ungültig returned=0x%08X width=%d bytes=%d".format(propCode, returnedProp, width, raw.size),
            )
            return null
        }
        val value = readUnsignedNumber(bb, width)
        if (logResult) ConnectionDiagnostics.appendDiagnosticEntry("PROP-DIAG VALUE-DECODE prop=0x%08X current=0x%08X (%d)".format(propCode, value, value))
        return value
    }

    /** Requests the raw descriptor bytes for a camera property. */
    fun readRawPropertyDescriptor(propCode: Int): ByteArray? {
        val response = transport.receivePtpPayload(
            opcode = PanasonicOperationCode.GET_DEVICE_PROP_DESC,
            parameters = intArrayOf(propCode),
            maxBytes = PROP_DESC_MAX_BYTES,
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "PROP-DIAG DESC prop=0x%08X opcode=0x%04X response=0x%04X(%s) bytes=%d raw=%s".format(
                propCode, PanasonicOperationCode.GET_DEVICE_PROP_DESC, response.resCode,
                ProtocolResultCode.labelForCode(response.resCode), response.data.size,
                response.data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
            ),
        )
        if (response.resCode != ProtocolResultCode.OK) return null
        return response.data
    }

    /** Reads and decodes the current value and supported options for a camera property. */
    fun readPropertyDescriptor(propCode: Int, valueSize: Int): CameraPropertyDescriptor? {
        val payload = readRawPropertyDescriptor(propCode) ?: return null
        return decodePropertyDescriptor(propCode, valueSize, payload)
    }

    /** Decodes an already fetched descriptor without issuing another PTP request. */
    fun decodePropertyDescriptor(propCode: Int, valueSize: Int, payload: ByteArray): CameraPropertyDescriptor? {
        if (payload.size < 12 || valueSize !in 1..4) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        bb.int
        val headerLength = bb.int
        val valueOffset = headerLength * 4 + 8
        if (valueOffset < 0 || valueOffset + valueSize > payload.size) return null
        bb.position(valueOffset)
        val current = readUnsignedNumber(bb, valueSize)
        // ANGLE/ISO currently uses a different 270-byte Panasonic descriptor layout.
        // Until its complete structure is validated, never interpret its remaining
        // bytes as selectable shutter values: that produced property IDs/session IDs
        // as fake shutter angles. Keep the current raw value for diagnostics, but expose
        // no writable options.
        if (propCode == PanasonicPropertyCode.SHUTTER_SPEED && payload.size == 270) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "SHUTTER-ANGLE-DESC: Sonderformat 270 Bytes; current=0x%08X; Optionen bis zur Formatvalidierung gesperrt".format(current),
            )
            return CameraPropertyDescriptor(current = current, allowed = intArrayOf())
        }
        val countPosition = bb.position()
        // Panasonic's movie Quality_Mode descriptor stores the enum count as a
        // 32-bit little-endian value. Other properties use the existing 16-bit
        // count layout. Reading only 16 bits here leaves the upper zero word in
        // front of the enum and shifts every advertised mode by one entry.
        val countSize = if (propCode == PanasonicPropertyCode.MOVIE_QUALITY_MODE) 4 else 2
        val count = if (bb.remaining() >= countSize) readUnsignedNumber(bb, countSize) else 0
        val fits = count in 1..MAX_ALLOWED_VALUES && count * valueSize <= bb.remaining()
        if (fits) {
            val hasApertureEnumPrefix = propCode == PanasonicPropertyCode.APERTURE_PARAM &&
                valueSize == 2 && count == 85 && bb.remaining() == (count + 1) * valueSize &&
                bb.getShort(bb.position()).toInt() == 0
            if (hasApertureEnumPrefix) bb.position(bb.position() + valueSize)
            val allowed = IntArray(count) { readUnsignedNumber(bb, valueSize) }
            if (allowed.contains(current)) return CameraPropertyDescriptor(current = current, allowed = allowed)
        }
        bb.position(countPosition)
        val fallback = IntArray(bb.remaining() / valueSize) { readUnsignedNumber(bb, valueSize) }
        return CameraPropertyDescriptor(current = current, allowed = fallback)
    }

    /** Writes a value to the selected camera property. */
    fun writePropertyValue(propCode: Int, valueSize: Int, value: Int): Boolean {
        val payload = ByteBuffer.allocate(8 + valueSize).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(propCode)
        payload.putInt(valueSize)
        when (valueSize) {
            1 -> payload.put(value.toByte())
            2 -> payload.putShort(value.toShort())
            4 -> payload.putInt(value)
            else -> throw IllegalArgumentException("Ungültige Property-Wertbreite: $valueSize Bytes (erlaubt: 1, 2 oder 4)")
        }

        val requestBytes = payload.array()
        ConnectionDiagnostics.appendDiagnosticEntry(
            "PROP-DIAG SET opcode=0x%04X param=0x%08X payloadProp=0x%08X value=0x%08X width=%d raw=%s".format(
                PanasonicOperationCode.SET_DEVICE_PROP_VALUE, propCode, propCode, value, valueSize,
                requestBytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
            ),
        )
        val response = transport.sendPtpPayload(
            opcode = PanasonicOperationCode.SET_DEVICE_PROP_VALUE,
            parameters = intArrayOf(propCode),
            payload = requestBytes,
            expected = intArrayOf(
                ProtocolResultCode.OK,
                ProtocolResultCode.DEVICE_BUSY,
            ),
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "PROP-DIAG SET-RESULT prop=0x%08X response=0x%04X(%s)".format(
                propCode, response.resCode, ProtocolResultCode.labelForCode(response.resCode),
            ),
        )
        if (response.resCode != ProtocolResultCode.OK) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "SetDevicePropValue 0x%08X=%d -> %s".format(
                    propCode, value, ProtocolResultCode.labelForCode(response.resCode),
                ),
            )
            return false
        }
        return true
    }

    /** Reads an unsigned integer from the supplied ByteBuffer using the requested width. */
    private fun readUnsignedNumber(bb: ByteBuffer, valueSize: Int): Int = when (valueSize) {
        1 -> bb.get().toInt() and 0xFF
        2 -> bb.short.toInt() and 0xFFFF
        4 -> bb.int
        else -> 0
    }

    /** Sets the camera ISO value to the requested numeric setting. */
    fun setIsoValue(iso: Int): Boolean = writePropertyValue(PanasonicPropertyCode.ISO_PARAM, 4, iso)

    /** Switches the camera ISO setting to automatic mode. */
    fun enableAutoIso(): Boolean =
        writePropertyValue(PanasonicPropertyCode.ISO_PARAM, 4, PanasonicValueCodec.ISO_AUTO)

    /** Sets the camera shutter speed using the supplied display value. */
    fun setShutterSpeedValue(text: String): Boolean {
        val encoded = PanasonicValueCodec.encodeShutterValue(text) ?: return false
        return writePropertyValue(PanasonicPropertyCode.SHUTTER_SPEED_PARAM, 4, encoded)
    }

    /** Sets the camera aperture using the requested f-number. */
    fun setApertureValue(fNumber: Double): Boolean =
        writePropertyValue(PanasonicPropertyCode.APERTURE_PARAM, 2, PanasonicValueCodec.encodeApertureValue(fNumber))

    /** Selects the requested camera white-balance mode. */
    fun setWhiteBalanceMode(code: Int): Boolean =
        writePropertyValue(PanasonicPropertyCode.WHITE_BALANCE_PARAM, 2, code)

    /** Sets the white-balance color temperature in Kelvin. */
    fun setColorTemperatureValue(kelvin: Int): Boolean =
        writePropertyValue(PanasonicPropertyCode.WHITE_BALANCE_K_SET, 2, kelvin)

    /** Reads the camera-reported manual white-balance temperature in Kelvin. */
    fun readColorTemperatureValue(): Int? = try {
        readPropertyDescriptor(PanasonicPropertyCode.WHITE_BALANCE_K_SET, 2)?.current
            ?.takeIf { it in 2000..12000 }
    } catch (_: Throwable) {
        null
    }

    /** Selects the requested in-camera picture style. */
    fun setPictureStyle(code: Int): Boolean =
        writePropertyValue(PanasonicPropertyCode.PHOTO_STYLE_PARAM, 2, code)

    /** Sets the camera image aspect ratio. */
    fun setAspectRatio(code: Int): Boolean =
        writePropertyValue(PanasonicPropertyCode.IMAGE_MODE_ASPECT, 2, code)

    /** Sends the still-capture operation to the connected camera. */
    fun captureStillPhoto(): Boolean {
        val response = transport.executePtpCommand(
            opcode = PanasonicOperationCode.INITIATE_CAPTURE,
            parameters = intArrayOf(PanasonicParameterCode.INITIATE_CAPTURE),
            expected = intArrayOf(
                ProtocolResultCode.OK,
                ProtocolResultCode.DEVICE_BUSY,
            ),
        )
        return response.resCode == ProtocolResultCode.OK
    }

    /** Starts or stops video recording through Panasonic's dedicated PTP REC operation (0x940C). */
    fun setVideoRecording(recording: Boolean): Boolean {
        val response = transport.executePtpCommand(
            opcode = PanasonicOperationCode.VIDEO_RECORD,
            parameters = intArrayOf(
                if (recording) PanasonicParameterCode.VIDEO_RECORD_START
                else PanasonicParameterCode.VIDEO_RECORD_STOP,
            ),
            expected = intArrayOf(ProtocolResultCode.OK),
        )
        ConnectionDiagnostics.appendDiagnosticEntry(
            "Video-REC (${if (recording) "START" else "STOP"}, 0x940C) -> ${ProtocolResultCode.labelForCode(response.resCode)}",
        )
        return response.resCode == ProtocolResultCode.OK
    }

    /** Positions the camera AF area at the requested LiveView point and triggers one-shot AF. */
    fun runTouchAutofocus(normX: Float, normY: Float): Boolean {
        val x = normX.coerceIn(0.02f, 0.98f)
        val y = normY.coerceIn(0.02f, 0.98f)
        val focusMode = readRawUnsignedPropertyValue(PanasonicParameterCode.TOUCH_AF_FOCUS_MODE, 2, logResult = false)
        if (focusMode == PanasonicParameterCode.TOUCH_AF_MANUAL_MODE) {
            ConnectionDiagnostics.appendDiagnosticEntry("Touch-AF übersprungen: Kamera steht auf manuellem Fokus")
            return false
        }
        val originalArea = readRawUnsignedPropertyValue(PanasonicParameterCode.TOUCH_AF_AREA, 2, logResult = false)
            ?: return false
        if (touchAfOriginalArea == null) touchAfOriginalArea = originalArea
        if (originalArea != PanasonicParameterCode.TOUCH_AF_ALL_POINTS &&
            !writePropertyValue(PanasonicParameterCode.TOUCH_AF_AREA, 2, PanasonicParameterCode.TOUCH_AF_ALL_POINTS)) {
            return false
        }
        val payload = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(PanasonicParameterCode.TOUCH_AF_AIM)
            putInt(6)
            putShort((x * 1000f + 0.5f).toInt().coerceIn(20, 980).toShort())
            putShort((y * 1000f + 0.5f).toInt().coerceIn(20, 980).toShort())
            putShort(1)
        }.array()
        val aim = transport.sendPtpPayload(
            opcode = PanasonicOperationCode.TOUCH_AF_AIM,
            parameters = intArrayOf(PanasonicParameterCode.TOUCH_AF_AIM),
            payload = payload,
            expected = intArrayOf(ProtocolResultCode.OK, ProtocolResultCode.DEVICE_BUSY),
        )
        if (aim.resCode != ProtocolResultCode.OK) return false
        return runAutofocus()
    }

    /** Requests an autofocus operation from the camera. */
    fun runAutofocus(): Boolean {
        val response = transport.executePtpCommand(
            opcode = PanasonicOperationCode.CTRL_LIVEVIEW,
            parameters = intArrayOf(PanasonicParameterCode.AUTO_FOCUS),
            expected = intArrayOf(
                ProtocolResultCode.OK,
                ProtocolResultCode.DEVICE_BUSY,
            ),
        )
        return response.resCode == ProtocolResultCode.OK
    }

    /** Moves the focus position in the requested direction and speed. */
    fun adjustFocusManually(direction: String, speed: Int): Boolean {
        val mode = when {
            direction == "far" && speed == 1 -> 2
            direction == "far" && speed == 2 -> 1
            direction == "near" && speed == 1 -> 3
            direction == "near" && speed == 2 -> 4
            else -> return false
        }

        val payload = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(PanasonicParameterCode.MANUAL_FOCUS_PROP)
        payload.putInt(2)
        payload.putShort(mode.toShort())

        val response = transport.sendPtpPayload(
            opcode = PanasonicOperationCode.MANUAL_FOCUS_DRIVE,
            parameters = intArrayOf(PanasonicParameterCode.MANUAL_FOCUS_PROP),
            payload = payload.array(),
            expected = intArrayOf(
                ProtocolResultCode.OK,
                ProtocolResultCode.DEVICE_BUSY,
            ),
        )
        return response.resCode == ProtocolResultCode.OK
    }

    /** Checks the PTP response code and throws a protocol failure when the operation was rejected. */
    private fun requireSuccessfulResponse(resCode: Int, operation: String) {
        if (resCode != ProtocolResultCode.OK) {
            throw ProtocolFailure(
                "$operation: ${ProtocolResultCode.labelForCode(resCode)}",
            )
        }
    }

    companion object {
        private const val STANDARD_GET_DEVICE_PROP_VALUE = 0x1015
        private const val STANDARD_BATTERY_LEVEL = 0x5001
        private const val STANDARD_GET_STORAGE_IDS = 0x1004
        private const val STANDARD_GET_STORAGE_INFO = 0x1005
        private const val TAG = "PanasonicCameraSession"

        private const val STANDARD_SESSION_ID = 0x00000001

        const val LIVEVIEW_TIMEOUT_MS = 2_000

        private const val DEVICE_INFO_MAX_BYTES = 64 * 1024
        private const val PROP_DESC_MAX_BYTES = 64 * 1024
        private const val SETTINGS_MAX_BYTES = 4 * 1024
        private const val LIVEVIEW_SETTING_STRUCT_SIZE = 8

        private const val SESSION_TIMEOUT_MS = 3_000
        private const val RECORDING_STATUS_TIMEOUT_MS = 1_500

        private const val OPEN_SESSION_ATTEMPTS = 2
        private const val OPEN_SESSION_RETRY_DELAY_MS = 700L

        private const val LIVEVIEW_MAX_BYTES = 1_000_000

        private const val MAX_ALLOWED_VALUES = 512
    }
}

/** Result of one Panasonic PollEvents recording-status read. */
data class PanasonicRecordingStatusRead(
    val responseCode: Int,
    val status: Int?,
)

/** Stores the supported values and metadata for a camera property. */
data class CameraPropertyDescriptor(
    val current: Int,
    val allowed: IntArray,
) {
    /** Compares this value with another object using its defined identity fields. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraPropertyDescriptor) return false
        return current == other.current && allowed.contentEquals(other.allowed)
    }

    /** Returns a hash code consistent with the equality implementation. */
    override fun hashCode(): Int = 31 * current + allowed.contentHashCode()
}
