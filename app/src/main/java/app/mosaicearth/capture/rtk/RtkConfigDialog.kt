package app.mosaicearth.capture.rtk

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SatelliteAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SettingsInputAntenna
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mosaicearth.capture.ui.MosaicBadge
import app.mosaicearth.capture.ui.MosaicCard
import app.mosaicearth.capture.ui.MosaicColors
import app.mosaicearth.capture.ui.MosaicMetricPill
import app.mosaicearth.capture.ui.MosaicSectionTitle
import app.mosaicearth.capture.ui.MosaicSegmentedBar
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun RtkStatusCard(
    rtk: RtkManager,
    onOpenConfig: () -> Unit,
) {
    val state by rtk.state.collectAsStateWithLifecycle()
    val fix = state.latestFix
    val fixColor = rtkFixColor(state)

    val subtitle = if (fix != null) {
        val base = String.format(
            Locale.US,
            "±%.1f cm H · ±%.1f cm V · %d sat · %.1f Hz",
            fix.horizontalAccuracyM * 100.0,
            fix.verticalAccuracyM * 100.0,
            fix.satellites,
            state.updateRateHz,
        )
        if (state.settings.ntrip.enabled && state.ntripState != NtripConnectionState.OFF) {
            "$base · NTRIP ${state.ntripState.label}"
        } else {
            base
        }
    } else {
        val target = when (state.settings.transportMode) {
            RtkTransportMode.OFF -> "Configure a GNSS RTK receiver"
            RtkTransportMode.BLUETOOTH_SPP -> state.settings.bluetoothName.ifBlank { "Bluetooth SPP" }
            RtkTransportMode.BLUETOOTH_BLE -> state.settings.bleName.ifBlank { state.settings.bleAddress }.ifBlank { "Bluetooth BLE" }
            RtkTransportMode.USB_SERIAL -> "USB-C OTG @ ${state.settings.usbBaudRate}"
            RtkTransportMode.TCP_LAN -> state.settings.tcpHost.ifBlank { "Wi-Fi / TCP" }
            RtkTransportMode.MOCK_LOCATION -> "Mock Location"
        }
        "$target · ${state.statusMessage}"
    }

    MosaicCard(highlighted = fix?.fixQuality == RtkFixQuality.RTK_FIX, padding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(fixColor.copy(alpha = 0.16f))
                        .border(1.dp, fixColor.copy(alpha = 0.45f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.SettingsInputAntenna,
                        contentDescription = null,
                        tint = fixColor,
                        modifier = Modifier.size(21.dp),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "GNSS RTK receiver",
                            style = MaterialTheme.typography.titleSmall,
                            color = MosaicColors.TextPrimary,
                        )
                        MosaicBadge(
                            text = fix?.fixQuality?.shortLabel ?: state.connectionState.label.uppercase(),
                            color = fixColor,
                            containerColor = fixColor.copy(alpha = 0.14f),
                        )
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MosaicColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = onOpenConfig,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.height(34.dp),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text("Configure", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RtkConfigDialog(
    rtk: RtkManager,
    onDismiss: () -> Unit,
) {
    val state by rtk.state.collectAsStateWithLifecycle()
    val settings = state.settings
    val scope = rememberCoroutineScope()

    var activeTab by rememberSaveable { mutableIntStateOf(0) }
    var btGranted by remember { mutableStateOf(rtk.hasBluetoothPermission()) }
    var bleScanGranted by remember { mutableStateOf(rtk.hasBleScanPermission()) }
    var locGranted by remember { mutableStateOf(rtk.hasLocationPermission()) }
    var pairedDevices by remember { mutableStateOf(if (btGranted) rtk.pairedDevices() else emptyList()) }

    val btPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        btGranted = ok || rtk.hasBluetoothPermission()
        if (btGranted) pairedDevices = rtk.pairedDevices()
    }
    val blePermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        btGranted = rtk.hasBluetoothPermission()
        bleScanGranted = rtk.hasBleScanPermission()
        if (bleScanGranted) rtk.startBleScan()
    }
    val locPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        locGranted = ok || rtk.hasLocationPermission()
    }

    var tcpHost by remember(settings.tcpHost) { mutableStateOf(settings.tcpHost) }
    var tcpPortText by remember(settings.tcpPort) { mutableStateOf(settings.tcpPort.toString()) }

    var ntripEnabled by remember(settings.ntrip.enabled) { mutableStateOf(settings.ntrip.enabled) }
    var ntripHost by remember(settings.ntrip.host) { mutableStateOf(settings.ntrip.host) }
    var ntripPortText by remember(settings.ntrip.port) { mutableStateOf(settings.ntrip.port.toString()) }
    var ntripMount by remember(settings.ntrip.mountpoint) { mutableStateOf(settings.ntrip.mountpoint) }
    var ntripUser by remember(settings.ntrip.username) { mutableStateOf(settings.ntrip.username) }
    var ntripPass by remember(settings.ntrip.password) { mutableStateOf(settings.ntrip.password) }
    var ntripUseTls by remember(settings.ntrip.useTls) { mutableStateOf(settings.ntrip.useTls) }
    var ntripSendGga by remember(settings.ntrip.sendGga) { mutableStateOf(settings.ntrip.sendGga) }

    var mountpoints by remember { mutableStateOf<List<NtripMountpoint>>(emptyList()) }
    var loadingMountpoints by remember { mutableStateOf(false) }
    var mountpointsError by remember { mutableStateOf<String?>(null) }

    var upMmText by remember(settings.profile.antennaAboveLensMm) {
        mutableStateOf(settings.profile.antennaAboveLensMm.toInt().toString())
    }
    var rightMmText by remember(settings.profile.lensRightOfAntennaMm) {
        mutableStateOf(settings.profile.lensRightOfAntennaMm.toInt().toString())
    }
    var fwdMmText by remember(settings.profile.lensForwardOfAntennaMm) {
        mutableStateOf(settings.profile.lensForwardOfAntennaMm.toInt().toString())
    }
    var latencyMsText by remember(settings.profile.latencyCompensationMs) {
        mutableStateOf(settings.profile.latencyCompensationMs.toString())
    }
    var customProfileName by remember { mutableStateOf("") }
    var distStepText by remember(settings.distanceStepM) {
        mutableStateOf(String.format(Locale.US, "%.2f", settings.distanceStepM))
    }

    LaunchedEffect(settings.transportMode) {
        if (settings.transportMode == RtkTransportMode.USB_SERIAL) {
            rtk.refreshUsbDevices()
        }
    }

    DisposableEffect(Unit) {
        onDispose { rtk.stopBleScan() }
    }

    fun applyEdits(profileId: String = settings.profile.id, profileName: String = settings.profile.name) {
        val up = upMmText.replace(',', '.').toDoubleOrNull()?.coerceIn(-500.0, 2500.0)
            ?: settings.profile.antennaAboveLensMm
        val right = rightMmText.replace(',', '.').toDoubleOrNull()?.coerceIn(-500.0, 500.0)
            ?: settings.profile.lensRightOfAntennaMm
        val fwd = fwdMmText.replace(',', '.').toDoubleOrNull()?.coerceIn(-500.0, 500.0)
            ?: settings.profile.lensForwardOfAntennaMm
        val latency = latencyMsText.toLongOrNull()?.coerceIn(0L, 1000L)
            ?: settings.profile.latencyCompensationMs
        val step = distStepText.replace(',', '.').toDoubleOrNull()?.coerceIn(0.10, 10.0)
            ?: settings.distanceStepM
        val tcpPort = tcpPortText.toIntOrNull()?.coerceIn(1, 65535) ?: settings.tcpPort
        val nPort = ntripPortText.toIntOrNull()?.coerceIn(1, 65535) ?: settings.ntrip.port
        rtk.updateSettings {
            it.copy(
                tcpHost = tcpHost.trim(),
                tcpPort = tcpPort,
                distanceStepM = step,
                profile = it.profile.copy(
                    id = profileId,
                    name = profileName,
                    antennaAboveLensMm = up,
                    lensRightOfAntennaMm = right,
                    lensForwardOfAntennaMm = fwd,
                    latencyCompensationMs = latency,
                ),
                ntrip = NtripSettings(
                    enabled = ntripEnabled,
                    host = ntripHost.trim(),
                    port = nPort,
                    mountpoint = ntripMount.trim(),
                    username = ntripUser.trim(),
                    password = ntripPass,
                    useTls = ntripUseTls,
                    sendGga = ntripSendGga,
                ),
            )
        }
    }

    val fix = state.latestFix
    val fixColor = rtkFixColor(state)

    AlertDialog(
        onDismissRequest = {
            rtk.stopBleScan()
            applyEdits()
            onDismiss()
        },
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.SatelliteAlt, contentDescription = null, tint = MosaicColors.Lime, modifier = Modifier.size(20.dp))
                    Text("External GNSS RTK receiver", fontSize = 17.sp)
                }
                IconButton(
                    onClick = {
                        rtk.stopBleScan()
                        applyEdits()
                        onDismiss()
                    },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = MosaicColors.TextSecondary)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MosaicMetricPill(
                        label = "Fix status",
                        value = fix?.fixQuality?.shortLabel ?: state.connectionState.label,
                        accent = fixColor,
                        modifier = Modifier.weight(1f),
                    )
                    MosaicMetricPill(
                        label = "H / V accuracy",
                        value = if (fix != null) {
                            String.format(Locale.US, "%.1f / %.1f cm", fix.horizontalAccuracyM * 100.0, fix.verticalAccuracyM * 100.0)
                        } else "—",
                        accent = if (fix?.fixQuality == RtkFixQuality.RTK_FIX) MosaicColors.Emerald else MosaicColors.TextSecondary,
                        modifier = Modifier.weight(1f),
                    )
                }

                Text(
                    text = state.statusMessage + if (fix != null) {
                        " · ${fix.satellites} sat · ${String.format(Locale.US, "%.1f Hz", state.updateRateHz)}"
                    } else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MosaicColors.TextSecondary,
                )

                MosaicSegmentedBar(
                    options = listOf(
                        "Connection" to Icons.Default.SettingsInputAntenna,
                        "NTRIP" to Icons.Default.Wifi,
                        "Lever Arm" to Icons.Default.Tune,
                    ),
                    selectedIndex = activeTab,
                    onSelect = { activeTab = it },
                )

                when (activeTab) {
                    0 -> {
                        MosaicSectionTitle("Connection type")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (mode in listOf(
                                RtkTransportMode.BLUETOOTH_SPP,
                                RtkTransportMode.BLUETOOTH_BLE,
                                RtkTransportMode.USB_SERIAL,
                                RtkTransportMode.TCP_LAN,
                                RtkTransportMode.MOCK_LOCATION,
                            )) {
                                val icon = when (mode) {
                                    RtkTransportMode.BLUETOOTH_SPP, RtkTransportMode.BLUETOOTH_BLE -> Icons.Default.Bluetooth
                                    RtkTransportMode.USB_SERIAL -> Icons.Default.Usb
                                    RtkTransportMode.TCP_LAN -> Icons.Default.Wifi
                                    RtkTransportMode.MOCK_LOCATION -> Icons.Default.MyLocation
                                    else -> null
                                }
                                FilterChip(
                                    selected = settings.transportMode == mode,
                                    onClick = {
                                        applyEdits()
                                        rtk.updateSettings { it.copy(transportMode = mode) }
                                        if (mode == RtkTransportMode.USB_SERIAL) rtk.refreshUsbDevices()
                                    },
                                    leadingIcon = icon?.let { ic ->
                                        { Icon(ic, contentDescription = null, modifier = Modifier.size(15.dp)) }
                                    },
                                    label = { Text(mode.shortLabel, fontSize = 11.5.sp) },
                                )
                            }
                        }

                        when (settings.transportMode) {
                            RtkTransportMode.BLUETOOTH_SPP -> {
                                if (!btGranted && Build.VERSION.SDK_INT >= 31) {
                                    OutlinedButton(
                                        onClick = { btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Grant Bluetooth permission")
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("Paired Bluetooth devices", style = MaterialTheme.typography.labelMedium, color = MosaicColors.TextSecondary)
                                        TextButton(
                                            onClick = { pairedDevices = rtk.pairedDevices() },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Refresh", fontSize = 12.sp)
                                        }
                                    }
                                    if (pairedDevices.isEmpty()) {
                                        Text(
                                            text = "No paired Bluetooth devices. Pair the GNSS receiver in Android Bluetooth settings.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MosaicColors.Amber,
                                        )
                                    } else {
                                        for ((name, addr) in pairedDevices) {
                                            val selected = settings.bluetoothAddress.equals(addr, ignoreCase = true) ||
                                                (settings.bluetoothAddress.isBlank() && GnssDeviceHeuristics.isLikelyGnssName(name))
                                            DeviceChoiceRow(
                                                title = name,
                                                subtitle = addr,
                                                selected = selected,
                                                onClick = {
                                                    rtk.updateSettings { it.copy(bluetoothAddress = addr, bluetoothName = name) }
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            RtkTransportMode.BLUETOOTH_BLE -> {
                                if (!bleScanGranted) {
                                    OutlinedButton(
                                        onClick = {
                                            val perms = if (Build.VERSION.SDK_INT >= 31) {
                                                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                                            } else {
                                                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                                            }
                                            blePermLauncher.launch(perms)
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Allow Bluetooth LE scanning")
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { if (state.bleScanning) rtk.stopBleScan() else rtk.startBleScan() },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (state.bleScanning) "Scanning BLE… (tap to stop)" else "Scan for nearby BLE receivers")
                                    }
                                    if (state.bleDevices.isEmpty()) {
                                        Text(
                                            text = if (settings.bleAddress.isNotBlank()) {
                                                "Selected: ${settings.bleName.ifBlank { settings.bleAddress }} (${settings.bleAddress})"
                                            } else {
                                                "Compatible with Nordic UART, u-blox SPS, Reach RX and BLE serial bridges."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MosaicColors.TextSecondary,
                                        )
                                    } else {
                                        for (dev in state.bleDevices.take(8)) {
                                            val selected = settings.bleAddress.equals(dev.address, ignoreCase = true)
                                            DeviceChoiceRow(
                                                title = dev.name,
                                                subtitle = "${dev.address} · ${dev.rssi} dBm",
                                                selected = selected,
                                                onClick = {
                                                    rtk.stopBleScan()
                                                    rtk.updateSettings { it.copy(bleAddress = dev.address, bleName = dev.name) }
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            RtkTransportMode.USB_SERIAL -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("USB-C OTG receivers", style = MaterialTheme.typography.labelMedium, color = MosaicColors.TextSecondary)
                                    TextButton(
                                        onClick = { rtk.refreshUsbDevices() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Detect USB-C", fontSize = 12.sp)
                                    }
                                }
                                if (state.usbDevices.isEmpty()) {
                                    Text(
                                        text = "Connect a GNSS receiver via USB-C OTG cable (CDC-ACM, u-blox ZED-F9P, CP210x, FTDI or CH340).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MosaicColors.Amber,
                                    )
                                } else {
                                    for (usb in state.usbDevices) {
                                        val selected = settings.usbDeviceName == usb.deviceName ||
                                            (settings.usbDeviceName.isBlank() && state.usbDevices.firstOrNull()?.deviceName == usb.deviceName)
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            DeviceChoiceRow(
                                                title = usb.displayName,
                                                subtitle = "${usb.driverName} · VID ${String.format("%04X", usb.vendorId)} PID ${String.format("%04X", usb.productId)}",
                                                selected = selected,
                                                onClick = { rtk.updateSettings { it.copy(usbDeviceName = usb.deviceName) } },
                                            )
                                            if (selected && !usb.hasPermission) {
                                                OutlinedButton(
                                                    onClick = { rtk.requestUsbPermission(usb.deviceName) {} },
                                                    modifier = Modifier.fillMaxWidth(),
                                                ) {
                                                    Text("Allow USB access to ${usb.displayName}")
                                                }
                                            }
                                        }
                                    }
                                }
                                Text("Serial baud rate", style = MaterialTheme.typography.labelSmall, color = MosaicColors.TextSecondary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (baud in UsbSerialProtocol.SUPPORTED_BAUD_RATES) {
                                        FilterChip(
                                            selected = settings.usbBaudRate == baud,
                                            onClick = { rtk.updateSettings { it.copy(usbBaudRate = baud) } },
                                            label = { Text("$baud", fontSize = 11.sp) },
                                        )
                                    }
                                }
                            }

                            RtkTransportMode.TCP_LAN -> {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = tcpHost,
                                        onValueChange = { tcpHost = it },
                                        label = { Text("IP or host (NMEA / LLH)") },
                                        placeholder = { Text("192.168.4.1") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1.7f),
                                    )
                                    OutlinedTextField(
                                        value = tcpPortText,
                                        onValueChange = { tcpPortText = it.filter(Char::isDigit).take(5) },
                                        label = { Text("Port") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }

                            RtkTransportMode.MOCK_LOCATION -> {
                                if (!locGranted) {
                                    OutlinedButton(
                                        onClick = { locPermLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(Icons.Default.MyLocation, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Allow precise location")
                                    }
                                }
                                Text(
                                    text = "Receive RTK position and NMEA sentences from external apps via Android Mock Location (Trimble Mobile Manager, Leica Zeno Connect, Emlid Flow, SW Maps…).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MosaicColors.TextSecondary,
                                )
                            }

                            RtkTransportMode.OFF -> Unit
                        }

                        val active = state.connectionState == RtkConnectionState.CONNECTED ||
                            state.connectionState == RtkConnectionState.CONNECTING
                        Button(
                            onClick = {
                                applyEdits()
                                if (active) rtk.disconnect() else rtk.connect()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (active) MosaicColors.Danger else MosaicColors.Lime,
                                contentColor = if (active) Color.White else MosaicColors.OnLime,
                            ),
                        ) {
                            Text(
                                text = if (active) "Disconnect receiver" else "Connect receiver now",
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    1 -> {
                        Text(
                            text = "Send RTCM3 differential corrections directly to the receiver (ideal for u-blox ZED-F9P, LC29H or USB-C / Bluetooth receivers without an internal NTRIP client).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MosaicColors.TextSecondary,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Built-in NTRIP client", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = state.ntripStatus,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when (state.ntripState) {
                                        NtripConnectionState.CONNECTED -> MosaicColors.Emerald
                                        NtripConnectionState.ERROR -> MosaicColors.Danger
                                        NtripConnectionState.CONNECTING -> MosaicColors.Amber
                                        NtripConnectionState.OFF -> MosaicColors.TextMuted
                                    },
                                )
                            }
                            Switch(
                                checked = ntripEnabled,
                                onCheckedChange = { v ->
                                    ntripEnabled = v
                                    applyEdits()
                                },
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = ntripHost,
                                onValueChange = { ntripHost = it },
                                label = { Text("Server / caster") },
                                placeholder = { Text("ntrip.icgc.cat") },
                                singleLine = true,
                                modifier = Modifier.weight(1.8f),
                            )
                            OutlinedTextField(
                                value = ntripPortText,
                                onValueChange = { ntripPortText = it.filter(Char::isDigit).take(5) },
                                label = { Text("Port") },
                                singleLine = true,
                                modifier = Modifier.weight(0.9f),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                enabled = !loadingMountpoints && ntripHost.isNotBlank(),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    loadingMountpoints = true
                                    mountpointsError = null
                                    val port = ntripPortText.toIntOrNull()?.coerceIn(1, 65535) ?: 2101
                                    scope.launch {
                                        try {
                                            mountpoints = rtk.fetchNtripMountpoints(ntripHost, port, ntripUseTls)
                                            if (mountpoints.isEmpty()) mountpointsError = "No mountpoints found in the sourcetable."
                                        } catch (e: Exception) {
                                            mountpointsError = e.message ?: "Could not load the sourcetable."
                                        } finally {
                                            loadingMountpoints = false
                                        }
                                    }
                                },
                            ) {
                                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (loadingMountpoints) "Loading…" else "Find mountpoints")
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("TLS", style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.width(4.dp))
                                Switch(checked = ntripUseTls, onCheckedChange = { ntripUseTls = it })
                            }
                        }

                        if (mountpointsError != null) {
                            Text(mountpointsError!!, style = MaterialTheme.typography.bodySmall, color = MosaicColors.Amber)
                        }

                        if (mountpoints.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 150.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(1.dp, MosaicColors.BorderSubtle, RoundedCornerShape(8.dp))
                                    .verticalScroll(rememberScrollState())
                                    .padding(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                for (mp in mountpoints.take(25)) {
                                    val distStr = mp.distanceKm?.let { String.format(Locale.US, " · %.1f km", it) }.orEmpty()
                                    val vrsTag = if (mp.nmeaRequired) " · VRS" else ""
                                    DeviceChoiceRow(
                                        title = mp.name,
                                        subtitle = "${mp.format.ifBlank { "RTCM" }} · ${mp.navSystem}$vrsTag$distStr",
                                        selected = ntripMount.equals(mp.name, ignoreCase = true),
                                        onClick = {
                                            ntripMount = mp.name
                                            if (mp.nmeaRequired) ntripSendGga = true
                                        },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = ntripMount,
                            onValueChange = { ntripMount = it },
                            label = { Text("Mountpoint") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = ntripUser,
                                onValueChange = { ntripUser = it },
                                label = { Text("Username") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = ntripPass,
                                onValueChange = { ntripPass = it },
                                label = { Text("Password") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Send periodic NMEA GGA (VRS)", style = MaterialTheme.typography.bodySmall)
                            Switch(checked = ntripSendGga, onCheckedChange = { ntripSendGga = it })
                        }
                    }

                    2 -> {
                        MosaicSectionTitle("Lever arm profile (antenna ↔ camera lens)")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (preset in LeverArmProfile.PRESETS) {
                                FilterChip(
                                    selected = settings.profile.id == preset.id,
                                    onClick = {
                                        upMmText = preset.antennaAboveLensMm.toInt().toString()
                                        rightMmText = preset.lensRightOfAntennaMm.toInt().toString()
                                        fwdMmText = preset.lensForwardOfAntennaMm.toInt().toString()
                                        latencyMsText = preset.latencyCompensationMs.toString()
                                        applyEdits(preset.id, preset.name)
                                    },
                                    label = { Text(preset.name, fontSize = 11.5.sp) },
                                )
                            }
                            for (custom in settings.savedProfiles) {
                                FilterChip(
                                    selected = settings.profile.id == custom.id,
                                    onClick = {
                                        upMmText = custom.antennaAboveLensMm.toInt().toString()
                                        rightMmText = custom.lensRightOfAntennaMm.toInt().toString()
                                        fwdMmText = custom.lensForwardOfAntennaMm.toInt().toString()
                                        latencyMsText = custom.latencyCompensationMs.toString()
                                        applyEdits(custom.id, custom.name)
                                    },
                                    label = { Text(custom.name, fontSize = 11.5.sp) },
                                    trailingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Delete profile",
                                            modifier = Modifier
                                                .size(15.dp)
                                                .clickable { rtk.deleteCustomProfile(custom.id) },
                                        )
                                    },
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = upMmText,
                                onValueChange = { upMmText = it },
                                label = { Text("Height mm") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = rightMmText,
                                onValueChange = { rightMmText = it },
                                label = { Text("Lateral mm") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = fwdMmText,
                                onValueChange = { fwdMmText = it },
                                label = { Text("Depth mm") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = latencyMsText,
                                onValueChange = { latencyMsText = it.filter(Char::isDigit).take(4) },
                                label = { Text("Latency (ms)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = customProfileName,
                                onValueChange = { customProfileName = it.take(40) },
                                label = { Text("New profile name") },
                                placeholder = { Text("My phone") },
                                singleLine = true,
                                modifier = Modifier.weight(1.6f),
                            )
                            IconButton(
                                onClick = {
                                    val up = upMmText.replace(',', '.').toDoubleOrNull()?.coerceIn(-500.0, 2500.0) ?: 0.0
                                    val right = rightMmText.replace(',', '.').toDoubleOrNull()?.coerceIn(-500.0, 500.0) ?: 0.0
                                    val fwd = fwdMmText.replace(',', '.').toDoubleOrNull()?.coerceIn(-500.0, 500.0) ?: 0.0
                                    val lat = latencyMsText.toLongOrNull()?.coerceIn(0L, 1000L) ?: 80L
                                    val label = customProfileName.trim().ifBlank { "Profile ${up.toInt()}/${fwd.toInt()} mm" }
                                    rtk.saveCustomProfile(
                                        LeverArmProfile(
                                            id = "custom_${System.currentTimeMillis()}",
                                            name = label,
                                            antennaAboveLensMm = up,
                                            lensRightOfAntennaMm = right,
                                            lensForwardOfAntennaMm = fwd,
                                            latencyCompensationMs = lat,
                                        )
                                    )
                                    customProfileName = ""
                                },
                            ) {
                                Icon(Icons.Default.Save, contentDescription = "Save profile", tint = MosaicColors.Lime)
                            }
                        }

                        MosaicSectionTitle("Vertical datum and RTK shutter")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (mode in RtkAltitudeMode.entries) {
                                FilterChip(
                                    selected = settings.altitudeMode == mode,
                                    onClick = { rtk.updateSettings { it.copy(altitudeMode = mode) } },
                                    label = { Text(mode.label, fontSize = 11.5.sp) },
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = distStepText,
                                onValueChange = { distStepText = it },
                                label = { Text("Auto step (m)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Row(
                                modifier = Modifier.weight(1.4f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("Only with FIX", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = settings.requireFixForAuto,
                                    onCheckedChange = { v -> rtk.updateSettings { it.copy(requireFixForAuto = v) } },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    rtk.stopBleScan()
                    applyEdits()
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MosaicColors.Lime,
                    contentColor = MosaicColors.OnLime,
                ),
            ) { Text("Save and close", fontWeight = FontWeight.Bold) }
        },
    )
}

@Composable
private fun DeviceChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) MosaicColors.LimeContainer else MosaicColors.InputBg)
            .border(1.dp, if (selected) MosaicColors.Lime else MosaicColors.BorderSubtle, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MosaicColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) {
            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MosaicColors.Lime, modifier = Modifier.size(18.dp))
        }
    }
}

fun rtkFixColor(state: RtkUiState): Color {
    val fix = state.latestFix
    if (state.connectionState == RtkConnectionState.ERROR) return MosaicColors.Danger
    if (state.connectionState != RtkConnectionState.CONNECTED || fix == null) return MosaicColors.TextMuted
    return when (fix.fixQuality) {
        RtkFixQuality.RTK_FIX -> MosaicColors.Emerald
        RtkFixQuality.RTK_FLOAT -> MosaicColors.Amber
        RtkFixQuality.DGPS, RtkFixQuality.PPS -> MosaicColors.Sky
        RtkFixQuality.SINGLE, RtkFixQuality.ESTIMATED -> MosaicColors.Amber
        RtkFixQuality.NO_FIX -> MosaicColors.Danger
    }
}
