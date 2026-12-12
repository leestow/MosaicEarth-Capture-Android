package app.mosaicearth.capture.rtk

import org.json.JSONObject
import java.util.Locale

enum class RtkFixQuality(val nmeaCode: Int, val label: String, val shortLabel: String) {
    NO_FIX(0, "No GNSS fix", "NO FIX"),
    SINGLE(1, "Autonomous (SINGLE)", "SINGLE"),
    DGPS(2, "Differential (DGPS)", "DGPS"),
    PPS(3, "PPS", "PPS"),
    RTK_FIX(4, "RTK FIX (centimeter-level)", "RTK FIX"),
    RTK_FLOAT(5, "RTK FLOAT", "FLOAT"),
    ESTIMATEDED(6, "Estimated (DR)", "ESTIMATED");

    val isRtkFixed: Boolean get() = this == RTK_FIX
    val isRtkFloatOrFixed: Boolean get() = this == RTK_FIX || this == RTK_FLOAT

    companion object {
        fun fromNmeaCode(code: Int): RtkFixQuality =
            entries.firstOrNull { it.nmeaCode == code } ?: SINGLE

        /** Emlid Reach / RTKLIB LLH format quality codes: 1=FIX, 2=FLOAT, 4=DGPS, 5=SINGLE. */
        fun fromLlhQuality(code: Int): RtkFixQuality = when (code) {
            1 -> RTK_FIX
            2 -> RTK_FLOAT
            4 -> DGPS
            5 -> SINGLE
            else -> NO_FIX
        }
    }
}

enum class RtkAltitudeMode(val label: String, val crsTag: String) {
    ELLIPSOIDAL("Ellipsoidal (WGS84/ETRS89)", "EPSG:4979"),
    ORTHOMETRIC("Orthometric (MSL geoid)", "UNKNOWN_MSL"),
}

enum class RtkTransportMode(val label: String, val shortLabel: String) {
    OFF("Disabled", "Off"),
    BLUETOOTH_SPP("Bluetooth SPP", "BT SPP"),
    BLUETOOTH_BLE("Bluetooth BLE", "BT BLE"),
    USB_SERIAL("USB-C Serial", "USB-C"),
    TCP_LAN("Wi-Fi / TCP", "TCP"),
    MOCK_LOCATION("Mock Location", "Mock Loc"),
}

enum class RtkConnectionState(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting…"),
    CONNECTED("Connected"),
    ERROR("Connection error"),
}

enum class NtripConnectionState(val label: String) {
    OFF("Disabled"),
    CONNECTING("Connecting…"),
    CONNECTED("Active"),
    ERROR("Error"),
}

data class NtripSettings(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 2101,
    val mountpoint: String = "",
    val username: String = "",
    val password: String = "",
    val useTls: Boolean = false,
    val sendGga: Boolean = true,
)

data class NtripMountpoint(
    val name: String,
    val identifier: String,
    val format: String,
    val navSystem: String,
    val country: String,
    val latitude: Double?,
    val longitude: Double?,
    val nmeaRequired: Boolean,
    val distanceKm: Double? = null,
)

data class BleDiscoveredDevice(
    val name: String,
    val address: String,
    val rssi: Int,
)

data class UsbSerialDeviceInfo(
    val deviceName: String,
    val displayName: String,
    val driverName: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
)

/**
 * Physical 3D lever-arm offset between the GNSS antenna phase center and the camera optical center,
 * expressed in Android portrait phone coordinates relative to the antenna:
 *  - [antennaAboveLensMm]: vertical distance from camera optical axis up to antenna phase center (camera is -Y_body).
 *  - [lensRightOfAntennaMm]: lateral offset (+X_body right when viewing screen).
 *  - [lensForwardOfAntennaMm]: depth offset from antenna phase center toward rear camera lens (-Z_body).
 */
