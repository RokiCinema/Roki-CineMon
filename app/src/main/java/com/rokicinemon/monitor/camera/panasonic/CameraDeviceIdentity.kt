package com.rokicinemon.monitor.camera.panasonic

/** Stores the camera identity fields returned by the PTP device-info response. */
class CameraDeviceIdentity(
    val manufacturer: String,
    val model: String,
    val deviceVersion: String,
    val serialNumber: String,
    val operationsSupported: IntArray,
) {
    val displayName: String
        get() = when {
            model.isNotBlank() && manufacturer.isNotBlank() -> "$manufacturer $model"
            model.isNotBlank() -> model
            else -> "Lumix"
        }
}

/**
 * Reads the PTP DeviceInfo record in protocol-defined field order:
 *   uint16 StandardVersion
 *   uint32 VendorExtensionID
 *   uint16 VendorExtensionVersion
 *   string VendorExtensionDesc
 *   uint16 FunctionalMode
 *   uint32[] OperationsSupported
 *   uint32[] EventsSupported
 *   uint32[] DevicePropertiesSupported
 *   uint32[] CaptureFormats
 *   uint32[] ImageFormats
 *   string Manufacturer
 *   string Model
 *   string DeviceVersion
 *   string SerialNumber
 */
object CameraIdentityDecoder {

    /** Decodes the supplied binary or text input into the structured data used by this component. */
    fun decodeInput(data: ByteArray): CameraDeviceIdentity? {
        return try {
            val reader = PacketByteReader(data)
            reader.readUnsignedShort()                 // StandardVersion
            reader.readUnsignedInt()                 // VendorExtensionID
            reader.readUnsignedShort()                 // VendorExtensionVersion
            reader.readTextString()              // VendorExtensionDesc
            reader.readUnsignedShort()                 // FunctionalMode
            val operations = reader.readUnsignedShortArray()
            reader.readUnsignedShortArray()            // EventsSupported
            reader.readUnsignedShortArray()            // DevicePropertiesSupported
            reader.readUnsignedShortArray()            // CaptureFormats
            reader.readUnsignedShortArray()            // ImageFormats
            val manufacturer = reader.readTextString()
            val model = reader.readTextString()
            val deviceVersion = reader.readTextString()
            val serialNumber = reader.readTextString()

            CameraDeviceIdentity(
                manufacturer = manufacturer,
                model = model,
                deviceVersion = deviceVersion,
                serialNumber = serialNumber,
                operationsSupported = operations,
            )
        } catch (t: Throwable) {
            null
        }
    }
}

/** Reads typed values from a bounded binary packet. */
private class PacketByteReader(private val data: ByteArray) {

    private var position = 0

    /** Checks that the requested number of bytes remains in the input packet. */
    private fun requireAvailableBytes(count: Int) {
        if (count < 0 || position + count > data.size) {
            throw IllegalStateException("Invalid USB/PTP device-info payload")
        }
    }

    /** Reads one unsigned 8-bit value and advances the packet cursor. */
    fun readUnsignedByte(): Int {
        requireAvailableBytes(1)
        return data[position++].toInt() and 0xFF
    }

    /** Reads one little-endian unsigned 16-bit value and advances the packet cursor. */
    fun readUnsignedShort(): Int {
        requireAvailableBytes(2)
        val value = (data[position].toInt() and 0xFF) or
            ((data[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return value
    }

    /** Reads one little-endian unsigned 32-bit value and advances the packet cursor. */
    fun readUnsignedInt(): Int {
        requireAvailableBytes(4)
        val value = (data[position].toInt() and 0xFF) or
            ((data[position + 1].toInt() and 0xFF) shl 8) or
            ((data[position + 2].toInt() and 0xFF) shl 16) or
            ((data[position + 3].toInt() and 0xFF) shl 24)
        position += 4
        return value
    }

    /** Reads a length-prefixed text string from the binary device-info packet. */
    fun readTextString(): String {
        val characters = readUnsignedByte()
        requireAvailableBytes(characters * 2)
        val text = String(data, position, characters * 2, Charsets.UTF_16LE)
        position += characters * 2
        // PTP strings include a trailing UTF-16 NUL terminator in the
        // reported character count. Remove it before identity validation.
        return text.trimEnd('\u0000')
    }

    /** Reads a length-prefixed array of little-endian unsigned 16-bit values. */
    fun readUnsignedShortArray(): IntArray {
        val count = readUnsignedInt()
        if (count <= 0 || count > MAX_ARRAY_ELEMENTS) return IntArray(0)
        requireAvailableBytes(count * 2)
        return IntArray(count) { readUnsignedShort() }
    }

    companion object {
        private const val MAX_ARRAY_ELEMENTS = 4096
    }
}
