package app.mosaicearth.capture.rtk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

enum class UsbChipDriver(val label: String) {
    CDC_ACM("CDC-ACM"),
    CP210X("CP210x"),
    FTDI("FTDI"),
    CH340("CH340"),
    GENERIC("USB Serial"),
}

object UsbSerialProtocol {
    val SUPPORTED_BAUD_RATES = listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800)

    fun detectDriver(vendorId: Int, interfaceClasses: List<Int>): UsbChipDriver {
        return when {
            vendorId == 0x0403 -> UsbChipDriver.FTDI
            vendorId == 0x10C4 -> UsbChipDriver.CP210X
            vendorId == 0x1A86 -> UsbChipDriver.CH340
            interfaceClasses.any { it == UsbConstants.USB_CLASS_COMM || it == UsbConstants.USB_CLASS_CDC_DATA } ->
                UsbChipDriver.CDC_ACM
            else -> UsbChipDriver.GENERIC
        }
    }

    fun cdcLineCodingPayload(baudRate: Int): ByteArray {
        val b = baudRate.coerceIn(300, 3_000_000)
        return byteArrayOf(
            (b and 0xFF).toByte(),
            ((b ushr 8) and 0xFF).toByte(),
            ((b ushr 16) and 0xFF).toByte(),
            ((b ushr 24) and 0xFF).toByte(),
            0x00, // 1 stop bit
            0x00, // no parity
            0x08, // 8 data bits
        )
    }

    /** Computes FTDI SET_BAUDRATE (wValue, wIndex) from 3 MHz base clock + 3-bit sub-integer frac. */
    fun ftdiBaudDivisor(baudRate: Int): Pair<Int, Int> {
        val b = baudRate.coerceIn(300, 3_000_000)
        if (b >= 2_400_000) return 0 to 0
        val div8 = (24_000_000.0 / b.toDouble()).roundToInt().coerceIn(8, 0x3FFF * 8)
        val integer = div8 ushr 3
        val fracIdx = div8 and 0x07
        val encodedFrac = intArrayOf(0, 3, 2, 4, 1, 5, 6, 7)[fracIdx]
        val combined = integer or (encodedFrac shl 14)
        val value = combined and 0xFFFF
        val index = (combined ushr 16) and 0xFFFF
        return value to index
    }

    /** Strips the 2-byte FTDI modem-status header from the start of each USB IN packet. */
    fun stripFtdiStatusHeaders(raw: ByteArray, length: Int, maxPacketSize: Int = 64): ByteArray {
        val total = length.coerceIn(0, raw.size)
        if (total <= 2) return ByteArray(0)
        val step = maxPacketSize.coerceAtLeast(3)
        val out = ByteArrayOutputStream(total)
        var offset = 0
        while (offset < total) {
            val pktLen = minOf(step, total - offset)
            if (pktLen > 2) {
                out.write(raw, offset + 2, pktLen - 2)
            }
            offset += step
        }
        return out.toByteArray()
    }

    /** Computes CH340/CH341 register 0x1312 (wValue) and LCR 0x2518 (wIndex) for common baud rates. */
    fun ch340BaudParams(baudRate: Int): Pair<Int, Int> {
        val wValue = when (baudRate) {
            9600 -> 0xB282
            19200 -> 0xD982
            38400 -> 0x6483
            57600 -> 0x9883
            115200 -> 0xCC83
            230400 -> 0xE683
            460800 -> 0xF383
            else -> {
                val b = baudRate.coerceIn(4800, 921600)
                if (b < 24000) {
                    val div = (256 - (750_000.0 / b).roundToInt()).coerceIn(1, 255)
                    (div shl 8) or 0x82
                } else {
                    val div = (256 - (6_000_000.0 / b).roundToInt()).coerceIn(1, 255)
                    (div shl 8) or 0x83
                }
            }
        }
        return wValue to 0x00C3
    }
}

class UsbSerialRtkTransport(private val context: Context) {
    private val usbManager = context.getSystemService(UsbManager::class.java)