data class LeverArmProfile(
    val id: String,
    val name: String,
    val antennaAboveLensMm: Double,
    val lensRightOfAntennaMm: Double,
    val lensForwardOfAntennaMm: Double,
    val latencyCompensationMs: Long = 80L,
) {
    val bodyOffsetXMetres: Double get() = lensRightOfAntennaMm / 1000.0
    val bodyOffsetYMetres: Double get() = -antennaAboveLensMm / 1000.0
    val bodyOffsetZMetres: Double get() = -lensForwardOfAntennaMm / 1000.0

    val isZeroOffset: Boolean
        get() = antennaAboveLensMm == 0.0 && lensRightOfAntennaMm == 0.0 && lensForwardOfAntennaMm == 0.0

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("antennaAboveLensMm", antennaAboveLensMm)
        .put("lensRightOfAntennaMm", lensRightOfAntennaMm)
        .put("lensForwardOfAntennaMm", lensForwardOfAntennaMm)
        .put("latencyCompensationMs", latencyCompensationMs)

    companion object {
        val PRESETS = listOf(
            LeverArmProfile(
                id = "compact_top_mount",
                name = "Top mount (135 / 35 mm)",
                antennaAboveLensMm = 135.0,
                lensRightOfAntennaMm = 0.0,
                lensForwardOfAntennaMm = 35.0,
                latencyCompensationMs = 80L,
            ),
            LeverArmProfile(
                id = "survey_pole",
                name = "Survey pole (350 / 40 mm)",
                antennaAboveLensMm = 350.0,
                lensRightOfAntennaMm = 0.0,
                lensForwardOfAntennaMm = 40.0,
                latencyCompensationMs = 80L,
            ),
            LeverArmProfile(
                id = "antenna_only",
                name = "No offset (0, 0, 0)",
                antennaAboveLensMm = 0.0,
                lensRightOfAntennaMm = 0.0,
                lensForwardOfAntennaMm = 0.0,
                latencyCompensationMs = 80L,
            ),
            LeverArmProfile(
                id = "hax1_z60u_18mm",
                name = "HaX 1 · Z60U (18 mm)",
                antennaAboveLensMm = 135.0,
                lensRightOfAntennaMm = 0.0,
                lensForwardOfAntennaMm = 35.0,
                latencyCompensationMs = 80L,
            ),
        )

        fun fromJson(obj: JSONObject): LeverArmProfile? = runCatching {
            val id = obj.optString("id").trim().ifBlank { return null }
            val name = obj.optString("name").trim().ifBlank { return null }
            val up = obj.getDouble("antennaAboveLensMm").takeIf { it.isFinite() } ?: return null
            val right = obj.getDouble("lensRightOfAntennaMm").takeIf { it.isFinite() } ?: return null
            val fwd = obj.getDouble("lensForwardOfAntennaMm").takeIf { it.isFinite() } ?: return null
            val lat = obj.optLong("latencyCompensationMs", 80L).coerceIn(0L, 1000L)
            LeverArmProfile(
                id = id,
                name = name,
                antennaAboveLensMm = up.coerceIn(-500.0, 2500.0),
                lensRightOfAntennaMm = right.coerceIn(-500.0, 500.0),
                lensForwardOfAntennaMm = fwd.coerceIn(-500.0, 500.0),
                latencyCompensationMs = lat,
            )
        }.getOrNull()
    }
}

data class RtkFix(
    val latitude: Double,
    val longitude: Double,
    val orthometricAltM: Double,
    val geoidSepM: Double,
    val ellipsoidalAltM: Double,
    val fixQuality: RtkFixQuality,
    val satellites: Int,
    val hdop: Double,
    val diffAgeSec: Double?,
    val sigmaLatM: Double,
    val sigmaLonM: Double,
    val sigmaAltM: Double,
    val horizontalAccuracyM: Double,
    val verticalAccuracyM: Double,
    val utcTimeStr: String,
    val receivedElapsedMs: Long,
    val receivedWallMs: Long,
)

