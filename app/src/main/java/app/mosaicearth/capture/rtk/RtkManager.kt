package app.mosaicearth.capture.rtk

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

data class VideoTrackPoint(
    val videoTimeMs: Long,
    val fix: RtkFix,
    val quat: FloatArray,
)

class RtkManager(private val appContext: Context) {
    private val prefs = appContext.getSharedPreferences("rtk_settings", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val usbTransport = UsbSerialRtkTransport(appContext)
    private val bleTransport = BleRtkTransport(appContext)
    private val mockTransport = MockLocationRtkTransport(appContext)
    private val ntripClient = NtripClient()

    private val _state = MutableStateFlow(RtkUiState(settings = loadSettings()))
    val state: StateFlow<RtkUiState> = _state.asStateFlow()

    private val fixesLock = Any()
    private val fixBuffer = ArrayDeque<RtkFix>(256)
    private var readerJob: Job? = null
    private var ntripJob: Job? = null
    @Volatile
    private var activeRtcmWriter: ((ByteArray) -> Boolean)? = null

    private val trackLock = Any()
    private var activeTrackWriter: BufferedWriter? = null
    private var activeTrackStartElapsedMs: Long = 0L

    private val sensorManager = appContext.getSystemService(SensorManager::class.java)
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val orientLock = Any()
    private var orientClients = 0
    private var latestQuat: FloatArray? = null
    private var latestQuatElapsedMs: Long = 0L

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
            val q = FloatArray(4)
            SensorManager.getQuaternionFromVector(q, event.values)
            synchronized(orientLock) {
                latestQuat = q
                latestQuatElapsedMs = SystemClock.elapsedRealtime()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasBleScanPermission(): Boolean = bleTransport.hasScanPermission()

    fun hasLocationPermission(): Boolean = mockTransport.hasLocationPermission()

    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<Pair<String, String>> {
        if (!hasBluetoothPermission()) return emptyList()
        val adapter = bluetoothAdapter() ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices }.getOrNull() ?: return emptyList()
        return bonded
            .map { dev -> (dev.name?.ifBlank { dev.address } ?: dev.address) to dev.address }
            .sortedWith(
                compareByDescending<Pair<String, String>> { (name, _) ->
                    GnssDeviceHeuristics.isLikelyGnssName(name)
                }.thenBy { it.first.lowercase(Locale.ROOT) }
            )
    }

    fun startBleScan() {
        _state.update { it.copy(bleScanning = true) }
        bleTransport.startScan(
            onDevices = { devs -> _state.update { it.copy(bleDevices = devs) } },
            onFinished = { _state.update { it.copy(bleScanning = false) } },
        )
    }

    fun stopBleScan() {
        bleTransport.stopScan()
        _state.update { it.copy(bleScanning = false) }
    }

    fun refreshUsbDevices(): List<UsbSerialDeviceInfo> {
        val devs = usbTransport.listDevices()
        _state.update { it.copy(usbDevices = devs) }
        return devs
    }

    fun requestUsbPermission(deviceName: String, onResult: (Boolean) -> Unit) {
        usbTransport.requestPermission(deviceName) { granted ->
            refreshUsbDevices()
            onResult(granted)
        }
    }

    suspend fun fetchNtripMountpoints(host: String, port: Int, useTls: Boolean): List<NtripMountpoint> {
        val refFix = synchronized(fixesLock) { fixBuffer.lastOrNull() }
        val fallbackLoc = if (refFix == null && hasLocationPermission()) lastKnownSystemCoords() else null
        val refLat = refFix?.latitude ?: fallbackLoc?.first
        val refLon = refFix?.longitude ?: fallbackLoc?.second
        return withContext(Dispatchers.IO) {
            ntripClient.fetchMountpoints(host, port, useTls, refLat, refLon)
        }
    }

    fun updateSettings(transform: (RtkSettings) -> RtkSettings) {
        val prev = _state.value.settings
        val next = transform(prev)
        saveSettings(next)
        _state.update { it.copy(settings = next) }
        if (prev.ntrip != next.ntrip && _state.value.connectionState == RtkConnectionState.CONNECTED) {
            refreshNtripForActiveConnection()
        }
    }

    fun saveCustomProfile(profile: LeverArmProfile) {
        val cleanName = profile.name.trim().ifBlank { "Custom profile" }
        val targetId = profile.id.takeIf { id -> id.startsWith("custom_") }
            ?: "custom_${System.currentTimeMillis()}"
        val saved = profile.copy(id = targetId, name = cleanName)
        updateSettings { cfg ->
            val updatedList = (cfg.savedProfiles.filterNot { it.id == saved.id } + saved)
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            cfg.copy(profile = saved, savedProfiles = updatedList)
        }
    }

    fun deleteCustomProfile(profileId: String) {
        updateSettings { cfg ->
            val remaining = cfg.savedProfiles.filterNot { it.id == profileId }
            val nextActive = if (cfg.profile.id == profileId) LeverArmProfile.PRESETS.first() else cfg.profile
            cfg.copy(profile = nextActive, savedProfiles = remaining)
        }
    }

    fun connect() {
        val cfg = _state.value.settings
        if (cfg.transportMode == RtkTransportMode.OFF) {
            disconnect()
            return
        }
        stopNtrip()
        readerJob?.cancel()
        activeRtcmWriter = null
        _state.update {
            it.copy(
                connectionState = RtkConnectionState.CONNECTING,
                statusMessage = when (cfg.transportMode) {
                    RtkTransportMode.BLUETOOTH_SPP ->
                        "Connecting via Bluetooth to ${cfg.bluetoothName.ifBlank { cfg.bluetoothAddress }.ifBlank { "paired receiver" }}…"
                    RtkTransportMode.BLUETOOTH_BLE ->
                        "Connecting via BLE to ${cfg.bleName.ifBlank { cfg.bleAddress }.ifBlank { "BLE receiver" }}…"
                    RtkTransportMode.USB_SERIAL -> "Connecting via USB-C OTG…"
                    RtkTransportMode.TCP_LAN ->
                        if (cfg.tcpHost.isBlank()) "Enter IP or TCP host" else "Connecting to ${cfg.tcpHost}:${cfg.tcpPort}…"
                    RtkTransportMode.MOCK_LOCATION -> "Listening for Mock Location / external GPS…"
                    RtkTransportMode.OFF -> "Disabled"
                },
            )
        }
        readerJob = scope.launch {
            while (isActive) {
                val activeCfg = _state.value.settings
                try {
                    when (activeCfg.transportMode) {
                        RtkTransportMode.BLUETOOTH_SPP -> runBluetoothSession(activeCfg)
                        RtkTransportMode.BLUETOOTH_BLE -> runBleSession(activeCfg)
                        RtkTransportMode.USB_SERIAL -> runUsbSession(activeCfg)
                        RtkTransportMode.TCP_LAN -> runTcpSession(activeCfg)
                        RtkTransportMode.MOCK_LOCATION -> runMockLocationSession()
                        RtkTransportMode.OFF -> break
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    activeRtcmWriter = null
                    stopNtrip()
                    val msg = e.message?.take(100)?.ifBlank { "Connection error" } ?: "Connection error"
                    _state.update {
                        it.copy(
                            connectionState = RtkConnectionState.ERROR,
                            statusMessage = "$msg · Retrying…",
                            updateRateHz = 0.0,
                        )
                    }
                }
                if (!isActive) break
                delay(2500L)
                _state.update {
                    it.copy(
                        connectionState = RtkConnectionState.CONNECTING,
                        statusMessage = "Reconnecting to GNSS receiver…",
                    )
                }
            }
        }
    }

    fun disconnect() {
        stopNtrip()
        activeRtcmWriter = null
        readerJob?.cancel()
        readerJob = null
        synchronized(fixesLock) {
            fixBuffer.clear()
        }
        _state.update {
            it.copy(
                connectionState = RtkConnectionState.DISCONNECTED,
                statusMessage = "Disconnected",
                latestFix = null,
                updateRateHz = 0.0,
                packetsReceived = 0L,
                hasRecentGst = false,
                ntripState = NtripConnectionState.OFF,
                ntripStatus = "Disabled",
                ntripBytesReceived = 0L,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun runBluetoothSession(cfg: RtkSettings) {
        if (!hasBluetoothPermission()) {
            throw IllegalStateException("Bluetooth permission is required to connect the GNSS receiver.")
        }
        val adapter = bluetoothAdapter() ?: throw IllegalStateException("This device does not have Bluetooth.")
        if (!adapter.isEnabled) throw IllegalStateException("Enable Bluetooth on your phone.")

        val device: BluetoothDevice = resolveBluetoothDevice(adapter, cfg)
            ?: throw IllegalStateException("No Bluetooth receiver selected or paired.")

        runCatching { adapter.cancelDiscovery() }
        val socket = openRfcommSocket(device)
        val writeLock = Any()
        try {
            socket.use { sock ->
                val outStream = sock.outputStream
                activeRtcmWriter = { rtcm ->
                    runCatching {
                        synchronized(writeLock) {
                            outStream.write(rtcm)
                            outStream.flush()
                        }
                        true
                    }.getOrDefault(false)
                }
                _state.update {
                    it.copy(
                        connectionState = RtkConnectionState.CONNECTED,
                        statusMessage = "BT SPP · ${device.name ?: device.address}",
                    )
                }
                refreshNtripForActiveConnection()
                BufferedReader(InputStreamReader(sock.inputStream, Charsets.US_ASCII)).use { reader ->
                    readStreamLines(reader)
                }
            }
        } finally {
            activeRtcmWriter = null
            stopNtrip()
        }
    }

    private suspend fun runBleSession(cfg: RtkSettings) {
        val assembler = NmeaStreamAssembler()
        val counter = AtomicLong(0L)
        try {
            bleTransport.runSession(
                address = cfg.bleAddress,
                onConnected = { label, writer ->
                    activeRtcmWriter = writer
                    _state.update {
                        it.copy(
                            connectionState = RtkConnectionState.CONNECTED,
                            statusMessage = label,
                        )
                    }
                    refreshNtripForActiveConnection()
                },
                onLine = { line -> feedLineToState(line, assembler, counter) },
            )
        } finally {
            activeRtcmWriter = null
            stopNtrip()
        }
    }

    private suspend fun runUsbSession(cfg: RtkSettings) {
        val assembler = NmeaStreamAssembler()
        val counter = AtomicLong(0L)
        try {
            usbTransport.runSession(
                deviceName = cfg.usbDeviceName,
                baudRate = cfg.usbBaudRate,
                onConnected = { label, writer ->
                    activeRtcmWriter = writer
                    _state.update {
                        it.copy(
                            connectionState = RtkConnectionState.CONNECTED,
                            statusMessage = label,
                        )
                    }
                    refreshNtripForActiveConnection()
                },
                onLine = { line -> feedLineToState(line, assembler, counter) },
            )
        } finally {
            activeRtcmWriter = null
            stopNtrip()
        }
    }

    private fun runTcpSession(cfg: RtkSettings) {
        val host = cfg.tcpHost.trim().takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Enter the IP or host of the TCP receiver.")
        val port = cfg.tcpPort.coerceIn(1, 65535)
        val writeLock = Any()
        try {
            Socket().use { sock ->
                sock.soTimeout = 10_000
                sock.connect(InetSocketAddress(host, port), 4500)
                val outStream = sock.getOutputStream()
                activeRtcmWriter = { rtcm ->
                    runCatching {
                        synchronized(writeLock) {
                            outStream.write(rtcm)
                            outStream.flush()
                        }
                        true
                    }.getOrDefault(false)
                }
                _state.update {
                    it.copy(
                        connectionState = RtkConnectionState.CONNECTED,
                        statusMessage = "TCP · $host:$port",
                    )
                }
                refreshNtripForActiveConnection()
                BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII)).use { reader ->
                    readStreamLines(reader)
                }
            }
        } finally {
            activeRtcmWriter = null
            stopNtrip()
        }
    }

    private suspend fun runMockLocationSession() {
        stopNtrip()
        activeRtcmWriter = null
        val counter = AtomicLong(0L)
        mockTransport.runSession(
            onConnected = { label ->
                _state.update {
                    it.copy(
                        connectionState = RtkConnectionState.CONNECTED,
                        statusMessage = label,
                    )
                }
            },
            onStatus = { label ->
                _state.update { it.copy(statusMessage = label) }
            },
            onFix = { fix, hasGst ->
                processIncomingFix(fix, hasGst, counter.incrementAndGet())
            },
        )
    }

    private fun refreshNtripForActiveConnection() {
        val cfg = _state.value.settings
        val supportsRtcm = cfg.transportMode in setOf(
            RtkTransportMode.BLUETOOTH_SPP,
            RtkTransportMode.BLUETOOTH_BLE,
            RtkTransportMode.USB_SERIAL,
            RtkTransportMode.TCP_LAN,
        )
        stopNtrip()
        if (!supportsRtcm || !cfg.ntrip.enabled || cfg.ntrip.host.isBlank() || cfg.ntrip.mountpoint.isBlank()) {
            _state.update {
                it.copy(
                    ntripState = NtripConnectionState.OFF,
                    ntripStatus = if (cfg.ntrip.enabled) "Enter NTRIP server and mountpoint" else "Disabled",
                    ntripBytesReceived = 0L,
                )
            }
            return
        }
        val writerAvailable = activeRtcmWriter != null
        if (!writerAvailable) return

        ntripJob = scope.launch {
            ntripClient.runStream(
                settings = cfg.ntrip,
                ggaProvider = { buildBestEffortGga() },
                onState = { st, msg, bytes ->
                    _state.update {
                        it.copy(
                            ntripState = st,
                            ntripStatus = msg,
                            ntripBytesReceived = bytes,
                        )
                    }
                },
                onRtcmBytes = { rtcm ->
                    activeRtcmWriter?.invoke(rtcm)
                },
            )
        }
    }

    private fun stopNtrip() {
        ntripJob?.cancel()
        ntripJob = null
    }

    private fun buildBestEffortGga(): String? {
        val latest = synchronized(fixesLock) { fixBuffer.lastOrNull() }
        if (latest != null && !(latest.latitude == 0.0 && latest.longitude == 0.0)) {
            return NtripProtocol.buildNmeaGga(
                lat = latest.latitude,
                lon = latest.longitude,
                ellipsoidalAltM = latest.ellipsoidalAltM,
                geoidSepM = latest.geoidSepM,
                wallTimeMs = System.currentTimeMillis(),
            )
        }
        val fallback = if (hasLocationPermission()) lastKnownSystemCoords() else null
        return fallback?.let { (lat, lon, alt) ->
            NtripProtocol.buildNmeaGga(lat, lon, alt, 0.0, System.currentTimeMillis())
        }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnownSystemCoords(): Triple<Double, Double, Double>? {
        if (!hasLocationPermission()) return null
        val mgr = appContext.getSystemService(LocationManager::class.java) ?: return null
        val loc = runCatching { mgr.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            ?: runCatching { mgr.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            ?: return null
        return Triple(loc.latitude, loc.longitude, if (loc.hasAltitude()) loc.altitude else 0.0)
    }

    @SuppressLint("MissingPermission")
    private fun resolveBluetoothDevice(adapter: BluetoothAdapter, cfg: RtkSettings): BluetoothDevice? {
        val bonded = adapter.bondedDevices ?: emptySet()
        if (cfg.bluetoothAddress.isNotBlank()) {
            bonded.firstOrNull { it.address.equals(cfg.bluetoothAddress, ignoreCase = true) }?.let { return it }
            return runCatching { adapter.getRemoteDevice(cfg.bluetoothAddress) }.getOrNull()
        }
        return bonded.firstOrNull { GnssDeviceHeuristics.isLikelyGnssName(it.name ?: "") }
            ?: bonded.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        val secure = runCatching {
            device.createRfcommSocketToServiceRecord(SPP_UUID).apply { connect() }
        }.getOrNull()
        if (secure != null) return secure

        return device.createInsecureRfcommSocketToServiceRecord(SPP_UUID).apply { connect() }
    }

    private fun readStreamLines(reader: BufferedReader) {
        val assembler = NmeaStreamAssembler()
        val counter = AtomicLong(0L)
        while (true) {
            val line = reader.readLine() ?: break
            feedLineToState(line, assembler, counter)
        }
    }

    private fun feedLineToState(line: String, assembler: NmeaStreamAssembler, counter: AtomicLong) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val (fix, hasGst) = assembler.feed(line, nowElapsed, nowWall)
        if (fix != null) {
            processIncomingFix(fix, hasGst, counter.incrementAndGet())
        }
    }

    private fun processIncomingFix(fix: RtkFix, hasGst: Boolean, count: Long) {
        val hz = synchronized(fixesLock) {
            fixBuffer.addLast(fix)
            while (fixBuffer.size > 250) fixBuffer.removeFirst()
            computeRateHz()
        }
        appendTrackSampleIfActive(fix)
        _state.update {
            it.copy(
                connectionState = RtkConnectionState.CONNECTED,
                latestFix = fix,
                updateRateHz = hz,
                packetsReceived = count,
                hasRecentGst = hasGst,
            )
        }
    }

    private fun computeRateHz(): Double {
        if (fixBuffer.size < 2) return 0.0
        val tail = fixBuffer.takeLast(12)
        val dtMs = tail.last().receivedElapsedMs - tail.first().receivedElapsedMs
        if (dtMs <= 0L) return 0.0
        return ((tail.size - 1) * 1000.0 / dtMs.toDouble()).coerceIn(0.0, 50.0)
    }

    fun acquireOrientation() {
        val mgr = sensorManager ?: return
        val sensor = rotationSensor ?: return
        synchronized(orientLock) {
            if (orientClients == 0) {
                mgr.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME)
            }
            orientClients++
        }
    }

    fun releaseOrientation() {
        val mgr = sensorManager ?: return
        synchronized(orientLock) {
            orientClients = (orientClients - 1).coerceAtLeast(0)
            if (orientClients == 0) {
                mgr.unregisterListener(sensorListener)
            }
        }
    }

    fun currentQuaternion(): FloatArray? = synchronized(orientLock) {
        val q = latestQuat ?: return null
        val age = SystemClock.elapsedRealtime() - latestQuatElapsedMs
        if (age > 2000L) null else q.copyOf()
    }

    suspend fun samplePoseAt(
        capturedElapsedMs: Long,
        capturedWallMs: Long,
        quatSnapshot: FloatArray?,
    ): RtkCameraPose? {
        val curState = _state.value
        if (curState.connectionState != RtkConnectionState.CONNECTED && synchronized(fixesLock) { fixBuffer.isEmpty() }) {
            return null
        }
        val settings = curState.settings
        val targetArrival = capturedElapsedMs + settings.profile.latencyCompensationMs
        val deadline = SystemClock.elapsedRealtime() + 240L
        while (SystemClock.elapsedRealtime() < deadline) {
            val latestArrival = synchronized(fixesLock) { fixBuffer.lastOrNull()?.receivedElapsedMs } ?: break
            if (latestArrival >= targetArrival) break
            delay(25L)
        }
        val snapshot = synchronized(fixesLock) { fixBuffer.toList() }
        val fix = LeverArmMath.interpolateFix(
            samples = snapshot,
            targetElapsedMs = capturedElapsedMs,
            latencyCompensationMs = settings.profile.latencyCompensationMs,
        ) ?: return null
        if (fix.fixQuality == RtkFixQuality.NO_FIX) return null

        return LeverArmMath.applyLeverArm(
            fix = fix,
            profile = settings.profile,
            altitudeMode = settings.altitudeMode,
            quat = quatSnapshot ?: currentQuaternion(),
            capturedElapsedMs = capturedElapsedMs,
            capturedWallMs = capturedWallMs,
        )
    }

    fun startVideoTrack(trackFile: File, startElapsedMs: Long) {
        stopVideoTrack()
        synchronized(trackLock) {
            trackFile.parentFile?.mkdirs()
            val writer = trackFile.bufferedWriter(Charsets.UTF_8)
            writer.write("video_time_ms,elapsed_ms,wall_ms,ant_lat,ant_lon,ant_h_ellip,ant_h_ortho,geoid_sep,fix_quality,sats,hdop,sigma_h,sigma_v,qw,qx,qy,qz\n")
            writer.flush()
            activeTrackWriter = writer
            activeTrackStartElapsedMs = startElapsedMs
        }
        val latest = synchronized(fixesLock) { fixBuffer.lastOrNull() }
        if (latest != null) appendTrackSampleIfActive(latest)
    }

    fun stopVideoTrack() {
        synchronized(trackLock) {
            runCatching {
                activeTrackWriter?.flush()
                activeTrackWriter?.close()
            }
            activeTrackWriter = null
        }
    }

    private fun appendTrackSampleIfActive(fix: RtkFix) {
        val latencyMs = _state.value.settings.profile.latencyCompensationMs
        val q = currentQuaternion() ?: floatArrayOf(1f, 0f, 0f, 0f)
        synchronized(trackLock) {
            val w = activeTrackWriter ?: return
            val videoTimeMs = (fix.receivedElapsedMs - activeTrackStartElapsedMs - latencyMs).coerceAtLeast(0L)
            val line = String.format(
                Locale.US,
                "%d,%d,%d,%.9f,%.9f,%.4f,%.4f,%.4f,%d,%d,%.2f,%.4f,%.4f,%.6f,%.6f,%.6f,%.6f\n",
                videoTimeMs,
                fix.receivedElapsedMs,
                fix.receivedWallMs,
                fix.latitude,
                fix.longitude,
                fix.ellipsoidalAltM,
                fix.orthometricAltM,
                fix.geoidSepM,
                fix.fixQuality.nmeaCode,
                fix.satellites,
                fix.hdop,
                fix.horizontalAccuracyM,
                fix.verticalAccuracyM,
                q[0],
                q[1],
                q[2],
                q[3],
            )
            runCatching {
                w.write(line)
                w.flush()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun bluetoothAdapter(): BluetoothAdapter? {
        val mgr = appContext.getSystemService(BluetoothManager::class.java)
        return mgr?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    }

    private fun loadSettings(): RtkSettings {
        val savedProfiles = loadSavedProfiles()
        val presetId = prefs.getString("profile_id", LeverArmProfile.PRESETS.first().id)
            ?: LeverArmProfile.PRESETS.first().id
        val basePreset = (LeverArmProfile.PRESETS + savedProfiles).firstOrNull { it.id == presetId }
            ?: LeverArmProfile.PRESETS.first()
        val customProfile = LeverArmProfile(
            id = basePreset.id,
            name = prefs.getString("profile_name", basePreset.name) ?: basePreset.name,
            antennaAboveLensMm = prefs.getFloat("lever_up_mm", basePreset.antennaAboveLensMm.toFloat()).toDouble(),
            lensRightOfAntennaMm = prefs.getFloat("lever_right_mm", basePreset.lensRightOfAntennaMm.toFloat()).toDouble(),
            lensForwardOfAntennaMm = prefs.getFloat("lever_fwd_mm", basePreset.lensForwardOfAntennaMm.toFloat()).toDouble(),
            latencyCompensationMs = prefs.getLong("latency_ms", basePreset.latencyCompensationMs),
        )
        val transport = runCatching {
            RtkTransportMode.valueOf(prefs.getString("transport", RtkTransportMode.BLUETOOTH_SPP.name)!!)
        }.getOrDefault(RtkTransportMode.BLUETOOTH_SPP)
        val altMode = runCatching {
            RtkAltitudeMode.valueOf(prefs.getString("alt_mode", RtkAltitudeMode.ELLIPSOIDAL.name)!!)
        }.getOrDefault(RtkAltitudeMode.ELLIPSOIDAL)
        val ntrip = NtripSettings(
            enabled = prefs.getBoolean("ntrip_enabled", false),
            host = prefs.getString("ntrip_host", "") ?: "",
            port = prefs.getInt("ntrip_port", 2101).coerceIn(1, 65535),
            mountpoint = prefs.getString("ntrip_mount", "") ?: "",
            username = prefs.getString("ntrip_user", "") ?: "",
            password = prefs.getString("ntrip_pass", "") ?: "",
            useTls = prefs.getBoolean("ntrip_tls", false),
            sendGga = prefs.getBoolean("ntrip_send_gga", true),
        )
        return RtkSettings(
            transportMode = transport,
            bluetoothAddress = prefs.getString("bt_addr", "") ?: "",
            bluetoothName = prefs.getString("bt_name", "") ?: "",
            bleAddress = prefs.getString("ble_addr", "") ?: "",
            bleName = prefs.getString("ble_name", "") ?: "",
            usbDeviceName = prefs.getString("usb_dev", "") ?: "",
            usbBaudRate = prefs.getInt("usb_baud", 115200),
            tcpHost = prefs.getString("tcp_host", "") ?: "",
            tcpPort = prefs.getInt("tcp_port", 9001),
            profile = customProfile,
            savedProfiles = savedProfiles,
            altitudeMode = altMode,
            distanceStepM = prefs.getFloat("dist_step_m", 0.40f).toDouble().coerceIn(0.10, 10.0),
            requireFixForAuto = prefs.getBoolean("require_fix_auto", true),
            ntrip = ntrip,
        )
    }

    private fun saveSettings(s: RtkSettings) {
        val arr = JSONArray()
        for (p in s.savedProfiles) arr.put(p.toJson())
        prefs.edit()
            .putString("transport", s.transportMode.name)
            .putString("bt_addr", s.bluetoothAddress)
            .putString("bt_name", s.bluetoothName)
            .putString("ble_addr", s.bleAddress)
            .putString("ble_name", s.bleName)
            .putString("usb_dev", s.usbDeviceName)
            .putInt("usb_baud", s.usbBaudRate)
            .putString("tcp_host", s.tcpHost)
            .putInt("tcp_port", s.tcpPort)
            .putString("profile_id", s.profile.id)
            .putString("profile_name", s.profile.name)
            .putFloat("lever_up_mm", s.profile.antennaAboveLensMm.toFloat())
            .putFloat("lever_right_mm", s.profile.lensRightOfAntennaMm.toFloat())
            .putFloat("lever_fwd_mm", s.profile.lensForwardOfAntennaMm.toFloat())
            .putLong("latency_ms", s.profile.latencyCompensationMs)
            .putString("saved_profiles_json", arr.toString())
            .putString("alt_mode", s.altitudeMode.name)
            .putFloat("dist_step_m", s.distanceStepM.toFloat())
            .putBoolean("require_fix_auto", s.requireFixForAuto)
            .putBoolean("ntrip_enabled", s.ntrip.enabled)
            .putString("ntrip_host", s.ntrip.host)
            .putInt("ntrip_port", s.ntrip.port)
            .putString("ntrip_mount", s.ntrip.mountpoint)
            .putString("ntrip_user", s.ntrip.username)
            .putString("ntrip_pass", s.ntrip.password)
            .putBoolean("ntrip_tls", s.ntrip.useTls)
            .putBoolean("ntrip_send_gga", s.ntrip.sendGga)
            .apply()
    }

    private fun loadSavedProfiles(): List<LeverArmProfile> {
        val raw = prefs.getString("saved_profiles_json", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { LeverArmProfile.fromJson(it) }?.let { add(it) }
                }
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        fun readVideoTrack(trackFile: File): List<VideoTrackPoint> {
            if (!trackFile.isFile) return emptyList()
            val out = mutableListOf<VideoTrackPoint>()
            trackFile.forEachLine(Charsets.UTF_8) { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("video_time_ms")) return@forEachLine
                val c = line.split(',')
                if (c.size < 17) return@forEachLine
                val videoMs = c[0].toLongOrNull() ?: return@forEachLine
                val elapsedMs = c[1].toLongOrNull() ?: return@forEachLine
                val wallMs = c[2].toLongOrNull() ?: return@forEachLine
                val lat = c[3].toDoubleOrNull() ?: return@forEachLine
                val lon = c[4].toDoubleOrNull() ?: return@forEachLine
                val hEllip = c[5].toDoubleOrNull() ?: return@forEachLine
                val hOrtho = c[6].toDoubleOrNull() ?: return@forEachLine
                val geoidSep = c[7].toDoubleOrNull() ?: 0.0
                val fixQ = RtkFixQuality.fromNmeaCode(c[8].toIntOrNull() ?: 0)
                val sats = c[9].toIntOrNull() ?: 0
                val hdop = c[10].toDoubleOrNull() ?: 1.0
                val sH = c[11].toDoubleOrNull() ?: 0.05
                val sV = c[12].toDoubleOrNull() ?: 0.08
                val q = floatArrayOf(
                    c[13].toFloatOrNull() ?: 1f,
                    c[14].toFloatOrNull() ?: 0f,
                    c[15].toFloatOrNull() ?: 0f,
                    c[16].toFloatOrNull() ?: 0f,
                )
                val fix = RtkFix(
                    latitude = lat,
                    longitude = lon,
                    orthometricAltM = hOrtho,
                    geoidSepM = geoidSep,
                    ellipsoidalAltM = hEllip,
                    fixQuality = fixQ,
                    satellites = sats,
                    hdop = hdop,
                    diffAgeSec = null,
                    sigmaLatM = sH / 1.4142,
                    sigmaLonM = sH / 1.4142,
                    sigmaAltM = sV,
                    horizontalAccuracyM = sH,
                    verticalAccuracyM = sV,
                    utcTimeStr = "",
                    receivedElapsedMs = elapsedMs,
                    receivedWallMs = wallMs,
                )
                out += VideoTrackPoint(videoMs, fix, q)
            }
            return out
        }

        fun interpolateVideoTrack(
            points: List<VideoTrackPoint>,
            videoTimeMs: Long,
            profile: LeverArmProfile,
            altitudeMode: RtkAltitudeMode,
        ): RtkCameraPose? {
            if (points.isEmpty()) return null
            val syntheticFixes = points.map { it.fix.copy(receivedElapsedMs = it.videoTimeMs) }
            val fix = LeverArmMath.interpolateFix(
                samples = syntheticFixes,
                targetElapsedMs = videoTimeMs,
                latencyCompensationMs = 0L,
                maxBracketGapMs = 3000L,
                maxFallbackAgeMs = 2000L,
            ) ?: return null
            if (fix.fixQuality == RtkFixQuality.NO_FIX) return null

            val nearest = points.minByOrNull { kotlin.math.abs(it.videoTimeMs - videoTimeMs) }
            val before = points.lastOrNull { it.videoTimeMs <= videoTimeMs }
            val after = points.firstOrNull { it.videoTimeMs >= videoTimeMs }
            val quat = if (before != null && after != null && after.videoTimeMs > before.videoTimeMs) {
                val u = (videoTimeMs - before.videoTimeMs).toFloat() / (after.videoTimeMs - before.videoTimeMs).toFloat()
                nlerpQuaternion(before.quat, after.quat, u)
            } else {
                nearest?.quat
            }
            return LeverArmMath.applyLeverArm(
                fix = fix,
                profile = profile,
                altitudeMode = altitudeMode,
                quat = quat,
                capturedElapsedMs = fix.receivedElapsedMs,
                capturedWallMs = fix.receivedWallMs,
            )
        }

        private fun nlerpQuaternion(a: FloatArray, b: FloatArray, t: Float): FloatArray {
            val dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]
            val sign = if (dot < 0f) -1f else 1f
            val w = a[0] + (sign * b[0] - a[0]) * t
            val x = a[1] + (sign * b[1] - a[1]) * t
            val y = a[2] + (sign * b[2] - a[2]) * t
            val z = a[3] + (sign * b[3] - a[3]) * t
            val norm = sqrt((w * w + x * x + y * y + z * z).toDouble()).toFloat().coerceAtLeast(1e-6f)
            return floatArrayOf(w / norm, x / norm, y / norm, z / norm)
        }
    }
}
