package dev.andreyneto.camerinha

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.util.Base64
import androidx.annotation.StringRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** An ONVIF camera that answered WS-Discovery or a local /24 subnet port sweep. */
data class OnvifDevice(
    val host: String,
    val serviceUrl: String,
    val name: String,
    val openPorts: List<Int> = emptyList(),
    val viaSubnetScan: Boolean = false,
)

/** Full ONVIF introspection result for a discovered camera. */
data class OnvifDetails(
    val manufacturer: String = "",
    val model: String = "",
    val firmware: String = "",
    val serial: String = "",
    val hardwareId: String = "",
    val ptz: Boolean = false,
    val profileG: Boolean = false,
    val snapshotUrl: String = "",
    val services: List<String> = emptyList(),
    val streams: List<StreamOption> = emptyList(),
)

/** A failure with a message meant for the user, as a string resource plus its arguments. */
class OnvifException(@StringRes val messageId: Int, vararg val args: Any) : Exception()

/**
 * Full ONVIF discovery + introspection for Android TV:
 * - Multi-probe WS-Discovery (NVT, tds:Device, generic)
 * - Parallel RFC1918 /24 TCP sweep fallback (works even on Android Emulator NAT or multicast-blocking Wi-Fi)
 * - GetDeviceInformation, GetServices (PTZ, Profile G), GetProfiles (codec, resolution, fps),
 *   GetStreamUri, and GetSnapshotUri with automatic camera clock-offset compensation.
 */
object Onvif {

    private val ONVIF_PORTS = listOf(8888, 8899, 80, 8080, 2020, 5000, 8000)
    private val SCAN_PORTS = listOf(554, 8554, 8888, 8899, 2020, 8000)

    /** Best default private /24 subnet prefix to scan (falls back to 192.168.0 inside emulator 10.0.2.x NAT). */
    fun defaultSubnetPrefix(): String {
        val local = localPrivateIpv4() ?: return "192.168.0"
        if (local.startsWith("10.0.2.")) return "192.168.0"
        return local.substringBeforeLast('.')
    }

