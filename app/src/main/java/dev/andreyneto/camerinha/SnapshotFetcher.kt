package dev.andreyneto.camerinha

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight zero-dependency HTTP Digest/Basic JPEG snapshot fetcher for 1-decoder STBs
 * (e.g. Broadcom OMX.bcm.vdec max="1" on Tata Play Binge+ usw4026tat).
 * Caches the winning URL and Digest challenge (incrementing nc) so each frame takes 1 HTTP GET,
 * decoding directly into RGB_565 at bounded resolution (~150-250 KB/frame) with zero MediaCodec use.
 */
internal class SnapshotFetcher(camera: Camera) {
    private val addr = RtspAddress.parse(camera.url)
    private val username = addr?.username.orEmpty()
    private val password = addr?.password.orEmpty()
    private val candidates: List<String> = buildList {
        if (camera.snapshotUrl.startsWith("http", ignoreCase = true)) add(camera.snapshotUrl)
        val host = addr?.host
        if (!host.isNullOrBlank()) {
            add("http://$host:8888/snapshot.jpg")
            add("http://$host:80/snapshot.jpg")
            add("http://$host:8888/snapshot")
            add("http://$host:80/snapshot")
        }
    }.distinct()

    @Volatile private var activeUrl: String? = null
    @Volatile private var digestState: DigestChallenge? = null
    @Volatile private var useBasic = false
    private val ncCounter = AtomicInteger(0)
    private val rng = SecureRandom()

    private class DigestChallenge(
        val realm: String,
        val nonce: String,
        val qop: String,
        val opaque: String,
    )

    // One worker per camera. A cancelled HTTP read may outlive a focus change.
    private class JpegBuffer : ByteArrayOutputStream(64 * 1024) {
        val data: ByteArray get() = buf
    }
    private val jpeg = JpegBuffer()
    private val scratch = ByteArray(8192)
    private val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    private val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
        inMutable = true
    }

    @Synchronized
    fun fetchBitmap(reuse: Bitmap?, targetW: Int = 480, targetH: Int = 270, timeoutMs: Int = 2500): Bitmap? {
        if (candidates.isEmpty()) return null
        val urlOrder = activeUrl?.let { listOf(it) } ?: candidates
        for (url in urlOrder) {
            if (Thread.currentThread().isInterrupted) return null
            val bytes = getWithAuth(url, timeoutMs)
            if (bytes != null && bytes.size() > 128) {
                activeUrl = url
                return decodeRgb565(bytes, targetW, targetH, reuse)
            }
        }
        // If cached URL stopped answering, clear so next retry re-probes candidates.
        activeUrl = null
        digestState = null
        return null
    }

    private fun getWithAuth(urlStr: String, timeoutMs: Int): JpegBuffer? {
        val initialAuth = buildAuthHeader(urlStr)
        var res = httpGet(urlStr, initialAuth, timeoutMs)
        if (res.code == 200) return res.body
        if (res.code == 401 && username.isNotEmpty()) {
            val www = res.wwwAuth.orEmpty()
            if (www.startsWith("Digest", ignoreCase = true)) {
                val parsed = parseDigest(www)
                if (parsed != null) {
                    digestState = parsed
                    useBasic = false
                    ncCounter.set(0)
                    res = httpGet(urlStr, buildAuthHeader(urlStr), timeoutMs)
                    if (res.code == 200) return res.body
                }
            } else if (www.startsWith("Basic", ignoreCase = true)) {
                useBasic = true
                digestState = null
                res = httpGet(urlStr, buildAuthHeader(urlStr), timeoutMs)
                if (res.code == 200) return res.body
            }
        }
        return null
    }

    private class HttpResult(val code: Int, val wwwAuth: String?, val body: JpegBuffer?)

    private fun httpGet(urlStr: String, authHeader: String?, timeoutMs: Int): HttpResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("Connection", "keep-alive")
                if (!authHeader.isNullOrEmpty()) setRequestProperty("Authorization", authHeader)
            }
            val code = conn.responseCode
            val www = conn.getHeaderField("WWW-Authenticate")
            if (code == 200) {
                val out = jpeg.apply { reset() }
                conn.inputStream.use { input ->
                    val buf = scratch
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (out.size() + n > MAX_JPEG_BYTES) return HttpResult(413, null, null)
                        out.write(buf, 0, n)
                    }
                }
                // The fully consumed response can return its connection to the pool.
                conn = null
                HttpResult(code, www, out)
            } else {
                conn.errorStream?.close()
                HttpResult(code, www, null)
            }
        } catch (_: Throwable) {
            HttpResult(-1, null, null)
        } finally {
            conn?.disconnect()
        }
    }

    private fun buildAuthHeader(urlStr: String): String? {
        if (username.isEmpty()) return null
        if (useBasic) {
            val raw = "$username:$password".toByteArray(Charsets.UTF_8)
            return "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP)
        }
        val d = digestState ?: return null
        val uri = runCatching { URL(urlStr).file.ifEmpty { "/" } }.getOrDefault("/")
        val ha1 = md5("$username:${d.realm}:$password")
        val ha2 = md5("GET:$uri")
        val hasQop = d.qop.split(',').any { it.trim().equals("auth", ignoreCase = true) }
        val response: String
        val extra: String
        if (hasQop) {
            val nc = "%08x".format(ncCounter.incrementAndGet())
            val cnonceBytes = ByteArray(4).also { rng.nextBytes(it) }
            val cnonce = cnonceBytes.joinToString("") { "%02x".format(it) }
            response = md5("$ha1:${d.nonce}:$nc:$cnonce:auth:$ha2")
            extra = ", qop=auth, nc=$nc, cnonce=\"$cnonce\""
        } else {
            response = md5("$ha1:${d.nonce}:$ha2")
            extra = ""
        }
        val opaquePart = if (d.opaque.isNotEmpty()) ", opaque=\"${d.opaque}\"" else ""
        return "Digest username=\"$username\", realm=\"${d.realm}\", nonce=\"${d.nonce}\", uri=\"$uri\", response=\"$response\"$extra$opaquePart"
    }

    private fun parseDigest(header: String): DigestChallenge? {
        fun field(name: String): String =
            Regex("""$name\s*=\s*"([^"]*)"|$name\s*=\s*([^,\s]+)""", RegexOption.IGNORE_CASE)
                .find(header)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }.orEmpty()
        val realm = field("realm")
        val nonce = field("nonce")
        if (realm.isEmpty() || nonce.isEmpty()) return null
        return DigestChallenge(realm, nonce, field("qop"), field("opaque"))
    }

    private fun md5(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private fun decodeRgb565(bytes: JpegBuffer, targetW: Int, targetH: Int, reuse: Bitmap?): Bitmap? {
        BitmapFactory.decodeByteArray(bytes.data, 0, bytes.size(), bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) {
            sample *= 2
        }
        options.inSampleSize = sample
        options.inBitmap = reuse
        return try {
            BitmapFactory.decodeByteArray(bytes.data, 0, bytes.size(), options)
        } catch (_: IllegalArgumentException) {
            // Resolution or format changed since the previous successful decode.
            options.inBitmap = null
            BitmapFactory.decodeByteArray(bytes.data, 0, bytes.size(), options)
        } finally {
            options.inBitmap = null
        }
    }

    private companion object {
        const val MAX_JPEG_BYTES = 1_500_000
    }
}
