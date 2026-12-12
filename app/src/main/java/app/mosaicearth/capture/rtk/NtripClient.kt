package app.mosaicearth.capture.rtk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

enum class NtripResponseKind {
    OK_STREAM,
    SOURCETABLE,
    UNAUTHORIZED,
    NOT_FOUND,
    ERROR,
}

object NtripProtocol {
    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encodeBase64(input: ByteArray): String {
        if (input.isEmpty()) return ""
        val out = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val has1 = i + 1 < input.size
            val has2 = i + 2 < input.size
            val b1 = if (has1) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) input[i + 2].toInt() and 0xFF else 0
            val triplet = (b0 shl 16) or (b1 shl 8) or b2
            out.append(B64_ALPHABET[(triplet ushr 18) and 0x3F])
            out.append(B64_ALPHABET[(triplet ushr 12) and 0x3F])
            out.append(if (has1) B64_ALPHABET[(triplet ushr 6) and 0x3F] else '=')
            out.append(if (has2) B64_ALPHABET[triplet and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun buildSourcetableRequest(host: String, port: Int): String = buildString {
        append("GET / HTTP/1.0\r\n")
        append("Host: ").append(host.trim()).append(':').append(port).append("\r\n")
        append("User-Agent: NTRIP MosaicEarthCapture/1.0\r\n")
        append("Accept: */*\r\n")
        append("Connection: close\r\n\r\n")
    }

    fun buildMountpointRequest(
        host: String,
        port: Int,
        mountpoint: String,
        username: String,
        password: String,
    ): String {
        val cleanMount = mountpoint.trim().trimStart('/')
        return buildString {
            append("GET /").append(cleanMount).append(" HTTP/1.0\r\n")
            append("Host: ").append(host.trim()).append(':').append(port).append("\r\n")
            append("User-Agent: NTRIP MosaicEarthCapture/1.0\r\n")
            append("Accept: */*\r\n")
            if (username.isNotBlank() || password.isNotBlank()) {
                val token = encodeBase64("$username:$password".toByteArray(Charsets.UTF_8))
                append("Authorization: Basic ").append(token).append("\r\n")
            }
            append("\r\n")
        }
    }

    fun classifyStatusLine(line: String): NtripResponseKind {
        val up = line.trim().uppercase(Locale.US)
        return when {
            up.startsWith("ICY 200") -> NtripResponseKind.OK_STREAM
            up.contains("SOURCETABLE 200") -> NtripResponseKind.SOURCETABLE
            up.startsWith("HTTP/") && " 200" in up -> NtripResponseKind.OK_STREAM
            " 401" in up || "UNAUTHORIZED" in up -> NtripResponseKind.UNAUTHORIZED
            " 404" in up || "NOT FOUND" in up -> NtripResponseKind.NOT_FOUND
            else -> NtripResponseKind.ERROR
        }
    }

    fun parseSourcetable(
        rawText: String,
        refLat: Double? = null,
        refLon: Double? = null,
    ): List<NtripMountpoint> {
        val out = mutableListOf<NtripMountpoint>()
        for (rawLine in rawText.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("STR;")) continue
            val parts = line.split(';')
            val name = parts.getOrNull(1)?.trim().orEmpty()
            if (name.isEmpty()) continue
            val identifier = parts.getOrNull(2)?.trim().orEmpty()
            val format = parts.getOrNull(3)?.trim().orEmpty()
            val navSys = parts.getOrNull(6)?.trim().orEmpty()
            val country = parts.getOrNull(8)?.trim().orEmpty()
            val lat = parts.getOrNull(9)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it in -90.0..90.0 }
            val lon = parts.getOrNull(10)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it in -180.0..180.0 }
            val nmeaFlag = parts.getOrNull(11)?.trim() ?: "0"
            val nmeaReq = nmeaFlag == "1" || nmeaFlag.equals("true", ignoreCase = true)

            val distKm = if (refLat != null && refLon != null && lat != null && lon != null &&
                !(abs(lat) < 0.001 && abs(lon) < 0.001)
            ) {
                haversineKm(refLat, refLon, lat, lon)
            } else {
                null
            }

            out += NtripMountpoint(
                name = name,
                identifier = identifier,
                format = format,
                navSystem = navSys,
                country = country,
                latitude = lat,
                longitude = lon,
                nmeaRequired = nmeaReq,
                distanceKm = distKm,
            )
        }
        return out.sortedWith(
            compareBy<NtripMountpoint> { it.distanceKm ?: Double.POSITIVE_INFINITY }
                .thenBy { it.name.uppercase(Locale.US) }
        )
    }

    fun buildNmeaGga(
        lat: Double,
        lon: Double,
        ellipsoidalAltM: Double,
        geoidSepM: Double = 0.0,
        wallTimeMs: Long = System.currentTimeMillis(),
    ): String {
        val timeFmt = SimpleDateFormat("HHmmss.SS", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val utcStr = timeFmt.format(Date(wallTimeMs))
        val latStr = formatNmeaCoord(abs(lat), isLat = true)
        val latHem = if (lat < 0.0) "S" else "N"
        val lonStr = formatNmeaCoord(abs(lon), isLat = false)
        val lonHem = if (lon < 0.0) "W" else "E"
        val orthoAlt = ellipsoidalAltM - geoidSepM
        val body = String.format(
            Locale.US,
            "GPGGA,%s,%s,%s,%s,%s,1,12,0.8,%.3f,M,%.3f,M,,",
            utcStr,
            latStr,
            latHem,
            lonStr,
            lonHem,
            orthoAlt,
            geoidSepM,
        )
        var xor = 0
        for (ch in body) xor = xor xor ch.code
        val checksum = xor.toString(16).uppercase(Locale.US).padStart(2, '0')
        return "$$body*$checksum\r\n"
    }

    private fun formatNmeaCoord(absDeg: Double, isLat: Boolean): String {
        val deg = floor(absDeg).toInt()
        val min = (absDeg - deg) * 60.0
        val fmt = if (isLat) "%02d%09.6f" else "%03d%09.6f"
        return String.format(Locale.US, fmt, deg, min)
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return r * c
    }
}

