package app.mosaicearth.capture.rtk

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

object MockLocationMapper {
    data class RawLocationSample(
        val lat: Double,
        val lon: Double,
        val altM: Double,
        val hasAlt: Boolean,
        val horzAccM: Double?,
        val vertAccM: Double?,
        val isMock: Boolean,
        val explicitFixQuality: Int?,
        val satellites: Int?,
        val geoidSepM: Double?,
        val orthoAltM: Double?,
        val elapsedMs: Long,
        val wallMs: Long,
    )

    fun toRtkFix(sample: RawLocationSample): RtkFix {
        val hAcc = (sample.horzAccM ?: 5.0).takeIf { it.isFinite() && it > 0.0 } ?: 5.0
        val vAcc = (sample.vertAccM ?: (hAcc * 1.6)).takeIf { it.isFinite() && it > 0.0 } ?: (hAcc * 1.6)
        val fixQuality = when {
            sample.explicitFixQuality != null && sample.explicitFixQuality in 0..6 ->
                RtkFixQuality.fromNmeaCode(sample.explicitFixQuality)
            sample.isMock -> when {
                hAcc <= 0.05 -> RtkFixQuality.RTK_FIX
                hAcc <= 0.40 -> RtkFixQuality.RTK_FLOAT
                hAcc <= 1.50 -> RtkFixQuality.DGPS
                else -> RtkFixQuality.SINGLE
            }
            // Never allow internal non-mock phone GPS to report synthetic RTK FIX/FLOAT
            else -> RtkFixQuality.SINGLE
        }
        val ellipAlt = if (sample.hasAlt && sample.altM.isFinite()) sample.altM else 0.0
        val geoidSep = sample.geoidSepM?.takeIf { it.isFinite() } ?: 0.0
        val orthoAlt = sample.orthoAltM?.takeIf { it.isFinite() } ?: (ellipAlt - geoidSep)
        val sigmaXY = hAcc / 1.41421356
        return RtkFix(
            latitude = sample.lat,
            longitude = sample.lon,
            orthometricAltM = orthoAlt,
            geoidSepM = geoidSep,
            ellipsoidalAltM = ellipAlt,
            fixQuality = fixQuality,
            satellites = (sample.satellites ?: 0).coerceAtLeast(0),
            hdop = (hAcc / 0.5).coerceIn(0.4, 99.0),
            diffAgeSec = null,
            sigmaLatM = sigmaXY,
            sigmaLonM = sigmaXY,
            sigmaAltM = vAcc,
            horizontalAccuracyM = hAcc,
            verticalAccuracyM = vAcc,
            utcTimeStr = "",
            receivedElapsedMs = sample.elapsedMs,
            receivedWallMs = sample.wallMs,
        )
    }
}