    private fun localPrivateIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .firstOrNull { isPrivateIpv4(it) }
    }.getOrNull()

    fun isPrivatePrefix(prefix: String): Boolean {
        val parts = prefix.trim().split('.')
        if (parts.size != 3) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 10 ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            (nums[0] == 192 && nums[1] == 168)
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        return isPrivatePrefix(parts.take(3).joinToString(".")) && (parts[3].toIntOrNull() ?: -1) in 1..254
    }

    /** Multi-probe WS-Discovery: sends NVT, tds:Device, and generic probes and collects replies. */
    fun discover(context: Context, timeoutMs: Int = 3_500): List<OnvifDevice> {
        val lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("camerinha-onvif")
        runCatching { lock?.acquire() }
        val found = LinkedHashMap<String, OnvifDevice>()
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 450
                val group = InetAddress.getByName("239.255.255.250")
                for (types in listOf("dn:NetworkVideoTransmitter", "tds:Device", "")) {
                    val typesXml = if (types.isEmpty()) "" else "<d:Types>$types</d:Types>"
                    val probe = """<?xml version="1.0" encoding="UTF-8"?><e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl" xmlns:tds="http://www.onvif.org/ver10/device/wsdl"><e:Header><w:MessageID>uuid:${UUID.randomUUID()}</w:MessageID><w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header><e:Body><d:Probe>$typesXml</d:Probe></e:Body></e:Envelope>"""
                        .toByteArray()
                    repeat(2) { runCatching { socket.send(DatagramPacket(probe, probe.size, group, 3702)) } }
                }
                val buffer = ByteArray(65_535)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val xml = String(packet.data, 0, packet.length)
                    val host = packet.address.hostAddress ?: continue
                    val addresses = Regex("XAddrs>([^<]+)<").find(xml)?.groupValues?.get(1)
                        ?.trim()?.split(Regex("\\s+")).orEmpty()
                    val serviceUrl = addresses.firstOrNull { host in it }
                        ?: addresses.firstOrNull { it.startsWith("http") }
                        ?: continue
                    val scope = Regex("onvif://www\\.onvif\\.org/(?:name|hardware)/([^\\s<]+)").find(xml)
                    found[host] = OnvifDevice(
                        host = host,
                        serviceUrl = serviceUrl,
                        name = Uri.decode(scope?.groupValues?.get(1) ?: context.getString(R.string.default_camera_name)),
                    )
                }
            }
        } finally {
            runCatching { lock?.release() }
        }
        return found.values.sortedBy { ipKey(it.host) }
    }

    /** Parallel RFC1918 /24 TCP port sweep for camera/ONVIF services (great for emulator NAT & multicast-free Wi-Fi). */
    suspend fun discoverSubnet(context: Context, prefix: String, timeoutMs: Int = 350): List<OnvifDevice> = coroutineScope {
        val clean = prefix.trim().removeSuffix(".")
        if (!isPrivatePrefix(clean)) return@coroutineScope emptyList()
        val semaphore = Semaphore(48)
        (1..254).map { octet ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val host = "$clean.$octet"
                    val open = SCAN_PORTS.filter { port ->
                        runCatching {
                            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
                            true
                        }.getOrDefault(false)
                    }
                    if (open.isEmpty()) return@withPermit null
                    // Must expose RTSP or a known ONVIF port to count as a camera candidate.
                    if (open.none { it in setOf(554, 8554, 8888, 8899, 2020) }) return@withPermit null
                    val onvifPort = ONVIF_PORTS.firstOrNull { it in open } ?: 8888
                    val serviceUrl = "http://$host:$onvifPort/onvif/device_service"
                    val label = context.getString(R.string.default_camera_name)
                    OnvifDevice(host, serviceUrl, label, openPorts = open, viaSubnetScan = true)
                }
            }
        }.awaitAll().filterNotNull().sortedBy { ipKey(it.host) }
    }

    /**
     * Full ONVIF query: device info, services (PTZ, Profile G), media profiles (codec/resolution/fps),
     * stream URIs, and snapshot URI. Falls back to probing common paths when media profiles are unavailable.
     */
    suspend fun inspect(device: OnvifDevice, username: String, password: String): OnvifDetails {
        val clockOffsetMs = runCatching {
            parseCameraTime(soap(device.serviceUrl, "<tds:GetSystemDateAndTime/>", null)) - System.currentTimeMillis()
        }.getOrDefault(0L)
        val auth = Auth(username, password, clockOffsetMs)

        // Device info (Manufacturer, Model, FirmwareVersion, SerialNumber, HardwareId)
        val diXml = runCatching { soap(device.serviceUrl, "<tds:GetDeviceInformation/>", auth) }.getOrNull().orEmpty()
        val manufacturer = tag(diXml, "Manufacturer")
        val model = tag(diXml, "Model")
        val firmware = tag(diXml, "FirmwareVersion")
        val serial = tag(diXml, "SerialNumber")
        val hardwareId = tag(diXml, "HardwareId")

        // Services (PTZ, Profile G / recording, media endpoint)
        var mediaUrl = ""
        var ptz = false
        var profileG = false
        val serviceNames = ArrayList<String>()
        val svcXml = runCatching {
            soap(device.serviceUrl, "<tds:GetServices><tds:IncludeCapability>false</tds:IncludeCapability></tds:GetServices>", auth)
        }.getOrNull().orEmpty()
        if (svcXml.isNotBlank()) {
            Regex("<[\\w:]*Service\\b[^>]*>.*?</[\\w:]*Service>", RegexOption.DOT_MATCHES_ALL).findAll(svcXml).forEach { m ->
                val ns = tag(m.value, "Namespace")
                val xa = tag(m.value, "XAddr")
                if (ns.isNotBlank()) {
                    serviceNames += ns.substringAfterLast('/')
                    if ("ptz" in ns.lowercase()) ptz = true
                    if ("recording" in ns.lowercase()) profileG = true
                    if ("/ver10/media/" in ns.lowercase() && xa.startsWith("http")) {
                        mediaUrl = keepHost(xa, device)
                    }
                }
            }
        }
        if (mediaUrl.isBlank()) {
            mediaUrl = runCatching {
                val capabilities = soap(
                    device.serviceUrl,
                    "<tds:GetCapabilities><tds:Category>Media</tds:Category></tds:GetCapabilities>",
                    auth,
                )
                Regex("Media>.*?XAddr>\\s*(https?://[^<\\s]+)", RegexOption.DOT_MATCHES_ALL)
                    .find(capabilities)?.groupValues?.get(1)
            }.getOrNull()?.let { keepHost(it, device) } ?: device.serviceUrl
        }

        // Profiles + StreamUri + SnapshotUri
        val profiles = soap(mediaUrl, "<trt:GetProfiles/>", auth)
        val blocks = Regex("<[\\w:]*Profiles[\\s>].*?</[\\w:]*Profiles>", RegexOption.DOT_MATCHES_ALL)
            .findAll(profiles).map { it.value }.toList()
        if (blocks.isEmpty()) throw OnvifException(R.string.onvif_no_streams)

        var snapshotUrl = ""
        val found = blocks.mapNotNull { block ->
            val token = Regex("^<[\\w:]*Profiles[^>]*\\stoken=\"([^\"]+)\"").find(block)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val encoderBlock = Regex("<[\\w:]*VideoEncoderConfiguration\\b[^>]*>.*?</[\\w:]*VideoEncoderConfiguration>", RegexOption.DOT_MATCHES_ALL)
                .find(block)?.value ?: block
            val encoding = tag(encoderBlock, "Encoding")
            val width = Regex("Width>(\\d+)<").find(encoderBlock)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val height = Regex("Height>(\\d+)<").find(encoderBlock)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val fps = Regex("FrameRateLimit>(\\d+)<").find(encoderBlock)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val answer = runCatching {
                soap(
                    mediaUrl,
                    "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>" +
                        "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>" +
                        "<trt:ProfileToken>${escape(token)}</trt:ProfileToken></trt:GetStreamUri>",
                    auth,
                )
            }.getOrNull() ?: return@mapNotNull null
            val uri = Regex("Uri>\\s*(rtsps?://[^<\\s]+)").find(answer)?.groupValues?.get(1) ?: return@mapNotNull null
            if (snapshotUrl.isBlank()) {
                val snapXml = runCatching {
                    soap(mediaUrl, "<trt:GetSnapshotUri><trt:ProfileToken>${escape(token)}</trt:ProfileToken></trt:GetSnapshotUri>", auth)
                }.getOrNull().orEmpty()
                Regex("Uri>\\s*(https?://[^<\\s]+)").find(snapXml)?.groupValues?.get(1)?.let {
                    snapshotUrl = keepHost(it, device)
                }
            }
            val name = Regex("Name>([^<]+)<").find(block)?.groupValues?.get(1)?.trim()?.let(::unescape) ?: token
            StreamOption(
                url = withCredentials(unescape(uri), device, username, password),
                width = width,
                height = height,
                label = name,
                encoding = encoding,
                fps = fps,
            )
        }
        if (found.isEmpty()) throw OnvifException(R.string.onvif_no_streams)

        val unique = StreamFinder.sorted(found)
        val sizes = found.filter { it.area > 0 }.map { it.width to it.height }.distinct()
        val streams = if (unique.size > 1 && unique.size >= sizes.size) {
            unique
        } else {
            val detected = StreamFinder.detect(unique.first(), unique.map { it.url })
            StreamFinder.sorted(unique + detected)
        }

        return OnvifDetails(
            manufacturer = manufacturer,
            model = model,
            firmware = firmware,
            serial = serial,
            hardwareId = hardwareId,
            ptz = ptz,
            profileG = profileG,
            snapshotUrl = snapshotUrl,
            services = serviceNames.distinct(),
            streams = streams,
        )
    }

    /** Convenience wrapper for StreamFinder: returns only the camera's stream options. */
    suspend fun streams(device: OnvifDevice, username: String, password: String): List<StreamOption> =
        inspect(device, username, password).streams

    private class Auth(val username: String, val password: String, val clockOffsetMs: Long)

    private fun soap(url: String, body: String, auth: Auth?): String {
        val header = if (auth == null) "" else {
            val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val created = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date(System.currentTimeMillis() + auth.clockOffsetMs))
            val digest = MessageDigest.getInstance("SHA-1")
                .digest(nonce + created.toByteArray() + auth.password.toByteArray())
            """<s:Header><wsse:Security s:mustUnderstand="1" xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd"><wsse:UsernameToken><wsse:Username>${escape(auth.username)}</wsse:Username><wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">${b64(digest)}</wsse:Password><wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">${b64(nonce)}</wsse:Nonce><wsu:Created>$created</wsu:Created></wsse:UsernameToken></wsse:Security></s:Header>"""
        }
        val envelope = """<?xml version="1.0" encoding="UTF-8"?><s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tds="http://www.onvif.org/ver10/device/wsdl" xmlns:trt="http://www.onvif.org/ver10/media/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema">$header<s:Body>$body</s:Body></s:Envelope>"""

        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8")
        }
        try {
            connection.outputStream.use { it.write(envelope.toByteArray()) }
            val code = connection.responseCode
            val text = (if (code < 400) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            if (code == 401 || "NotAuthorized" in text || "FailedAuthentication" in text) {
                throw OnvifException(R.string.wrong_login)
            }
            if (code >= 400) throw OnvifException(R.string.onvif_http_error, code)
            return text
        } catch (e: java.io.IOException) {
            throw OnvifException(R.string.onvif_no_answer, e.message.orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    private fun tag(xml: String, name: String): String =
        Regex("<[\\w:]*$name\\b[^>]*>([^<]+)</").find(xml)?.groupValues?.get(1)?.trim()?.let(::unescape).orEmpty()

    internal fun ipKey(ip: String): Long {
        val parts = ip.split('.').mapNotNull { it.toLongOrNull() }
        return if (parts.size == 4) (parts[0] shl 24) + (parts[1] shl 16) + (parts[2] shl 8) + parts[3] else Long.MAX_VALUE
    }

    private fun parseCameraTime(xml: String): Long {
        val utc = Regex("UTCDateTime>(.*?)</[\\w:]*UTCDateTime>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1) ?: error("no time in answer")
        fun field(name: String) = Regex("$name>(\\d+)<").find(utc)?.groupValues?.get(1)?.toInt()
            ?: error("no time in answer")
        return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(field("Year"), field("Month") - 1, field("Day"), field("Hour"), field("Minute"), field("Second"))
        }.timeInMillis
    }

    private fun keepHost(url: String, device: OnvifDevice): String {
        val uri = Uri.parse(unescape(url.trim()))
        if (uri.host == device.host) return uri.toString()
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return uri.buildUpon().encodedAuthority(device.host + port).build().toString()
    }

    private fun withCredentials(rtspUrl: String, device: OnvifDevice, username: String, password: String): String {
        val uri = Uri.parse(rtspUrl)
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val userInfo = if (username.isEmpty()) "" else Uri.encode(username) + ":" + Uri.encode(password) + "@"
        return uri.buildUpon().encodedAuthority(userInfo + device.host + port).build().toString()
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unescape(text: String) = text.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
}