class NtripClient {
    fun fetchMountpoints(
        host: String,
        port: Int,
        useTls: Boolean,
        refLat: Double? = null,
        refLon: Double? = null,
    ): List<NtripMountpoint> {
        val cleanHost = host.trim().takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Enter the NTRIP server address.")
        val cleanPort = port.coerceIn(1, 65535)
        openSocket(cleanHost, cleanPort, useTls, readTimeoutMs = 8000).use { sock ->
            val out = sock.getOutputStream()
            out.write(NtripProtocol.buildSourcetableRequest(cleanHost, cleanPort).toByteArray(Charsets.US_ASCII))
            out.flush()

            val inp = sock.getInputStream()
            val buf = ByteArray(4096)
            val acc = ByteArrayOutputStream()
            val maxBytes = 512 * 1024
            while (acc.size() < maxBytes) {
                val n = inp.read(buf)
                if (n < 0) break
                acc.write(buf, 0, n)
                if (acc.toString(Charsets.UTF_8.name()).contains("ENDSOURCETABLE")) break
            }
            val text = acc.toString(Charsets.UTF_8.name())
            return NtripProtocol.parseSourcetable(text, refLat, refLon)
        }
    }

    suspend fun runStream(
        settings: NtripSettings,
        ggaProvider: () -> String?,
        onState: (NtripConnectionState, String, Long) -> Unit,
        onRtcmBytes: (ByteArray) -> Unit,
    ) {
        val host = settings.host.trim()
        val mount = settings.mountpoint.trim().trimStart('/')
        val port = settings.port.coerceIn(1, 65535)
        if (host.isEmpty() || mount.isEmpty()) {
            onState(NtripConnectionState.OFF, "Configura el servidor i mountpoint NTRIP.", 0L)
            return
        }

        while (coroutineScope { isActive }) {
            var totalBytes = 0L
            try {
                onState(NtripConnectionState.CONNECTING, "Connecting NTRIP to $host:$port/$mount…", 0L)
                openSocket(host, port, settings.useTls, readTimeoutMs = 15_000).use { sock ->
                    val out: OutputStream = sock.getOutputStream()
                    val inp = PushbackInputStream(sock.getInputStream(), 4)
                    val writeLock = Any()

                    val req = NtripProtocol.buildMountpointRequest(host, port, mount, settings.username, settings.password)
                    synchronized(writeLock) {
                        out.write(req.toByteArray(Charsets.US_ASCII))
                        out.flush()
                    }

                    val header = readHttpHeader(inp)
                    val kind = NtripProtocol.classifyStatusLine(header.statusLine)
                    when (kind) {
                        NtripResponseKind.UNAUTHORIZED -> throw IllegalStateException("NTRIP: usuari o contrasenya incorrectes (401).")
                        NtripResponseKind.NOT_FOUND -> throw IllegalStateException("NTRIP: mountpoint «$mount» no trobat (404).")
                        NtripResponseKind.SOURCETABLE -> throw IllegalStateException("NTRIP: el servidor ha retornat Sourcetable (revisa el mountpoint).")
                        NtripResponseKind.ERROR -> throw IllegalStateException("NTRIP error: ${header.statusLine.take(60)}")
                        NtripResponseKind.OK_STREAM -> Unit
                    }

                    if (settings.sendGga) {
                        ggaProvider()?.let { gga ->
                            synchronized(writeLock) {
                                out.write(gga.toByteArray(Charsets.US_ASCII))
                                out.flush()
                            }
                        }
                    }

                    onState(NtripConnectionState.CONNECTED, "Active · /$mount (0.0 KB RTCM3)", 0L)

                    coroutineScope {
                        val ggaJob = if (settings.sendGga) {
                            launch {
                                while (isActive) {
                                    delay(10_000L)
                                    val gga = ggaProvider() ?: continue
                                    runCatching {
                                        synchronized(writeLock) {
                                            out.write(gga.toByteArray(Charsets.US_ASCII))
                                            out.flush()
                                        }
                                    }
                                }
                            }
                        } else {
                            null
                        }

                        try {
                            val buf = ByteArray(2048)
                            var lastUiMs = 0L
                            val handleChunk: (ByteArray, Int) -> Unit = { data, len ->
                                if (len > 0) {
                                    val copy = if (len == data.size) data else data.copyOf(len)
                                    onRtcmBytes(copy)
                                    totalBytes += len
                                    val now = System.currentTimeMillis()
                                    if (now - lastUiMs >= 600L) {
                                        lastUiMs = now
                                        val kb = totalBytes / 1024.0
                                        onState(
                                            NtripConnectionState.CONNECTED,
                                            String.format(Locale.US, "Active · /$mount (%.1f KB RTCM3)", kb),
                                            totalBytes,
                                        )
                                    }
                                }
                            }

                            if (header.chunked) {
                                streamChunked(inp, handleChunk)
                            } else {
                                while (isActive) {
                                    val n = inp.read(buf)
                                    if (n < 0) break
                                    handleChunk(buf, n)
                                }
                            }
                        } finally {
                            ggaJob?.cancel()
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                val msg = e.message?.take(90)?.ifBlank { "NTRIP error" } ?: "NTRIP error"
                onState(NtripConnectionState.ERROR, "$msg · Retrying…", totalBytes)
            }
            delay(3000L)
        }
    }

    private fun openSocket(host: String, port: Int, useTls: Boolean, readTimeoutMs: Int): Socket {
        return if (useTls) {
            val ssl = SSLSocketFactory.getDefault().createSocket() as SSLSocket
            ssl.soTimeout = readTimeoutMs
            ssl.connect(InetSocketAddress(host, port), 6000)
            ssl.startHandshake()
            ssl
        } else {
            Socket().apply {
                soTimeout = readTimeoutMs
                connect(InetSocketAddress(host, port), 6000)
            }
        }
    }

    private data class HeaderResult(val statusLine: String, val chunked: Boolean)

    private fun readHttpHeader(inp: PushbackInputStream): HeaderResult {
        val lines = mutableListOf<String>()
        val cur = ByteArrayOutputStream(128)
        var total = 0
        while (total < 16_384) {
            val b = inp.read()
            if (b < 0) break
            total++
            if (b == '\n'.code) {
                val s = cur.toString(Charsets.US_ASCII.name()).trimEnd('\r')
                cur.reset()
                if (s.isEmpty()) break
                lines += s
                // NTRIP 1.0 casters send ICY 200 OK followed either by \r\n OR immediately by binary RTCM3 (0xD3)
                if (lines.size == 1 && s.uppercase(Locale.US).startsWith("ICY 200")) {
                    val next = inp.read()
                    if (next < 0) break
                    if (next == '\r'.code || next == '\n'.code || next !in 0x20..0x7E) {
                        if (next == '\r'.code) {
                            val lf = inp.read()
                            if (lf >= 0 && lf != '\n'.code) inp.unread(lf)
                        } else if (next != '\n'.code) {
                            inp.unread(next)
                        }
                        break
                    }
                    inp.unread(next)
                }
            } else {
                cur.write(b)
            }
        }
        val status = lines.firstOrNull().orEmpty()
        val chunked = lines.any { it.lowercase(Locale.US).contains("transfer-encoding") && it.lowercase(Locale.US).contains("chunked") }
        return HeaderResult(status, chunked)
    }

    private fun streamChunked(inp: InputStream, onBytes: (ByteArray, Int) -> Unit) {
        val sizeLine = ByteArrayOutputStream(32)
        val buf = ByteArray(2048)
        while (true) {
            sizeLine.reset()
            while (true) {
                val b = inp.read()
                if (b < 0) return
                if (b == '\n'.code) break
                if (b != '\r'.code && sizeLine.size() < 32) sizeLine.write(b)
            }
            val hex = sizeLine.toString(Charsets.US_ASCII.name()).substringBefore(';').trim()
            if (hex.isEmpty()) continue
            val chunkSize = hex.toIntOrNull(16) ?: return
            if (chunkSize == 0) return
            var remaining = chunkSize
            while (remaining > 0) {
                val n = inp.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) return
                onBytes(buf, n)
                remaining -= n
            }
            // Consume trailing CRLF after chunk payload
            inp.read()
            inp.read()
        }
    }
}
