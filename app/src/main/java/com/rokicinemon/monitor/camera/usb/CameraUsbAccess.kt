package com.rokicinemon.monitor.camera.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.rokicinemon.monitor.camera.protocol.ProtocolFailure
import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics
import com.rokicinemon.monitor.camera.protocol.UsbPtpChannel

/** Discovers compatible USB cameras and manages Android USB permission and connection handles. */
class CameraUsbAccess(private val context: Context) {

    private val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionCallback: ((Boolean) -> Unit)? = null

    /** Returns USB devices that expose a compatible PTP interface. */
    fun discoverCompatibleCameras(): List<UsbDevice> =
        usbManager.deviceList.values.filter { it.findPtpInterface() != null }

    /** Checks has usb access and returns the result to the caller. */
    fun hasUsbAccess(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /** Requests Android USB permission and reports the result through the callback. */
    fun requestUsbAccess(device: UsbDevice, onResult: (Boolean) -> Unit) {
        if (usbManager.hasPermission(device)) {
            onResult(true)
            return
        }

        unregisterPermissionReceiver()
        permissionCallback = onResult

        val receiver = object : BroadcastReceiver() {
            /** Handles a system broadcast related to USB device access. */
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val granted = intent.getBooleanExtra(
                    UsbManager.EXTRA_PERMISSION_GRANTED, false,
                )
                val callback = permissionCallback
                unregisterPermissionReceiver()
                permissionCallback = null
                callback?.invoke(granted)
            }
        }
        permissionReceiver = receiver

        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = flags or PendingIntent.FLAG_MUTABLE
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)

