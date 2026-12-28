package dev.andreyneto.camerinha

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * @param url main stream, used in fullscreen.
 * @param subUrl optional low-res substream, used in the grid. TV boxes only have a few
 *   hardware decoders, so several main streams at once may not decode.
 */
data class Camera(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val subUrl: String = "",
    /** Every stream the camera is known to offer (ONVIF or detected), largest first; empty for manual cameras. */
    val streams: List<StreamOption> = emptyList(),
    val manufacturer: String = "",
    val model: String = "",
    val firmware: String = "",
    val serial: String = "",
    val hardwareId: String = "",
    val ptz: Boolean = false,
    val profileG: Boolean = false,
    val snapshotUrl: String = "",
    val onvifUrl: String = "",
) {
    /**
     * Lightest stream for the multiview grid.
     * GUANGZHOU 6217-B cameras report PROFILE_001 (ch0_1.264) as JPEG over ONVIF even though
     * RTSP serves 800x448 HEVC/H.264 (~6.5x fewer pixels than the 2304x1296 main stream).
     */
    val gridUrl: String
        get() = subUrl.ifBlank {
            val onvifSub = streams.firstOrNull {
                it.url != url && it.url.endsWith("/ch0_1.264", ignoreCase = true)
            }?.url
            onvifSub ?: if (url.contains("/ch0_0.264", ignoreCase = true)) {
                url.replace("/ch0_0.264", "/ch0_1.264", ignoreCase = true)
            } else {
                url
            }
        }
    val detailSummary: String
        get() = listOfNotNull(
            listOf(manufacturer, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { null },
            firmware.takeIf { it.isNotBlank() }?.let { "FW $it" },
            serial.takeIf { it.isNotBlank() }?.let { "SN $it" },
            if (ptz) "PTZ" else null,
            if (profileG) "Profile G" else null,
        ).joinToString(" · ")
}

/**
 * One stream a camera offers, credentials embedded in [url]. [width] / [height] are 0 when unknown.
 * [label] is the ONVIF profile name, [DETECTED] for a guessed URL that answered, or empty.
 */
data class StreamOption(
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
    val label: String = "",
    val encoding: String = "",
    val fps: Int = 0,
) {
    val area: Long get() = width.toLong() * height
    val isVideoCodecSupported: Boolean
        get() = encoding.isBlank() || encoding.uppercase() in setOf("H264", "H.264", "AVC", "H265", "H.265", "HEVC", "AV1")

    companion object {
        const val DETECTED = "detected"
    }
}

/**
 * The lightest MediaCodec-compatible option that is not the stream at [mainUrl]: what the grid and
 * floating window should play. Skips JPEG-only profiles (e.g. GUANGZHOU 6217-B PROFILE_001 on some units).
 */
fun List<StreamOption>.lighterThan(mainUrl: String): StreamOption? {
    if (isEmpty()) return null
    val main = firstOrNull { it.url == mainUrl } ?: first()
    val pick = lastOrNull { it.url != mainUrl && it.url != main.url && it.isVideoCodecSupported } ?: return null
    if (main.area > 0 && pick.area > 0 && pick.area >= main.area) return null
    return pick
}

class CameraStore(context: Context) {
    private val prefs = context.getSharedPreferences("cameras", Context.MODE_PRIVATE)

    fun load(): List<Camera> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                Camera(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    url = o.getString("url"),
                    subUrl = o.optString("subUrl"),
                    streams = o.optJSONArray("streams")?.let { streams ->
                        List(streams.length()) { j ->
                            val s = streams.getJSONObject(j)
                            StreamOption(
                                url = s.getString("url"),
                                width = s.optInt("width"),
                                height = s.optInt("height"),
                                label = s.optString("label"),
                                encoding = s.optString("encoding"),
                                fps = s.optInt("fps"),
                            )
                        }
                    }.orEmpty(),
                    manufacturer = o.optString("manufacturer"),
                    model = o.optString("model"),
                    firmware = o.optString("firmware"),
                    serial = o.optString("serial"),
                    hardwareId = o.optString("hardwareId"),
                    ptz = o.optBoolean("ptz"),
                    profileG = o.optBoolean("profileG"),
                    snapshotUrl = o.optString("snapshotUrl"),
                    onvifUrl = o.optString("onvifUrl"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(cameras: List<Camera>) {
        val array = JSONArray()
        cameras.forEach { c ->
            array.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("url", c.url)
                    .put("subUrl", c.subUrl)
                    .put("manufacturer", c.manufacturer)
                    .put("model", c.model)
                    .put("firmware", c.firmware)
                    .put("serial", c.serial)
                    .put("hardwareId", c.hardwareId)
                    .put("ptz", c.ptz)
                    .put("profileG", c.profileG)
                    .put("snapshotUrl", c.snapshotUrl)
                    .put("onvifUrl", c.onvifUrl)
                    .put("streams", JSONArray().apply {
                        c.streams.forEach { s ->
                            put(
                                JSONObject()
                                    .put("url", s.url)
                                    .put("width", s.width)
                                    .put("height", s.height)
                                    .put("label", s.label)
                                    .put("encoding", s.encoding)
                                    .put("fps", s.fps)
                            )
                        }
                    })
            )
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    /** Camera last shown in the floating window: the one it reopens with. */
    var lastCameraId: String?
        get() = prefs.getString(KEY_LAST, null)
        set(value) = prefs.edit().putString(KEY_LAST, value).apply()

    /** Camera last watched in fullscreen: the one the app opens on. */
    var lastViewedId: String?
        get() = prefs.getString(KEY_VIEWED, null)
        set(value) = prefs.edit().putString(KEY_VIEWED, value).apply()

    /** Whether the focused tile plays live audio in the multiview grid (default off). */
    var gridAudio: Boolean
        get() = prefs.getBoolean(KEY_GRID_AUDIO, false)
        set(value) = prefs.edit().putBoolean(KEY_GRID_AUDIO, value).apply()

    fun preferred(cameras: List<Camera>): Camera? =
        cameras.firstOrNull { it.id == lastCameraId } ?: cameras.firstOrNull()

    private companion object {
        const val KEY = "list"
        const val KEY_LAST = "lastCameraId"
        const val KEY_VIEWED = "lastViewedId"
        const val KEY_GRID_AUDIO = "gridAudio"
    }
}

class RtspTarget(val uri: Uri, val username: String?, val password: String?)

/** Splits `rtsp://user:pass@host/path` into a credential-free URI plus credentials. */
fun parseRtsp(url: String): RtspTarget {
    val uri = Uri.parse(url.trim())
    val userInfo = uri.encodedUserInfo ?: return RtspTarget(uri, null, null)
    val username = Uri.decode(userInfo.substringBefore(':'))
    val password = if (':' in userInfo) Uri.decode(userInfo.substringAfter(':')) else null
    val authority = uri.encodedAuthority.orEmpty().substringAfterLast('@')
    return RtspTarget(uri.buildUpon().encodedAuthority(authority).build(), username, password)
}

/** For showing a URL on screen without the password. */
fun maskPassword(url: String): String =
    url.replace(Regex("(?<=://)([^:/@]+):.*@(?=[^@]*$)"), "$1:•••@")