class MockLocationRtkTransport(private val context: Context) {
    private val locationManager = context.getSystemService(LocationManager::class.java)

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun runSession(
        onConnected: (String) -> Unit,
        onStatus: (String) -> Unit,
        onFix: (RtkFix, Boolean) -> Unit,
    ) {
        if (!hasLocationPermission()) {
            throw IllegalStateException("Precise location permission is required to read Mock Location / external GPS.")
        }
        val mgr = locationManager ?: throw IllegalStateException("Location service unavailable.")
        if (!mgr.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            throw IllegalStateException("Enable location (GPS) in Android settings.")
        }

        val assembler = NmeaStreamAssembler()
        val mainHandler = Handler(Looper.getMainLooper())
        val nmeaExecutor = Executors.newSingleThreadExecutor()
        val endSignal = CompletableDeferred<Throwable?>()
        val lastNmeaElapsedMs = AtomicLong(0L)

        val nmeaListener = OnNmeaMessageListener { message, _ ->
            val nowEl = SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()
            val (fix, hasGst) = assembler.feed(message, nowEl, nowWall)
            if (fix != null) {
                lastNmeaElapsedMs.set(nowEl)
                onFix(fix, hasGst)
            }
        }

        val locListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val nowEl = SystemClock.elapsedRealtime()
                if (nowEl - lastNmeaElapsedMs.get() < 3000L) return
                val isMock = isLocationMock(location)
                onStatus(
                    if (isMock) "Mock Location active"
                    else "Internal GPS (enable Mock Location in the receiver app)"
                )
                val extras: Bundle? = location.extras
                val explicitQ = extractFixQuality(extras)
                val sats = extractInt(extras, "satellites", "satCount", "sats")
                val geoidSep = extractDouble(extras, "geoidSeparation", "geoidHeight", "undulation")
                val ortho = extractDouble(extras, "orthometricAltitude", "mslAltitude")
                val vAcc = if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble() else extractDouble(extras, "verticalAccuracy", "rms_v")
                val hAcc = if (location.hasAccuracy()) location.accuracy.toDouble() else null
                val sample = MockLocationMapper.RawLocationSample(
                    lat = location.latitude,
                    lon = location.longitude,
                    altM = location.altitude,
                    hasAlt = location.hasAltitude(),
                    horzAccM = hAcc,
                    vertAccM = vAcc,
                    isMock = isMock,
                    explicitFixQuality = explicitQ,
                    satellites = sats,
                    geoidSepM = geoidSep,
                    orthoAltM = ortho,
                    elapsedMs = nowEl,
                    wallMs = if (location.time > 0L) location.time else System.currentTimeMillis(),
                )
                onFix(MockLocationMapper.toRtkFix(sample), vAcc != null)
            }

            override fun onProviderDisabled(provider: String) {
                if (provider == LocationManager.GPS_PROVIDER) {
                    endSignal.complete(IllegalStateException("Location provider disabled."))
                }
            }

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }

        mainHandler.post {
            runCatching {
                mgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 150L, 0f, locListener, Looper.getMainLooper())
                if (Build.VERSION.SDK_INT >= 30) {
                    mgr.addNmeaListener(nmeaExecutor, nmeaListener)
                } else {
                    @Suppress("DEPRECATION")
                    mgr.addNmeaListener(nmeaListener, mainHandler)
                }
                onConnected("Mock Location / Sistema Android")
            }.onFailure { err ->
                endSignal.complete(err)
            }
        }

        try {
            val err = endSignal.await()
            if (err != null) throw err
        } finally {
            mainHandler.post {
                runCatching { mgr.removeUpdates(locListener) }
                runCatching { mgr.removeNmeaListener(nmeaListener) }
            }
            nmeaExecutor.shutdown()
        }
    }

    private fun isLocationMock(loc: Location): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            loc.isMock
        } else {
            @Suppress("DEPRECATION")
            loc.isFromMockProvider
        }
    }

    private fun extractFixQuality(extras: Bundle?): Int? {
        if (extras == null) return null
        val keys = listOf("fixType", "fixQuality", "rtkStatus", "gpsQuality")
        for (k in keys) {
            if (!extras.containsKey(k)) continue
            val raw = @Suppress("DEPRECATION") extras.get(k)
            when (raw) {
                is Int -> return raw
                is String -> raw.toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun extractInt(extras: Bundle?, vararg keys: String): Int? {
        if (extras == null) return null
        for (k in keys) {
            if (extras.containsKey(k)) {
                val raw = @Suppress("DEPRECATION") extras.get(k)
                when (raw) {
                    is Int -> return raw
                    is String -> raw.toIntOrNull()?.let { return it }
                }
            }
        }
        return null
    }

    private fun extractDouble(extras: Bundle?, vararg keys: String): Double? {
        if (extras == null) return null
        for (k in keys) {
            if (extras.containsKey(k)) {
                val raw = @Suppress("DEPRECATION") extras.get(k)
                when (raw) {
                    is Double -> return raw
                    is Float -> return raw.toDouble()
                    is String -> raw.toDoubleOrNull()?.let { return it }
                }
            }
        }
        return null
    }
}