    fun listDevices(): List<UsbSerialDeviceInfo> {
        val mgr = usbManager ?: return emptyList()
        return mgr.deviceList.values
            .mapNotNull { dev ->
                val classes = (0 until dev.interfaceCount).map { dev.getInterface(it).interfaceClass }
                val hasBulkPair = (0 until dev.interfaceCount).any { idx ->
                    val iface = dev.getInterface(idx)
                    var hasIn = false
                    var hasOut = false
                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true else hasOut = true
                        }
                    }
                    hasIn && hasOut
                }
                val driver = UsbSerialProtocol.detectDriver(dev.vendorId, classes)
                if (!hasBulkPair && driver == UsbChipDriver.GENERIC) return@mapNotNull null
                val product = runCatching { dev.productName?.trim() }.getOrNull().orEmpty()
                val mfg = runCatching { dev.manufacturerName?.trim() }.getOrNull().orEmpty()
                val label = listOf(mfg, product).filter { it.isNotBlank() }.distinct().joinToString(" ")
                    .ifBlank { "USB ${String.format("%04X:%04X", dev.vendorId, dev.productId)}" }
                UsbSerialDeviceInfo(
                    deviceName = dev.deviceName,
                    displayName = label,
                    driverName = driver.label,
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    hasPermission = mgr.hasPermission(dev),
                )
            }
            .sortedWith(
                compareByDescending<UsbSerialDeviceInfo> { GnssDeviceHeuristics.isLikelyGnssName(it.displayName) }
                    .thenBy { it.displayName.lowercase() }
            )
    }

    fun requestPermission(deviceName: String, onResult: (Boolean) -> Unit) {
        val mgr = usbManager ?: run {
            onResult(false)
            return
        }
        val dev = mgr.deviceList[deviceName]
            ?: listDevices().firstOrNull()?.let { mgr.deviceList[it.deviceName] }
            ?: run {
                onResult(false)
                return
            }
        if (mgr.hasPermission(dev)) {
            onResult(true)
            return
        }
        val action = "${context.packageName}.USB_RTK_PERMISSION.${System.nanoTime()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != action) return
                runCatching { context.unregisterReceiver(this) }
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                onResult(granted || mgr.hasPermission(dev))
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        val intent = Intent(action).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(context, 0, intent, flags)
        runCatching { mgr.requestPermission(dev, pi) }.onFailure {
            runCatching { context.unregisterReceiver(receiver) }
            onResult(false)
        }
    }

    suspend fun runSession(
        deviceName: String,
        baudRate: Int,
        onConnected: (String, (ByteArray) -> Boolean) -> Unit,
        onLine: (String) -> Unit,
    ) {
        val mgr = usbManager ?: throw IllegalStateException("Aquest dispositiu no suporta USB Host OTG.")
        val available = listDevices()
        val targetInfo = if (deviceName.isNotBlank()) {
            available.firstOrNull { it.deviceName == deviceName } ?: available.firstOrNull()
        } else {
            available.firstOrNull()
        } ?: throw IllegalStateException("No USB-C OTG GNSS receiver detected.")

        val device = mgr.deviceList[targetInfo.deviceName]
            ?: throw IllegalStateException("USB device disconnected.")
        if (!mgr.hasPermission(device)) {
            throw IllegalStateException("USB access must be granted to «${targetInfo.displayName}».")
        }

        val connection = mgr.openDevice(device)
            ?: throw IllegalStateException("Could not open USB port (${targetInfo.displayName}).")

        val classes = (0 until device.interfaceCount).map { device.getInterface(it).interfaceClass }
        val driver = UsbSerialProtocol.detectDriver(device.vendorId, classes)
        val claimedInterfaces = mutableListOf<UsbInterface>()

        try {
            var dataIface: UsbInterface? = null
            var commIface: UsbInterface? = null
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null

            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM) {
                    commIface = iface
                }
                var candIn: UsbEndpoint? = null
                var candOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) candIn = ep else candOut = ep
                    }
                }
                if (candIn != null && candOut != null) {
                    dataIface = iface
                    epIn = candIn
                    epOut = candOut
                    break
                }
            }

            if (commIface != null && commIface != dataIface && connection.claimInterface(commIface, true)) {
                claimedInterfaces += commIface
            }
            val chosenIface = dataIface ?: throw IllegalStateException("No USB serial endpoints found (Bulk IN/OUT).")
            if (!connection.claimInterface(chosenIface, true)) {
                throw IllegalStateException("Could not claim the USB serial interface.")
            }
            claimedInterfaces += chosenIface

            val inEp = checkNotNull(epIn)
            val outEp = checkNotNull(epOut)
            configureChip(connection, driver, chosenIface.id, commIface?.id ?: chosenIface.id, baudRate)

            val writeLock = Any()
            val rtcmWriter: (ByteArray) -> Boolean = writer@{ bytes ->
                if (bytes.isEmpty()) return@writer true
                synchronized(writeLock) {
                    var sent = 0
                    while (sent < bytes.size) {
                        val len = minOf(512, bytes.size - sent)
                        val chunk = if (sent == 0 && len == bytes.size) bytes else bytes.copyOfRange(sent, sent + len)
                        val rc = connection.bulkTransfer(outEp, chunk, chunk.size, 1000)
                        if (rc <= 0) return@writer false
                        sent += rc
                    }
                    true
                }
            }

            onConnected("USB-C · ${targetInfo.displayName} (${driver.label} @ $baudRate)", rtcmWriter)

            val splitter = RtkLineSplitter()
            val bufSize = (inEp.maxPacketSize.coerceAtLeast(64) * 8).coerceIn(512, 4096)
            val buf = ByteArray(bufSize)
            val pktMax = inEp.maxPacketSize.coerceAtLeast(64)

            while (currentCoroutineContext().isActive) {
                val read = connection.bulkTransfer(inEp, buf, buf.size, 1500)
                if (read > 0) {
                    val payload = if (driver == UsbChipDriver.FTDI) {
                        UsbSerialProtocol.stripFtdiStatusHeaders(buf, read, pktMax)
                    } else {
                        buf
                    }
                    val payloadLen = if (driver == UsbChipDriver.FTDI) payload.size else read
                    if (payloadLen > 0) {
                        splitter.feed(payload, payloadLen, onLine)
                    }
                } else if (read == 0) {
                    delay(10L)
                } else {
                    // Timeout or temporary empty buffer: verify device is still attached
                    if (!mgr.deviceList.containsKey(device.deviceName)) {
                        throw IllegalStateException("USB-C receiver disconnected.")
                    }
                    delay(15L)
                }
            }
        } finally {
            for (iface in claimedInterfaces) {
                runCatching { connection.releaseInterface(iface) }
            }
            runCatching { connection.close() }
        }
    }

    private fun configureChip(
        conn: UsbDeviceConnection,
        driver: UsbChipDriver,
        dataIfaceId: Int,
        commIfaceId: Int,
        baudRate: Int,
    ) {
        when (driver) {
            UsbChipDriver.CDC_ACM, UsbChipDriver.GENERIC -> {
                val coding = UsbSerialProtocol.cdcLineCodingPayload(baudRate)
                conn.controlTransfer(0x21, 0x20, 0, commIfaceId, coding, coding.size, 1000)
                conn.controlTransfer(0x21, 0x22, 0x03, commIfaceId, null, 0, 1000) // DTR | RTS
            }
            UsbChipDriver.CP210X -> {
                conn.controlTransfer(0x41, 0x00, 0x01, dataIfaceId, null, 0, 1000) // IFC_ENABLE
                val b = baudRate.coerceIn(300, 2_000_000)
                val baudLe = byteArrayOf(
                    (b and 0xFF).toByte(),
                    ((b ushr 8) and 0xFF).toByte(),
                    ((b ushr 16) and 0xFF).toByte(),
                    ((b ushr 24) and 0xFF).toByte(),
                )
                conn.controlTransfer(0x41, 0x1E, 0, dataIfaceId, baudLe, baudLe.size, 1000) // SET_BAUDRATE
                conn.controlTransfer(0x41, 0x07, 0x0303, dataIfaceId, null, 0, 1000) // DTR | RTS
            }
            UsbChipDriver.FTDI -> {
                conn.controlTransfer(0x40, 0x00, 0x00, dataIfaceId + 1, null, 0, 1000) // RESET
                val (v, idx) = UsbSerialProtocol.ftdiBaudDivisor(baudRate)
                conn.controlTransfer(0x40, 0x03, v, idx, null, 0, 1000) // SET_BAUDRATE
                conn.controlTransfer(0x40, 0x04, 0x0008, dataIfaceId + 1, null, 0, 1000) // 8N1
                conn.controlTransfer(0x40, 0x01, 0x0303, dataIfaceId + 1, null, 0, 1000) // DTR | RTS
            }
            UsbChipDriver.CH340 -> {
                conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 1000) // INIT
                val (wVal, wLcr) = UsbSerialProtocol.ch340BaudParams(baudRate)
                conn.controlTransfer(0x40, 0x9A, 0x1312, wVal, null, 0, 1000)
                conn.controlTransfer(0x40, 0x9A, 0x2518, wLcr, null, 0, 1000)
                conn.controlTransfer(0x40, 0xA4, 0xDF.inv() and 0xFFFF, 0, null, 0, 1000) // assert DTR | RTS
            }
        }
    }
}