        usbManager.requestPermission(device, pendingIntent)
    }

    /** Opens the selected USB device and constructs its PTP transport. */
    fun openUsbDevice(device: UsbDevice): UsbPtpChannel {
        val usbInterface = device.findPtpInterface()
            ?: throw ProtocolFailure(
                "Kein kompatibles PTP-Interface gefunden (VID=0x%04X PID=0x%04X Interfaces=%d)".format(
                    device.vendorId, device.productId, device.interfaceCount,
                ),
            )

        ConnectionDiagnostics.appendDiagnosticEntry(
            "USB-OPEN: Gerät VID=0x%04X PID=0x%04X Name=%s Interfaces=%d ausgewähltes Interface=%d Klasse=0x%02X Subklasse=0x%02X Protokoll=0x%02X".format(
                device.vendorId, device.productId, device.productName ?: "unbekannt",
                device.interfaceCount, usbInterface.id, usbInterface.interfaceClass,
                usbInterface.interfaceSubclass, usbInterface.interfaceProtocol,
            ),
        )

        val connection = usbManager.openDevice(device)
            ?: throw ProtocolFailure(
                "UsbManager.openDevice fehlgeschlagen (VID=0x%04X PID=0x%04X); USB-Berechtigung=%s".format(
                    device.vendorId, device.productId, usbManager.hasPermission(device),
                ),
            )
        ConnectionDiagnostics.appendDiagnosticEntry("USB-OPEN: Gerät geöffnet; Interface ${usbInterface.id} wird übernommen")

        try {
            val released = connection.releaseInterface(usbInterface)
            ConnectionDiagnostics.appendDiagnosticEntry("USB-INTERFACE: vorheriges Release Interface=${usbInterface.id} Ergebnis=$released")
        } catch (t: Throwable) {
            Log.d(TAG, "Vorheriges USB-Interface-Release nicht erforderlich: ${t.javaClass.simpleName}: ${t.message}")
            ConnectionDiagnostics.appendDiagnosticEntry(
                "USB-INTERFACE: vorheriges Release nicht möglich (normal, falls nicht beansprucht): ${t.javaClass.simpleName}: ${t.message}",
            )
        }

        if (!connection.claimInterface(usbInterface, true)) {
            connection.close()
            ConnectionDiagnostics.appendDiagnosticEntry("USB-INTERFACE: Claim fehlgeschlagen; Verbindung geschlossen; Interface=${usbInterface.id}")
            throw ProtocolFailure("USB-Interface ${usbInterface.id} konnte nicht exklusiv übernommen werden")
        }
        ConnectionDiagnostics.appendDiagnosticEntry("USB-INTERFACE: Interface ${usbInterface.id} erfolgreich beansprucht")

        val endpointIn = usbInterface.findBulkEndpoint(UsbConstants.USB_DIR_IN)
        val endpointOut = usbInterface.findBulkEndpoint(UsbConstants.USB_DIR_OUT)
        val endpointEvent = usbInterface.findInterruptEndpoint(UsbConstants.USB_DIR_IN)

        if (endpointIn == null || endpointOut == null) {
            try { connection.releaseInterface(usbInterface) } catch (_: Throwable) { }
            connection.close()
            ConnectionDiagnostics.appendDiagnosticEntry(
                "USB-ENDPOINTS: erforderliche Bulk-Endpunkte fehlen (IN=%s OUT=%s Interface=%d); Verbindung wird geschlossen".format(
                    endpointIn != null, endpointOut != null, usbInterface.id,
                ),
            )
            throw ProtocolFailure(
                "PTP-Interface ${usbInterface.id} besitzt keine vollständigen Bulk-IN/OUT-Endpunkte (IN=${endpointIn != null}, OUT=${endpointOut != null})",
            )
        }

        Log.i(TAG, "USB/PTP geöffnet (VID=0x%04X PID=0x%04X)".format(device.vendorId, device.productId))

        val transport = UsbPtpChannel(
            device = device,
            connection = connection,
            usbInterface = usbInterface,
            endpointIn = endpointIn,
            endpointOut = endpointOut,
            endpointEvent = endpointEvent,
        )

        try {
            transport.initializeUsbChannel()
            return transport
        } catch (t: Throwable) {
            // initializeUsbChannel() can fail after openDevice()/claimInterface(); in that case,
            // the USB connection must be closed and the interface must be released.
            try { transport.shutdownPtpChannel() } catch (_: Throwable) { }
            throw t
        }
    }

    /** Releases the USB permission receiver and any retained USB access state. */
    fun releaseUsbAccess() {
        unregisterPermissionReceiver()
        permissionCallback = null
    }

    /** Unregisters the USB permission broadcast receiver when it is no longer needed. */
    private fun unregisterPermissionReceiver() {
        val receiver = permissionReceiver ?: return
        try {
            context.unregisterReceiver(receiver)
        } catch (t: Throwable) {
            Log.w(TAG, "USB-Permission-Receiver konnte nicht abgemeldet werden", t)
        }
        permissionReceiver = null
    }

    companion object {
        private const val TAG = "CameraUsbAccess"
        private const val ACTION_USB_PERMISSION = "com.rokicinemon.monitor.USB_PERMISSION"
    }
}

internal fun UsbDevice.findPtpInterface(): UsbInterface? {
    for (i in 0 until interfaceCount) {
        val candidate = getInterface(i)
        if (candidate.interfaceClass == UsbPtpChannel.USB_CLASS_STILL_IMAGE &&
            candidate.interfaceSubclass == UsbPtpChannel.USB_SUBCLASS_PTP &&
            candidate.interfaceProtocol == UsbPtpChannel.USB_PROTOCOL_PTP
        ) {
            return candidate
        }
    }
    for (i in 0 until interfaceCount) {
        val candidate = getInterface(i)
        if (candidate.findBulkEndpoint(UsbConstants.USB_DIR_IN) != null &&
            candidate.findBulkEndpoint(UsbConstants.USB_DIR_OUT) != null
        ) {
            return candidate
        }
    }
    return null
}

internal fun UsbInterface.findBulkEndpoint(direction: Int): UsbEndpoint? {
    for (i in 0 until endpointCount) {
        val endpoint = getEndpoint(i)
        if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
            endpoint.direction == direction
        ) {
            return endpoint
        }
    }
    return null
}

internal fun UsbInterface.findInterruptEndpoint(direction: Int): UsbEndpoint? {
    for (i in 0 until endpointCount) {
        val endpoint = getEndpoint(i)
        if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
            endpoint.direction == direction
        ) {
            return endpoint
        }
    }
    return null
}
