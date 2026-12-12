package app.mosaicearth.capture.rtk

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object BleUartProfiles {
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    data class Profile(
        val name: String,
        val serviceUuid: UUID,
        val rxUuid: UUID, // notifications from GNSS receiver -> phone
        val txUuid: UUID?, // writes from phone -> GNSS receiver (RTCM3)
    )

    val KNOWN_PROFILES = listOf(
        // Nordic UART Service (Emlid Reach RX, SparkFun, Ardusimple BLE, u-blox NINA, etc.)
        Profile(
            name = "Nordic UART",
            serviceUuid = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
            rxUuid = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
            txUuid = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
        ),
        // u-blox Serial Port Service (SPS)
        Profile(
            name = "u-blox SPS",
            serviceUuid = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d701"),
            rxUuid = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d703"),
            txUuid = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d703"),
        ),
        // Microchip Transparent UART
        Profile(
            name = "Microchip UART",
            serviceUuid = UUID.fromString("49535343-fe7d-4ae5-8fa9-9fafd205e455"),
            rxUuid = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616"),
            txUuid = UUID.fromString("49535343-8841-43f4-a8d4-ecbe34729bb3"),
        ),
        // HM-10 / TI CC254x Serial Bridge
        Profile(
            name = "TI / HM-10 UART",
            serviceUuid = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
            rxUuid = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
            txUuid = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
        ),
    )

    fun resolveCharacteristics(gatt: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic?>? {
        for (prof in KNOWN_PROFILES) {
            val svc = gatt.getService(prof.serviceUuid) ?: continue
            val rx = svc.getCharacteristic(prof.rxUuid) ?: continue
            val tx = prof.txUuid?.let { svc.getCharacteristic(it) }
            return rx to tx
        }
        // Generic fallback on non-standard GAP/GATT vendor services
        val ignoredPrefixes = setOf("00001800", "00001801", "0000180a", "0000180f")
        for (svc in gatt.services) {
            val prefix = svc.uuid.toString().lowercase().take(8)
            if (prefix in ignoredPrefixes) continue
            val rx = svc.characteristics.firstOrNull { ch ->
                (ch.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
            } ?: continue
            val tx = svc.characteristics.firstOrNull { ch ->
                (ch.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
            }
            return rx to tx
        }
        return null
    }
}

class BleRtkTransport(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanJob: Job? = null
    private var activeScanner: BluetoothLeScanner? = null
    private var activeScanCallback: ScanCallback? = null

    fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(
        onDevices: (List<BleDiscoveredDevice>) -> Unit,
        onFinished: () -> Unit,
    ) {
        stopScan()
        if (!hasScanPermission()) {
            onFinished()
            return
        }
        val adapter = bluetoothAdapter() ?: run {
            onFinished()
            return
        }
        if (!adapter.isEnabled) {
            onFinished()
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            onFinished()
            return
        }
        val found = ConcurrentHashMap<String, BleDiscoveredDevice>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val rawName = result.scanRecord?.deviceName ?: runCatching { dev.name }.getOrNull()
                val displayName = rawName?.trim()?.ifBlank { dev.address } ?: dev.address
                found[dev.address] = BleDiscoveredDevice(displayName, dev.address, result.rssi)
                onDevices(sortDevices(found.values))
            }

            override fun onScanFailed(errorCode: Int) {
                stopScan()
                onFinished()
            }
        }
        activeScanner = scanner
        activeScanCallback = cb
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, cb) }.onFailure {
            stopScan()
            onFinished()
            return
        }
        scanJob = scope.launch {
            delay(8000L)
            stopScan()
            onFinished()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        val cb = activeScanCallback
        val scanner = activeScanner
        activeScanCallback = null
        activeScanner = null
        if (cb != null && scanner != null && hasScanPermission()) {
            runCatching { scanner.stopScan(cb) }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun runSession(
        address: String,
        onConnected: (String, (ByteArray) -> Boolean) -> Unit,
        onLine: (String) -> Unit,
    ) {
        if (!hasConnectPermission()) {
            throw IllegalStateException("Bluetooth permission is required to connect the BLE receiver.")
        }
        if (address.isBlank()) {
            throw IllegalStateException("Scan for and select a BLE GNSS receiver.")
        }
        val adapter = bluetoothAdapter() ?: throw IllegalStateException("This device does not have Bluetooth.")
        if (!adapter.isEnabled) throw IllegalStateException("Enable Bluetooth on your phone.")
        stopScan()

        val device = runCatching { adapter.getRemoteDevice(address.trim()) }.getOrNull()
            ?: throw IllegalStateException("Invalid BLE address.")

        val splitter = RtkLineSplitter()
        val sessionEnded = CompletableDeferred<Throwable?>()
        val txLock = Any()
        var writeLatch: CompletableDeferred<Boolean>? = null
        var activeTxChar: BluetoothGattCharacteristic? = null
        val negotiatedPayloadLimit = AtomicInteger(20)

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val requested = runCatching { gatt.requestMtu(247) }.getOrDefault(false)
                    if (!requested) gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    synchronized(txLock) {
                        writeLatch?.complete(false)
                        writeLatch = null
                    }
                    sessionEnded.complete(IllegalStateException("BLE connection closed (status=$status)."))
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    negotiatedPayloadLimit.set((mtu - 3).coerceIn(20, 244))
                }
                if (gatt.services.isEmpty()) {
                    gatt.discoverServices()
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    sessionEnded.complete(IllegalStateException("Could not discover BLE services ($status)."))
                    return
                }
                val pair = BleUartProfiles.resolveCharacteristics(gatt)
                if (pair == null) {
                    sessionEnded.complete(IllegalStateException("The device does not expose a compatible BLE UART serial service."))
                    return
                }
                val (rxChar, txChar) = pair
                activeTxChar = txChar
                gatt.setCharacteristicNotification(rxChar, true)
                val cccd = rxChar.getDescriptor(BleUartProfiles.CCCD_UUID)
                if (cccd != null) {
                    val enableVal = if ((rxChar.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
                        (rxChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                    ) {
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    } else {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    }
                    writeDescriptorCompat(gatt, cccd, enableVal)
                } else {
                    notifyBleConnected(gatt, txChar, onConnected, { negotiatedPayloadLimit.get() }, { data ->
                        writeBleBytes(gatt, txChar, data, negotiatedPayloadLimit.get(), txLock, { writeLatch }, { writeLatch = it })
                    })
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == BleUartProfiles.CCCD_UUID) {
                    val txChar = activeTxChar
                    notifyBleConnected(gatt, txChar, onConnected, { negotiatedPayloadLimit.get() }, { data ->
                        writeBleBytes(gatt, txChar, data, negotiatedPayloadLimit.get(), txLock, { writeLatch }, { writeLatch = it })
                    })
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                splitter.feed(value, value.size, onLine)
            }

            @Deprecated("Deprecated in API 33")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    val v = characteristic.value ?: return
                    splitter.feed(v, v.size, onLine)
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                synchronized(txLock) {
                    writeLatch?.complete(status == BluetoothGatt.GATT_SUCCESS)
                    writeLatch = null
                }
            }
        }

        val gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
            ?: throw IllegalStateException("Could not start the BLE connection.")

        try {
            val err = sessionEnded.await()
            if (err != null) throw err
        } finally {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyBleConnected(
        gatt: BluetoothGatt,
        txChar: BluetoothGattCharacteristic?,
        onConnected: (String, (ByteArray) -> Boolean) -> Unit,
        @Suppress("UNUSED_PARAMETER") payloadLimit: () -> Int,
        writer: (ByteArray) -> Boolean,
    ) {
        val label = gatt.device.name?.takeIf { it.isNotBlank() } ?: gatt.device.address
        val rtcmCap = if (txChar != null) writer else { _ -> false }
        onConnected("BLE · $label", rtcmCap)
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeBleBytes(
        gatt: BluetoothGatt,
        txChar: BluetoothGattCharacteristic?,
        bytes: ByteArray,
        chunkMax: Int,
        txLock: Any,
        getLatch: () -> CompletableDeferred<Boolean>?,
        setLatch: (CompletableDeferred<Boolean>?) -> Unit,
    ): Boolean {
        val ch = txChar ?: return false
        if (bytes.isEmpty()) return true
        val step = chunkMax.coerceIn(20, 244)
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + step, bytes.size)
            val chunk = bytes.copyOfRange(offset, end)
            val deferred = CompletableDeferred<Boolean>()
            synchronized(txLock) {
                getLatch()?.cancel()
                setLatch(deferred)
            }
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, chunk, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = writeType
                @Suppress("DEPRECATION")
                ch.value = chunk
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(ch)
            }
            if (!started) {
                synchronized(txLock) {
                    if (getLatch() === deferred) setLatch(null)
                }
                return false
            }
            val ok = kotlinx.coroutines.runBlocking {
                withTimeoutOrNull(1200L) { deferred.await() } ?: false
            }
            if (!ok) return false
            offset = end
        }
        return true
    }

    private fun sortDevices(devices: Collection<BleDiscoveredDevice>): List<BleDiscoveredDevice> {
        return devices.sortedWith(
            compareByDescending<BleDiscoveredDevice> { GnssDeviceHeuristics.isLikelyGnssName(it.name) }
                .thenByDescending { it.rssi }
        )
    }

    @Suppress("DEPRECATION")
    private fun bluetoothAdapter(): BluetoothAdapter? {
        val mgr = context.getSystemService(BluetoothManager::class.java)
        return mgr?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    }
}