data class RtkCameraPose(
    val cameraLatitude: Double,
    val cameraLongitude: Double,
    val cameraAltitudeM: Double,
    val antennaLatitude: Double,
    val antennaLongitude: Double,
    val antennaEllipsoidalAltM: Double,
    val antennaOrthometricAltM: Double,
    val fixQuality: RtkFixQuality,
    val horzAccuracyM: Double,
    val vertAccuracyM: Double,
    val satellites: Int,
    val quatW: Float,
    val quatX: Float,
    val quatY: Float,
    val quatZ: Float,
    val yawDeg: Double,
    val pitchDeg: Double,
    val rollDeg: Double,
    val leverArmApplied: Boolean,
    val profileName: String,
    val leverUpMm: Double,
    val leverRightMm: Double,
    val leverFwdMm: Double,
    val altitudeMode: RtkAltitudeMode,
    val capturedElapsedMs: Long,
    val capturedWallMs: Long,
) {
    fun formatAccuracyBadge(): String {
        val cm = horzAccuracyM * 100.0
        val errStr = if (cm < 10.0) {
            String.format(Locale.US, "±%.1f cm", cm)
        } else if (horzAccuracyM < 1.0) {
            String.format(Locale.US, "±%.0f cm", cm)
        } else {
            String.format(Locale.US, "±%.2f m", horzAccuracyM)
        }
        return "${fixQuality.shortLabel} · $errStr"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("cameraLatitude", cameraLatitude)
        .put("cameraLongitude", cameraLongitude)
        .put("cameraAltitudeM", cameraAltitudeM)
        .put("antennaLatitude", antennaLatitude)
        .put("antennaLongitude", antennaLongitude)
        .put("antennaEllipsoidalAltM", antennaEllipsoidalAltM)
        .put("antennaOrthometricAltM", antennaOrthometricAltM)
        .put("fixQuality", fixQuality.nmeaCode)
        .put("horzAccuracyM", horzAccuracyM)
        .put("vertAccuracyM", vertAccuracyM)
        .put("satellites", satellites)
        .put("quatW", quatW.toDouble())
        .put("quatX", quatX.toDouble())
        .put("quatY", quatY.toDouble())
        .put("quatZ", quatZ.toDouble())
        .put("yawDeg", yawDeg)
        .put("pitchDeg", pitchDeg)
        .put("rollDeg", rollDeg)
        .put("leverArmApplied", leverArmApplied)
        .put("profileName", profileName)
        .put("leverUpMm", leverUpMm)
        .put("leverRightMm", leverRightMm)
        .put("leverFwdMm", leverFwdMm)
        .put("altitudeMode", altitudeMode.name)
        .put("capturedElapsedMs", capturedElapsedMs)
        .put("capturedWallMs", capturedWallMs)

    companion object {
        fun fromJson(obj: JSONObject): RtkCameraPose? = runCatching {
            RtkCameraPose(
                cameraLatitude = obj.getDouble("cameraLatitude"),
                cameraLongitude = obj.getDouble("cameraLongitude"),
                cameraAltitudeM = obj.getDouble("cameraAltitudeM"),
                antennaLatitude = obj.getDouble("antennaLatitude"),
                antennaLongitude = obj.getDouble("antennaLongitude"),
                antennaEllipsoidalAltM = obj.getDouble("antennaEllipsoidalAltM"),
                antennaOrthometricAltM = obj.getDouble("antennaOrthometricAltM"),
                fixQuality = RtkFixQuality.fromNmeaCode(obj.getInt("fixQuality")),
                horzAccuracyM = obj.getDouble("horzAccuracyM"),
                vertAccuracyM = obj.getDouble("vertAccuracyM"),
                satellites = obj.optInt("satellites", 0),
                quatW = obj.optDouble("quatW", 1.0).toFloat(),
                quatX = obj.optDouble("quatX", 0.0).toFloat(),
                quatY = obj.optDouble("quatY", 0.0).toFloat(),
                quatZ = obj.optDouble("quatZ", 0.0).toFloat(),
                yawDeg = obj.optDouble("yawDeg", 0.0),
                pitchDeg = obj.optDouble("pitchDeg", 0.0),
                rollDeg = obj.optDouble("rollDeg", 0.0),
                leverArmApplied = obj.optBoolean("leverArmApplied", false),
                profileName = obj.optString("profileName", ""),
                leverUpMm = obj.optDouble("leverUpMm", 0.0),
                leverRightMm = obj.optDouble("leverRightMm", 0.0),
                leverFwdMm = obj.optDouble("leverFwdMm", 0.0),
                altitudeMode = runCatching {
                    RtkAltitudeMode.valueOf(obj.optString("altitudeMode", RtkAltitudeMode.ELLIPSOIDAL.name))
                }.getOrDefault(RtkAltitudeMode.ELLIPSOIDAL),
                capturedElapsedMs = obj.optLong("capturedElapsedMs", 0L),
                capturedWallMs = obj.optLong("capturedWallMs", 0L),
            )
        }.getOrNull()
    }
}

data class RtkSettings(
    val transportMode: RtkTransportMode = RtkTransportMode.BLUETOOTH_SPP,
    val bluetoothAddress: String = "",
    val bluetoothName: String = "",
    val bleAddress: String = "",
    val bleName: String = "",
    val usbDeviceName: String = "",
    val usbBaudRate: Int = 115200,
    val tcpHost: String = "",
    val tcpPort: Int = 9001,
    val profile: LeverArmProfile = LeverArmProfile.PRESETS.first(),
    val savedProfiles: List<LeverArmProfile> = emptyList(),
    val altitudeMode: RtkAltitudeMode = RtkAltitudeMode.ELLIPSOIDAL,
    val distanceStepM: Double = 0.40,
    val requireFixForAuto: Boolean = true,
    val ntrip: NtripSettings = NtripSettings(),
)

data class RtkUiState(
    val settings: RtkSettings = RtkSettings(),
    val connectionState: RtkConnectionState = RtkConnectionState.DISCONNECTED,
    val statusMessage: String = "Disconnected",
    val latestFix: RtkFix? = null,
    val updateRateHz: Double = 0.0,
    val packetsReceived: Long = 0L,
    val hasRecentGst: Boolean = false,
    val ntripState: NtripConnectionState = NtripConnectionState.OFF,
    val ntripStatus: String = "Disabled",
    val ntripBytesReceived: Long = 0L,
    val bleScanning: Boolean = false,
    val bleDevices: List<BleDiscoveredDevice> = emptyList(),
    val usbDevices: List<UsbSerialDeviceInfo> = emptyList(),
) {
    val isLive: Boolean
        get() = connectionState == RtkConnectionState.CONNECTED && latestFix != null
}
