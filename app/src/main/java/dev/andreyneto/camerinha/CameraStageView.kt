package dev.andreyneto.camerinha

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.MediaCodecList
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.animation.PathInterpolator
import com.alexvas.rtsp.codec.VideoDecoderSurfaceThread
import com.alexvas.rtsp.widget.RtspProcessor
import com.alexvas.rtsp.widget.RtspStatusListener
import com.limelight.binding.video.MediaCodecHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal fun isBroadcomNexus(): Boolean = runCatching {
    val sp = Class.forName("android.os.SystemProperties")
    sp.getMethod("get", String::class.java, String::class.java)
        .invoke(null, "ro.hardware.egl", "") == "nexus"
}.getOrDefault(false)

/**
 * Devices whose hardware video decoders (OMX.MTK.VIDEO.DECODER.HEVC and .AVC on mt8696 / AFTKA)
 * output swapped Cb/Cr (U/V) chroma planes on both SurfaceView and SurfaceTexture.
 */
internal fun deviceSwapsVideoChroma(): Boolean =
    Build.HARDWARE.equals("mt8696", ignoreCase = true) ||
        Build.MODEL.equals("AFTKA", ignoreCase = true)

/**
 * Returns the device's concurrent hardware video decoder budget.
 * Broadcom STB decoders (e.g. OMX.bcm.vdec.* on Tata Play Binge+ usw4026tat) share max="1"
 * hardware instance across AVC & HEVC; exceeding 1 silently falls back to c2.android.* software
 * decoding at 100% CPU and hangs the box.
 */
internal fun detectMaxHwDecoders(): Int {
    return runCatching {
        var minInstances = Int.MAX_VALUE
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in list) {
            if (info.isEncoder) continue
            val name = info.name
            if (name.startsWith("OMX.bcm.vdec", ignoreCase = true)) return 1
            if (name.startsWith("OMX.google.", ignoreCase = true) ||
                name.startsWith("c2.android.", ignoreCase = true)
            ) continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isSoftwareOnly) continue
            if (name.contains(".tunnel", ignoreCase = true) || name.contains(".secure", ignoreCase = true)) continue
            for (type in info.supportedTypes) {
                if (type.equals("video/hevc", ignoreCase = true) || type.equals("video/avc", ignoreCase = true)) {
                    val maxInst = info.getCapabilitiesForType(type).maxSupportedInstances
                    if (maxInst > 0 && maxInst < minInstances) minInstances = maxInst
                }
            }
        }
        if (minInstances == Int.MAX_VALUE) 4 else minInstances
    }.getOrDefault(4)
}

/**
 * Tiny bounded in-memory last-frame cache (RGB_565 320x180 = ~115 KB/camera, max 8 entries).
 * Survives Settings open/close, Activity recreate, and short backgrounding so cameras paint
 * instantaneously on return while live RTSP streams reconnect silently behind them.
 */
object CameraFrameCache {
    private const val MAX_ENTRIES = 8
    const val SNAP_W = 320
    const val SNAP_H = 180

    class CachedFrame(val bitmap: Bitmap, val flipY: Boolean)

    private val lock = Any()
    private val map = object : LinkedHashMap<String, CachedFrame>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedFrame>?): Boolean =
            size > MAX_ENTRIES
    }

    fun put(cameraId: String, bitmap: Bitmap, flipY: Boolean = false) {
        synchronized(lock) {
            map[cameraId] = CachedFrame(bitmap, flipY)
        }
    }

    fun get(cameraId: String): CachedFrame? =
        synchronized(lock) { map[cameraId]?.takeIf { !it.bitmap.isRecycled } }

    fun clear() {
        synchronized(lock) {
            map.clear()
        }
    }
}

/**
 * Single-EGL-context, single-render-thread GLSurfaceView drawing ALL active cameras (grid or fullscreen):
 * - Keeps grid substreams WARM when entering/exiting fullscreen or switching cameras (0ms reload!).
 * - Smooth Iyal TV HomeTheme.EASE animations:
 *     * Grid -> Fullscreen expand (320ms) & Fullscreen -> Grid collapse (260ms)
 *     * Fullscreen Left/Right slide + crossfade (240ms)
 *     * Subtle grid focus lift (1.0 -> 1.022) + smooth white stroke fade (220ms up / 100ms down)
 *     * Live stream fade-in (180ms) over cached last frame
 * - Upgrades fullscreen camera to HD main stream after zoom settles (graceful fallback to live substream).
 * - Branch-free BT.709 Cb<->Cr fix on mt8696/AFTKA.
 * - Instant focused-camera audio routing without reconnecting video.
 * - Strictly RENDERMODE_WHEN_DIRTY (zero idle GPU work when settled).
 */
class CameraStageView(context: Context) : GLSurfaceView(context), GLSurfaceView.Renderer {

    data class TileState(
        val camera: Camera,
        val statusText: String?, // null while Playing or showing cached frame
        val isError: Boolean,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    )

    var onOverlayChanged: ((List<TileState>) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = resources.displayMetrics.density
    // AESP0 advertises nine instances but four simultaneous streams saturate
    // media.codec on its 1 GB board. Keep the hardware budget separate from policy.
    private val singleHwMode = detectMaxHwDecoders() <= 1 || Build.MODEL == "MiTV-AESP0"
    private val nexusMode = isBroadcomNexus()
    private val snapPollMs = if (nexusMode) 500L else SNAP_POLL_MS
    private val expandInMs = if (nexusMode) 120L else EXPAND_IN_MS
    private val expandOutMs = if (nexusMode) 100L else EXPAND_OUT_MS
    private val slideMs = if (nexusMode) 120L else SLIDE_MS
    private val liveFadeMs = if (nexusMode) 0L else LIVE_FADE_MS
    private val hdFadeMs = if (nexusMode) 0L else HD_FADE_MS
    private val gridSlots = CopyOnWriteArrayList<Slot>()
    private val glReady = AtomicBoolean(false)
    private val renderQueued = AtomicBoolean(false)
    private var singleSwitchRunnable: Runnable? = null
    @Volatile private var pollExec: ScheduledExecutorService? = null
    private val pollFutures = ArrayList<ScheduledFuture<*>>()

    @Volatile private var hdSlot: Slot? = null
    private var hdStartRunnable: Runnable? = null

    @Volatile private var viewW = 1920
    @Volatile private var viewH = 1080
    @Volatile private var isFullscreen = false
    @Volatile private var gridAudioEnabled = false
    @Volatile private var focusedIndex = 0
    @Volatile private var prevFullIndex = -1
    @Volatile private var fullSlideDir = 1f
    @Volatile private var sessionToken = 0
    @Volatile private var hdToken = 0

    // Animation state (all updated inside onDrawFrame on the GL thread using SystemClock.uptimeMillis()).
    @Volatile private var expandVal = 0f
    @Volatile private var expandFrom = 0f
    @Volatile private var expandTo = 0f
    @Volatile private var expandStartMs = 0L
    @Volatile private var expandDurMs = EXPAND_IN_MS

    @Volatile private var slideVal = 1f
    @Volatile private var slideStartMs = 0L

    @Volatile private var lastAnimTickMs = 0L

    private var programCopy = 0
    private var programSwap = 0
    private var program2d = 0
    private var copyLocs: ProgramLocs? = null
    private var swapLocs: ProgramLocs? = null
    private var tex2dLocs: ProgramLocs? = null

    // Reusable offscreen FBO for 320x180 last-frame snapshots (created lazily on GL thread).
    private var snapFbo = 0
    private var snapTex = 0
    private var snapRgbaBuf: ByteBuffer? = null
    private var snapScratch: Bitmap? = null

    private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_POS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD_POS)
            position(0)
        }
    private val uvBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_UV.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD_UV)
            position(0)
        }
    private val identityMat = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )
    private val flipYMat = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    private class ProgramLocs(
        val program: Int,
        val aPos: Int,
        val aTex: Int,
        val uTexMatrix: Int,
        val uSize: Int,
        val uRadius: Int,
        val uStroke: Int,
        val uAlpha: Int,
    )

    private inner class Slot(
        val token: Int,
        val isHd: Boolean,
        val camera: Camera,
        val url: String,
        val maxW: Int,
        val maxH: Int,
        initialFocus: Float,
    ) {
        @Volatile var texId = 0
        @Volatile var cacheTexId = 0
        @Volatile var cacheUploaded = false
        @Volatile var surfaceTexture: SurfaceTexture? = null
        @Volatile var surface: Surface? = null
        @Volatile var hasFrame = false
        @Volatile var liveAlpha = 0f
        @Volatile var liveFadeStartMs = 0L
        @Volatile var focusAmt = initialFocus
        @Volatile var swapUv = false
        @Volatile var aspect = 16f / 9f
        @Volatile var failures = 0
        @Volatile var statusText: String? = null
        @Volatile var isError = false
        @Volatile var focusEpoch = 0
        @Volatile var released = false
        @Volatile var cachedBitmap: Bitmap? = if (!isHd) CameraFrameCache.get(camera.id)?.bitmap else null
        @Volatile var cacheFlipY: Boolean = if (!isHd) CameraFrameCache.get(camera.id)?.flipY ?: false else false
        val pendingPollBitmap = java.util.concurrent.atomic.AtomicReference<Bitmap?>()
        val spare = java.util.concurrent.atomic.AtomicReference<Bitmap?>()
        var lastUpload: Bitmap? = null
        @Volatile var cacheTexW = 0
        @Volatile var cacheTexH = 0
        val fetcher: SnapshotFetcher? = if (!isHd && singleHwMode) SnapshotFetcher(camera) else null
        val dirty = AtomicBoolean(false)
        val texMatrix = FloatArray(16)
        var processor: RtspProcessor? = null
        var retryRunnable: Runnable? = null
        var timeoutRunnable: Runnable? = null

        @Volatile var rectL = 0f
        @Volatile var rectT = 0f
        @Volatile var rectR = 0f
        @Volatile var rectB = 0f

        val hasCached: Boolean get() = cachedBitmap != null || cacheTexId != 0

        fun setVolume(vol: Float) {
            processor?.volume = vol
        }

        fun createProcessor(): RtspProcessor = RtspProcessor(
            onVideoDecoderCreateRequested = { mimeType, rotation, frameQueue, listener, decoderType, stabilization ->
                swapUv = deviceSwapsVideoChroma() &&
                    (mimeType.equals("video/hevc", ignoreCase = true) || mimeType.equals("video/avc", ignoreCase = true))
                val out = surface ?: Surface(SurfaceTexture(0))
                VideoDecoderSurfaceThread(
                    out, mimeType, maxW, maxH, rotation, frameQueue, listener, decoderType, stabilization,
                )
            },
        )

        fun startStream() {
            if (released) return
            if (isHd && token != hdToken) return
            if (!isHd && token != sessionToken) return
            val s = surface ?: return
            if (!s.isValid) return
            stopProcessorOnly()
            cancelTimers()
            isError = false
            if (!isHd && !hasCached && !hasFrame) {
                statusText = context.getString(R.string.connecting)
                notifyOverlay()
            }

            val target = parseRtsp(url)
            val proc = createProcessor().also { processor = it }
            proc.volume = desiredVolume()
            proc.statusListener = object : RtspStatusListener {
                override fun onRtspStatusFailedUnauthorized() {
                    if (isStale()) return
                    markFailed(context.getString(R.string.wrong_login))
                }

                override fun onRtspStatusFailed(message: String?) {
                    if (isStale()) return
                    markFailed(context.getString(failureReason(message)))
                }

                override fun onRtspStatusDisconnected() {
                    if (isStale()) return
                    if (!isError) markFailed(context.getString(R.string.disconnected))
                }

                override fun onRtspFirstFrameRendered() {
                    if (isStale()) return
                    markPlaying()
                }

                override fun onRtspFrameSizeChanged(width: Int, height: Int) {
                    if (isStale()) return
                    if (width > 0 && height > 0) aspect = width.toFloat() / height
                }
            }
            proc.init(target.uri, target.username, target.password, "camerinha")
            // Single-decoder fullscreen always opens its own audio-capable stream.
            proc.start(requestVideo = true, requestAudio = isHd || !singleHwMode || gridAudioEnabled)

            val t = Runnable {
                if (!isStale() && !hasFrame && !isError) {
                    markFailed(context.getString(R.string.no_video))
                }
            }
            timeoutRunnable = t
            mainHandler.postDelayed(t, FIRST_FRAME_TIMEOUT_MS)
        }

        private fun isStale(): Boolean =
            released || (if (isHd) token != hdToken else token != sessionToken)

        private fun desiredVolume(): Float {
            if (isHd) return if (isFullscreen && hasFrame) 1f else 0f
            val idx = gridSlots.indexOf(this)
            if (idx != focusedIndex) return 0f
            if (!isFullscreen) return if (gridAudioEnabled) 1f else 0f
            if (hdSlot?.hasFrame == true) return 0f
            return 1f
        }

        private fun markPlaying() {
            cancelTimers()
            failures = 0
            statusText = null
            isError = false
            if (liveFadeStartMs == 0L) {
                liveFadeStartMs = SystemClock.uptimeMillis()
                liveAlpha = if (liveFadeMs > 0L && (hasCached || isHd)) 0f else 1f
            }
            if (isHd) {
                // Smooth audio handoff once HD frame is ready.
                setVolume(if (isFullscreen) 1f else 0f)
                if (isFullscreen) gridSlots.getOrNull(focusedIndex)?.setVolume(0f)
            } else {
                setVolume(desiredVolume())
            }
            notifyOverlay()
            scheduleRender()
        }

        private fun markFailed(reason: String) {
            cancelTimers()
            stopProcessorOnly()
            if (isHd) {
                released = true
                if (singleHwMode && isFullscreen && token == hdToken) {
                    gridSlots.getOrNull(focusedIndex)?.let {
                        it.statusText = reason
                        it.isError = true
                        notifyOverlay()
                    }
                }
                return
            }
            failures++
            statusText = reason
            isError = true
            notifyOverlay()
            val delay = when {
                failures <= 1 -> 5_000L
                failures == 2 -> 10_000L
                failures == 3 -> 20_000L
                failures == 4 -> 30_000L
                else -> 60_000L
            }
            val r = Runnable { startStream() }
            retryRunnable = r
            mainHandler.postDelayed(r, delay)
        }

        private fun cancelTimers() {
            retryRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            retryRunnable = null
            timeoutRunnable = null
        }

        private fun stopProcessorOnly() {
            processor?.let { p ->
                p.statusListener = null
                p.stop()
                p.stopDecoders()
            }
            processor = null
        }

        fun stopIdleKeepGl() {
            cancelTimers()
            stopProcessorOnly()
            if (singleHwMode && hasCached) {
                hasFrame = false
                liveAlpha = 0f
                liveFadeStartMs = 0L
            }
        }

        fun destroyOnMain() {
            released = true
            cancelTimers()
            stopProcessorOnly()
        }

        fun destroyOnGl(captureFirst: Boolean) {
            if (captureFirst && hasFrame && texId != 0) {
                captureSnapshot(this)
            }
            surface?.release()
            surface = null
            surfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture?.release()
            surfaceTexture = null
            if (texId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                texId = 0
            }
            if (cacheTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(cacheTexId), 0)
                cacheTexId = 0
            }
            cacheUploaded = false
        }
    }

    init {
        MediaCodecHelper.initialize(context, "")
        holder.setFormat(PixelFormat.OPAQUE)
        preserveEGLContextOnPause = false
        setEGLContextClientVersion(2)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Starts (or keeps warm!) the multiview grid. */
    fun showGrid(cameras: List<Camera>, focusIdx: Int) {
        val clamped = focusIdx.coerceIn(0, (cameras.size - 1).coerceAtLeast(0))
        val sameSet = gridSlots.size == cameras.size &&
            gridSlots.indices.all { i ->
                gridSlots[i].camera.id == cameras[i].id && gridSlots[i].url == cameras[i].gridUrl
            }
        if (sameSet && gridSlots.isNotEmpty()) {
            // Returning from Fullscreen -> Grid: zero reconnect on multi-decoder boxes; clean HW + JPEG poll on 1-decoder boxes.
            stopHdOnly(captureFirst = singleHwMode)
            isFullscreen = false
            focusedIndex = clamped
            syncAudio()
            animateExpandTo(0f, expandOutMs)
            notifyOverlay()
            scheduleRender()
            if (singleHwMode) {
                scheduleSingleHwSlot(clamped, 220L)
                startSnapshotPollers()
            }
            return
        }
        stopHdOnly(captureFirst = false)
        isFullscreen = false
        focusedIndex = clamped
        expandVal = 0f
        expandFrom = 0f
        expandTo = 0f
        expandStartMs = 0L
        rebuildGridSlots(cameras, clamped)
    }

    /** Expands the focused camera from the warm grid into fullscreen (0ms blackout/reload!). */
    fun enterFullscreen(cameras: List<Camera>, index: Int) {
        val clamped = index.coerceIn(0, (cameras.size - 1).coerceAtLeast(0))
        val sameSet = gridSlots.size == cameras.size &&
            gridSlots.indices.all { i ->
                gridSlots[i].camera.id == cameras[i].id && gridSlots[i].url == cameras[i].gridUrl
            }
        if (!sameSet || gridSlots.isEmpty()) {
            rebuildGridSlots(cameras, clamped, startStreamsNow = !singleHwMode)
        }
        focusedIndex = clamped
        prevFullIndex = clamped
        slideVal = 1f
        slideStartMs = 0L
        isFullscreen = true
        if (singleHwMode) {
            stopSnapshotPollers()
            cancelPendingSwitch()
            pauseAllGridStreams(capture = true)
        }
        syncAudio()
        animateExpandTo(1f, expandInMs)
        notifyOverlay()
        scheduleRender()
        scheduleHdUpgrade(cameras[clamped], delayMs = if (singleHwMode) 240L else HD_UPGRADE_DELAY_MS)
    }

    /** Switches between cameras inside fullscreen using warm streams (multi-decoder) or single HW handoff (1-decoder). */
    fun switchFullscreen(nextIndex: Int, forward: Boolean) {
        val count = gridSlots.size
        if (count <= 1) return
        val clamped = nextIndex.coerceIn(0, count - 1)
        if (clamped == focusedIndex) return
        stopHdOnly(captureFirst = singleHwMode)
        prevFullIndex = focusedIndex
        fullSlideDir = if (forward) 1f else -1f
        focusedIndex = clamped
        slideVal = 0f
        slideStartMs = SystemClock.uptimeMillis()
        if (singleHwMode) {
            stopSnapshotPollers()
            pauseAllGridStreams(capture = true)
        }
        syncAudio()
        notifyOverlay()
        scheduleRender()
        gridSlots.getOrNull(clamped)?.camera?.let {
            scheduleHdUpgrade(it, delayMs = if (singleHwMode) 240L else HD_UPGRADE_DELAY_MS)
        }
    }

    fun setFocusedIndex(index: Int) {
        if (isFullscreen) return
        val clamped = index.coerceIn(0, (gridSlots.size - 1).coerceAtLeast(0))
        if (clamped == focusedIndex) return
        val prev = gridSlots.getOrNull(focusedIndex)
        gridSlots.getOrNull(clamped)?.let { it.focusEpoch++ }
        focusedIndex = clamped
        lastAnimTickMs = SystemClock.uptimeMillis()
        syncAudio()
        scheduleRender()
        if (singleHwMode) {
            cancelPendingSwitch()
            if (prev != null) captureAndStopSlot(prev)
            scheduleSingleHwSlot(clamped, 240L)
        }
    }

    fun stopAll() {
        removeCallbacks(nextAnimationFrame)
        animationQueued.set(false)
        stopSnapshotPollers()
        cancelPendingSwitch()
        cancelHdSchedule()
        stopHdOnly(captureFirst = singleHwMode)
        sessionToken++
        val old = ArrayList(gridSlots)
        gridSlots.clear()
        if (glReady.get() && old.isNotEmpty()) {
            queueEvent {
                old.forEach { it.destroyOnGl(captureFirst = true) }
            }
        }
        old.forEach { it.destroyOnMain() }
        notifyOverlay()
    }

    private fun cancelPendingSwitch() {
        singleSwitchRunnable?.let { mainHandler.removeCallbacks(it) }
        singleSwitchRunnable = null
    }

    private fun pauseAllGridStreams(capture: Boolean) {
        gridSlots.forEach { s ->
            if (capture && s.hasFrame && s.texId != 0 && glReady.get()) {
                val texOk = s
                queueEvent {
                    captureSnapshot(texOk)
                    uploadLatestCache(texOk)
                    texOk.hasFrame = false
                    texOk.liveAlpha = 0f
                    texOk.liveFadeStartMs = 0L
                    scheduleRender()
                }
            }
            s.stopIdleKeepGl()
        }
    }

    private fun uploadLatestCache(s: Slot) {
        val frame = CameraFrameCache.get(s.camera.id) ?: return
        val bmp = frame.bitmap
        if (bmp.isRecycled) return
        s.cachedBitmap = bmp
        s.cacheFlipY = frame.flipY
        if (s.cacheTexId == 0) {
            uploadCacheTexture(s, bmp)
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, s.cacheTexId)
            if (s.cacheTexW == bmp.width && s.cacheTexH == bmp.height) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bmp)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                s.cacheTexW = bmp.width
                s.cacheTexH = bmp.height
            }
            s.cacheUploaded = true
        }
    }

    private fun captureAndStopSlot(s: Slot) {
        if (s.hasFrame && s.texId != 0 && glReady.get()) {
            queueEvent {
                captureSnapshot(s)
                uploadLatestCache(s)
                s.hasFrame = false
                s.liveAlpha = 0f
                s.liveFadeStartMs = 0L
                scheduleRender()
            }
        }
        s.stopIdleKeepGl()
    }

    private fun scheduleSingleHwSlot(index: Int, delayMs: Long) {
        singleSwitchRunnable?.let { mainHandler.removeCallbacks(it) }
        val token = sessionToken
        val r = Runnable {
            if (isFullscreen || token != sessionToken) return@Runnable
            val target = gridSlots.getOrNull(index) ?: return@Runnable
            if (target.processor == null && !target.released) {
                target.startStream()
            }
        }
        singleSwitchRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun animateExpandTo(target: Float, durationMs: Long) {
        expandFrom = expandVal
        expandTo = target
        expandDurMs = durationMs
        expandStartMs = SystemClock.uptimeMillis()
    }

    fun setGridAudio(enabled: Boolean) {
        val changed = gridAudioEnabled != enabled
        gridAudioEnabled = enabled
        // On single-decoder Broadcom boxes, toggling multiview audio off must restart the
        // active RTSP session without audio so c2.android.g711.alaw.decoder stops burning CPU.
        if (changed && singleHwMode && !isFullscreen) {
            val active = gridSlots.getOrNull(focusedIndex)
            if (active != null && active.processor != null && !active.released) {
                active.startStream()
                return
            }
        }
        syncAudio()
    }

    private fun syncAudio() {
        val hd = hdSlot
        val hdReady = isFullscreen && hd != null && hd.hasFrame && !hd.released
        if (hd != null) hd.setVolume(if (hdReady) 1f else 0f)
        gridSlots.forEachIndexed { i, slot ->
            val play = i == focusedIndex && !hdReady && (isFullscreen || gridAudioEnabled)
            slot.setVolume(if (play) 1f else 0f)
        }
    }

    private fun cancelHdSchedule() {
        hdStartRunnable?.let { mainHandler.removeCallbacks(it) }
        hdStartRunnable = null
    }

    private fun stopHdOnly(captureFirst: Boolean = false) {
        cancelHdSchedule()
        hdToken++
        val old = hdSlot
        hdSlot = null
        if (old != null) {
            if (glReady.get()) {
                queueEvent {
                    old.destroyOnGl(captureFirst = captureFirst)
                    if (captureFirst) {
                        val matching = gridSlots.firstOrNull { it.camera.id == old.camera.id }
                        if (matching != null) uploadLatestCache(matching)
                    }
                }
            }
            old.destroyOnMain()
        }
    }

    private fun scheduleHdUpgrade(camera: Camera, delayMs: Long = HD_UPGRADE_DELAY_MS) {
        stopHdOnly(captureFirst = false)
        val mainUrl = camera.url
        if (mainUrl.isBlank()) return
        if (!singleHwMode && mainUrl == camera.gridUrl) return
        val token = hdToken
        val r = Runnable {
            if (!isFullscreen || token != hdToken || !glReady.get()) return@Runnable
            val slot = Slot(
                token = token,
                isHd = true,
                camera = camera,
                url = mainUrl,
                maxW = 1920,
                maxH = 1080,
                initialFocus = 1f,
            ).apply {
                aspect = gridSlots.getOrNull(focusedIndex)?.aspect ?: (16f / 9f)
            }
            hdSlot = slot
            queueEvent {
                if (token != hdToken || slot.released) return@queueEvent
                initSlotGl(slot)
                mainHandler.post {
                    if (token != hdToken || slot.released) return@post
                    slot.startStream()
                }
            }
        }
        hdStartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun rebuildGridSlots(cameras: List<Camera>, focusIdx: Int, startStreamsNow: Boolean = true) {
        stopAll()
        val token = sessionToken
        cameras.forEachIndexed { i, cam ->
            gridSlots.add(
                Slot(
                    token = token,
                    isHd = false,
                    camera = cam,
                    url = cam.gridUrl,
                    maxW = 960,
                    maxH = 540,
                    initialFocus = if (i == focusIdx) 1f else 0f,
                ),
            )
        }
        computeLayout()
        notifyOverlay()
        if (glReady.get()) {
            val current = ArrayList(gridSlots)
            queueEvent {
                if (token != sessionToken) return@queueEvent
                current.forEach { initSlotGl(it) }
                if (startStreamsNow) {
                    mainHandler.post {
                        if (token != sessionToken) return@post
                        startGridStreams(current)
                    }
                }
            }
        }
    }

    // Let the next live frame pick up ready JPEGs in the same GL draw. A single
    // deadline also refreshes previews if the focused stream stalls or is offline.
    private val previewWakePending = AtomicBoolean(false)
    private val previewWake = Runnable {
        previewWakePending.set(false)
        if (!isFullscreen && gridSlots.any { it.pendingPollBitmap.get() != null }) {
            scheduleRender()
        }
    }

    private fun stopSnapshotPollers() {
        mainHandler.removeCallbacks(previewWake)
        previewWakePending.set(false)
        pollFutures.forEach { it.cancel(true) }
        pollFutures.clear()
        pollExec?.shutdownNow()
        pollExec = null
    }

    /**
     * On 1-decoder STBs (Tata Play Binge+ Broadcom), runs live HTTP Digest JPEG polling (~3-4 fps)
     * for all non-focused cameras simultaneously while the focused camera plays 100% HW RTSP video.
     */
    private fun startSnapshotPollers() {
        stopSnapshotPollers()
        if (!singleHwMode || isFullscreen || gridSlots.size <= 1) return
        val token = sessionToken
        // Keep workers across focus moves. An offline camera must not block the live tiles.
        val exec = Executors.newScheduledThreadPool(min(6, gridSlots.size - 1))
        pollExec = exec
        gridSlots.forEachIndexed { idx, slot ->
            var retryAfter = 0L
            val fetcher = slot.fetcher ?: return@forEachIndexed
            val future = exec.scheduleWithFixedDelay({
                if (exec !== pollExec || isFullscreen || token != sessionToken || slot.released || idx == focusedIndex) return@scheduleWithFixedDelay
                if (slot.pendingPollBitmap.get() != null || SystemClock.uptimeMillis() < retryAfter) return@scheduleWithFixedDelay
                val epoch = slot.focusEpoch
                val bmp = fetcher.fetchBitmap(slot.spare.getAndSet(null), timeoutMs = 2000)
                if (epoch != slot.focusEpoch || exec !== pollExec || isFullscreen || token != sessionToken || slot.released || idx == focusedIndex) {
                    return@scheduleWithFixedDelay
                }
                if (bmp == null) {
                    retryAfter = SystemClock.uptimeMillis() + 5000L
                    if (!slot.hasCached && !slot.isError) {
                        slot.statusText = context.getString(R.string.connection_failed)
                        slot.isError = true
                        notifyOverlay()
                    }
                    return@scheduleWithFixedDelay
                }
                slot.pendingPollBitmap.set(bmp)
                if (!slot.cacheUploaded || slot.isError) {
                    scheduleRender()
                } else if (previewWakePending.compareAndSet(false, true)) {
                    mainHandler.postDelayed(previewWake, 80L)
                }
            }, 0L, snapPollMs, TimeUnit.MILLISECONDS)
            pollFutures.add(future)
        }
    }

    private fun startGridStreams(current: List<Slot>) {
        if (!singleHwMode) {
            current.forEach { it.startStream() }
            return
        }
        cancelPendingSwitch()
        // Instant 4-cam multiview: focused tile plays 100% HW RTSP immediately,
        // other 3 tiles stream live HTTP JPEG snapshots simultaneously (~3-4 fps each!).
        scheduleSingleHwSlot(focusedIndex, 40L)
        startSnapshotPollers()
    }

    private fun initSlotGl(slot: Slot) {
        if (slot.released) return
        if (slot.isHd && slot.token != hdToken) return
        if (!slot.isHd && slot.token != sessionToken) return

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(id)
        st.setOnFrameAvailableListener {
            slot.dirty.set(true)
            val first = !slot.hasFrame
            slot.hasFrame = true
            if (first) {
                if (slot.isHd && singleHwMode) {
                    gridSlots.getOrNull(focusedIndex)?.let {
                        it.isError = false
                        it.statusText = null
                    }
                }
                notifyOverlay()
            }
            if (slot.liveFadeStartMs == 0L) {
                slot.liveFadeStartMs = SystemClock.uptimeMillis()
                slot.liveAlpha = if (liveFadeMs > 0L && (slot.hasCached || slot.isHd)) 0f else 1f
            }
            scheduleRender()
        }
        slot.texId = id
        slot.surfaceTexture = st
        slot.surface = Surface(st)

        // Upload cached last-frame bitmap immediately so frame 0 has no black screen.
        val bmp = slot.cachedBitmap
        if (!slot.isHd && bmp != null && !bmp.isRecycled) {
            uploadCacheTexture(slot, bmp)
        }
    }

    private fun uploadCacheTexture(slot: Slot, bmp: Bitmap) {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        slot.cacheTexId = id
        slot.cacheTexW = bmp.width
        slot.cacheTexH = bmp.height
        slot.cacheUploaded = true
        scheduleRender()
    }

    private fun applyPendingPollTexture(slot: Slot) {
        val bmp = slot.pendingPollBitmap.getAndSet(null) ?: return
        if (isFullscreen || gridSlots.getOrNull(focusedIndex) === slot) return
        if (bmp.isRecycled) return
        val first = !slot.hasCached || slot.isError
        slot.cacheFlipY = true
        if (slot.aspect <= 0.1f || slot.cacheTexW == 0) {
            if (bmp.height > 0) slot.aspect = bmp.width.toFloat() / bmp.height
        }
        if (slot.cacheTexId == 0) {
            uploadCacheTexture(slot, bmp)
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slot.cacheTexId)
            if (slot.cacheTexW == bmp.width && slot.cacheTexH == bmp.height) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bmp)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                slot.cacheTexW = bmp.width
                slot.cacheTexH = bmp.height
            }
            slot.cacheUploaded = true
        }
        // Publish on the GL thread. Only reuse a bitmap uploaded by this slot after
        // replacing both the current frame and the shared cache entry.
        CameraFrameCache.put(slot.camera.id, bmp, flipY = true)
        slot.cachedBitmap = bmp
        slot.spare.set(slot.lastUpload)
        slot.lastUpload = bmp
        if (first) {
            slot.statusText = null
            slot.isError = false
            notifyOverlay()
        }
    }

    private fun captureSnapshot(slot: Slot) {
        val locs = (if (slot.swapUv) swapLocs else copyLocs) ?: return
        if (snapFbo == 0) {
            val fbos = IntArray(1)
            GLES20.glGenFramebuffers(1, fbos, 0)
            snapFbo = fbos[0]
            val texs = IntArray(1)
            GLES20.glGenTextures(1, texs, 0)
            snapTex = texs[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapTex)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                CameraFrameCache.SNAP_W, CameraFrameCache.SNAP_H, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapFbo)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, snapTex, 0,
            )
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapFbo)
        }
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            return
        }
        GLES20.glViewport(0, 0, CameraFrameCache.SNAP_W, CameraFrameCache.SNAP_H)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawQuad(
            locs = locs,
            texTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            texId = slot.texId,
            texMatrix = slot.texMatrix,
            vpW = CameraFrameCache.SNAP_W,
            vpH = CameraFrameCache.SNAP_H,
            radiusPx = 0f,
            strokePx = 0f,
            alpha = 1f,
        )
        val w = CameraFrameCache.SNAP_W
        val h = CameraFrameCache.SNAP_H
        val rgbaSize = w * h * 4
        val rgba = snapRgbaBuf ?: ByteBuffer.allocateDirect(rgbaSize).order(ByteOrder.nativeOrder()).also { snapRgbaBuf = it }
        rgba.position(0)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // Android ARGB_8888 stores RGBA bytes in native memory. Convert in
        // native code instead of issuing 57,600 putShort calls on the GL thread.
        val scratch = snapScratch ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { snapScratch = it }
        rgba.rewind()
        scratch.copyPixelsFromBuffer(rgba)
        val bmp = scratch.copy(Bitmap.Config.RGB_565, false) ?: return
        CameraFrameCache.put(slot.camera.id, bmp, flipY = false)
    }

    private val animationQueued = AtomicBoolean(false)
    private val nextAnimationFrame = Runnable {
        animationQueued.set(false)
        if (glReady.get() && gridSlots.isNotEmpty()) scheduleRender()
    }

    private fun scheduleRender() {
        if (renderQueued.compareAndSet(false, true)) {
            requestRender()
        }
    }

    private fun computeLayout() {
        val count = gridSlots.size
        if (count == 0) return
        val w = viewW.toFloat()
        val h = viewH.toFloat()
        if (count == 1) {
            val s = gridSlots[0]
            s.rectL = 0f; s.rectT = 0f; s.rectR = w; s.rectB = h
            return
        }
        val gap = 8f * density
        val cols = when {
            count == 2 -> 2
            count <= 4 -> 2
            count <= 6 -> 3
            else -> ceil(sqrt(count.toDouble())).toInt().coerceAtLeast(3)
        }
        val rows = ceil(count.toDouble() / cols).toInt()
        val cellW = (w - gap * (cols + 1)) / cols
        val cellH = (h - gap * (rows + 1)) / rows
        for (i in 0 until count) {
            val r = i / cols
            val c = i % cols
            val s = gridSlots[i]
            s.rectL = gap + c * (cellW + gap)
            s.rectT = gap + r * (cellH + gap)
            s.rectR = s.rectL + cellW
            s.rectB = s.rectT + cellH
        }
    }

    // Collapse simultaneous RTSP and JPEG callbacks into a single UI update.
    private val overlayQueued = AtomicBoolean(false)
    private val updateOverlay = Runnable {
        overlayQueued.set(false)
        val cb = onOverlayChanged ?: return@Runnable
        val loading = context.getString(R.string.connecting)
        val list = if (isFullscreen) {
            val s = gridSlots.getOrNull(focusedIndex)
            if (s == null) emptyList() else {
                // Only show status overlay if neither live frame nor cached snapshot is visible.
                val visibleStatus = if (s.hasFrame || s.hasCached || hdSlot?.hasFrame == true) null else s.statusText ?: loading
                listOf(TileState(s.camera, visibleStatus, s.isError, 0f, 0f, viewW.toFloat(), viewH.toFloat()))
            }
        } else {
            gridSlots.map { s ->
                val visibleStatus = if (s.hasFrame || s.hasCached) null else s.statusText ?: loading
                TileState(s.camera, visibleStatus, s.isError, s.rectL, s.rectT, s.rectR, s.rectB)
            }
        }
        cb(list)
    }

    private fun notifyOverlay() {
        if (overlayQueued.compareAndSet(false, true)) mainHandler.post(updateOverlay)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        programCopy = buildProgram(FRAGMENT_COPY)
        programSwap = buildProgram(FRAGMENT_SWAP)
        program2d = buildProgram(FRAGMENT_2D)
        copyLocs = createLocs(programCopy)
        swapLocs = createLocs(programSwap)
        tex2dLocs = createLocs(program2d)
        snapFbo = 0
        snapTex = 0
        glReady.set(true)

        val current = ArrayList(gridSlots)
        val token = sessionToken
        current.forEach { initSlotGl(it) }
        if (current.isNotEmpty()) {
            mainHandler.post {
                if (token != sessionToken || isFullscreen) return@post
                startGridStreams(current)
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width.coerceAtLeast(1)
        viewH = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewW, viewH)
        computeLayout()
        notifyOverlay()
        scheduleRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        renderQueued.set(false)
        val now = SystemClock.uptimeMillis()
        val dt = if (lastAnimTickMs == 0L) 16L else (now - lastAnimTickMs).coerceIn(1L, 50L)
        lastAnimTickMs = now
        var keepAnimating = false

        // 1. Expand / collapse animation (Grid <-> Fullscreen) using Iyal TV HomeTheme.EASE.
        if (expandStartMs != 0L) {
            val raw = ((now - expandStartMs).toFloat() / expandDurMs).coerceIn(0f, 1f)
            val eased = EASE.getInterpolation(raw)
            expandVal = expandFrom + (expandTo - expandFrom) * eased
            if (raw < 1f) keepAnimating = true else {
                expandVal = expandTo
                expandStartMs = 0L
            }
        }

        // 2. Fullscreen left/right slide crossfade.
        if (slideStartMs != 0L) {
            val raw = ((now - slideStartMs).toFloat() / slideMs).coerceIn(0f, 1f)
            slideVal = EASE.getInterpolation(raw)
            if (raw < 1f) keepAnimating = true else {
                slideVal = 1f
                slideStartMs = 0L
                prevFullIndex = focusedIndex
            }
        }

        // 3. Drain all dirty SurfaceTextures first so frames stay crisp & in sync.
        for (i in gridSlots.indices) {
            val s = gridSlots.getOrNull(i) ?: continue
            val st = s.surfaceTexture ?: continue
            if (s.dirty.compareAndSet(true, false)) {
                runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(s.texMatrix)
                }
            }
            if (singleHwMode && !isFullscreen && i != focusedIndex && s.cacheUploaded) {
                s.hasFrame = false
                s.liveAlpha = 0f
            }
            if (s.pendingPollBitmap.get() != null) {
                applyPendingPollTexture(s)
            }
            if (s.liveFadeStartMs != 0L && s.liveAlpha < 1f) {
                if (liveFadeMs <= 0L) {
                    s.liveAlpha = 1f
                } else {
                    val raw = ((now - s.liveFadeStartMs).toFloat() / liveFadeMs).coerceIn(0f, 1f)
                    s.liveAlpha = EASE.getInterpolation(raw)
                    if (raw < 1f) keepAnimating = true else s.liveAlpha = 1f
                }
            }
            val targetFocus = if (!isFullscreen && i == focusedIndex) 1f else 0f
            val diff = targetFocus - s.focusAmt
            if (!nexusMode && abs(diff) > 0.005f) {
                val rate = if (targetFocus > s.focusAmt) dt / FOCUS_UP_MS else dt / FOCUS_DOWN_MS
                s.focusAmt = (s.focusAmt + diff * min(1f, rate * 3.2f)).coerceIn(0f, 1f)
                keepAnimating = true
            } else {
                s.focusAmt = targetFocus
            }
        }
        val hd = hdSlot
        if (hd != null && !hd.released) {
            val st = hd.surfaceTexture
            if (st != null && hd.dirty.compareAndSet(true, false)) {
                runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(hd.texMatrix)
                }
            }
            if (hd.liveFadeStartMs != 0L && hd.liveAlpha < 1f) {
                if (hdFadeMs <= 0L) {
                    hd.liveAlpha = 1f
                } else {
                    val raw = ((now - hd.liveFadeStartMs).toFloat() / hdFadeMs).coerceIn(0f, 1f)
                    hd.liveAlpha = EASE.getInterpolation(raw)
                    if (raw < 1f) keepAnimating = true else hd.liveAlpha = 1f
                }
            }
        }

        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val count = gridSlots.size
        if (count == 0) return

        val exp = expandVal
        val radiusBase = if (count == 1) 0f else 20f * density
        val strokeBase = if (count == 1) 0f else 4f * density

        if (exp >= 0.999f) {
            // Pure fullscreen (with optional Left/Right slide crossfade and HD crossfade).
            if (slideVal < 0.999f && prevFullIndex in 0 until count && prevFullIndex != focusedIndex) {
                val outSlot = gridSlots[prevFullIndex]
                val shiftOut = -fullSlideDir * viewW * 0.16f * slideVal
                drawSlotFitted(outSlot, shiftOut, 0f, viewW.toFloat(), viewH.toFloat(), 0f, 0f, 1f - slideVal)
            }
            val inSlot = gridSlots.getOrNull(focusedIndex)
            if (inSlot != null) {
                val shiftIn = if (slideVal < 0.999f) fullSlideDir * viewW * 0.16f * (1f - slideVal) else 0f
                drawSlotFitted(inSlot, shiftIn, 0f, viewW.toFloat(), viewH.toFloat(), 0f, 0f, if (slideVal < 0.999f) slideVal else 1f)
                if (hd != null && !hd.released && hd.hasFrame && hd.texId != 0 && slideVal >= 0.999f) {
                    drawLiveOnly(hd, 0f, 0f, viewW.toFloat(), viewH.toFloat(), 0f, 0f, hd.liveAlpha)
                }
            }
        } else {
            // Grid view OR mid-transition expand/collapse: draw unfocused tiles first, focused tile on top!
            val bgAlpha = (1f - 0.90f * exp).coerceIn(0f, 1f)
            if (bgAlpha > 0.01f) {
                for (i in 0 until count) {
                    if (i == focusedIndex) continue
                    val s = gridSlots.getOrNull(i) ?: continue
                    val scale = 1f + 0.022f * s.focusAmt - 0.03f * exp
                    drawGridSlot(s, scale, radiusBase, strokeBase * s.focusAmt, bgAlpha)
                }
            }
            val focusSlot = gridSlots.getOrNull(focusedIndex)
            if (focusSlot != null) {
                val l = focusSlot.rectL * (1f - exp)
                val t = focusSlot.rectT * (1f - exp)
                val r = focusSlot.rectR + (viewW - focusSlot.rectR) * exp
                val b = focusSlot.rectB + (viewH - focusSlot.rectB) * exp
                val w = max(1f, r - l)
                val h = max(1f, b - t)
                val scale = 1f + (0.022f * focusSlot.focusAmt) * (1f - exp)
                val rad = radiusBase * (1f - exp)
                val str = strokeBase * focusSlot.focusAmt * (1f - exp)
                drawSlotFitted(
                    slot = focusSlot,
                    left = l - w * (scale - 1f) * 0.5f,
                    top = t - h * (scale - 1f) * 0.5f,
                    width = w * scale,
                    height = h * scale,
                    radiusPx = rad,
                    strokePx = str,
                    alpha = 1f,
                )
            }
        }

        if (keepAnimating && animationQueued.compareAndSet(false, true)) {
            postOnAnimation(nextAnimationFrame)
        }
    }

    private fun drawGridSlot(s: Slot, scale: Float, radiusPx: Float, strokePx: Float, alpha: Float) {
        val cellW = max(1f, s.rectR - s.rectL)
        val cellH = max(1f, s.rectB - s.rectT)
        val w = cellW * scale
        val h = cellH * scale
        val l = s.rectL - (w - cellW) * 0.5f
        val t = s.rectT - (h - cellH) * 0.5f
        drawSlotFitted(s, l, t, w, h, radiusPx, strokePx, alpha)
    }

    private fun drawSlotFitted(
        slot: Slot,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radiusPx: Float,
        strokePx: Float,
        alpha: Float,
    ) {
        val cellAspect = width / max(1f, height)
        val vidAspect = slot.aspect.coerceAtLeast(0.1f)
        val drawW: Float
        val drawH: Float
        if (cellAspect > vidAspect) {
            drawH = height
            drawW = height * vidAspect
        } else {
            drawW = width
            drawH = width / vidAspect
        }
        val vpX = (left + (width - drawW) * 0.5f).toInt()
        val vpY = (viewH - (top + (height + drawH) * 0.5f)).toInt()
        val vpW = drawW.toInt().coerceAtLeast(1)
        val vpH = drawH.toInt().coerceAtLeast(1)
        val r = min(radiusPx, min(vpW, vpH) * 0.25f)

        GLES20.glViewport(vpX, vpY, vpW, vpH)

        // Draw cached snapshot beneath live video until liveAlpha reaches 1f (instant frame 0!).
        if (slot.cacheUploaded && slot.cacheTexId != 0 && (!slot.hasFrame || slot.liveAlpha < 0.999f)) {
            val l2d = tex2dLocs
            if (l2d != null) {
                drawQuad(
                    l2d,
                    GLES20.GL_TEXTURE_2D,
                    slot.cacheTexId,
                    if (slot.cacheFlipY) flipYMat else identityMat,
                    vpW,
                    vpH,
                    r,
                    strokePx,
                    alpha,
                )
            }
        }
        if (slot.hasFrame && slot.texId != 0) {
            val locs = (if (slot.swapUv) swapLocs else copyLocs) ?: return
            drawQuad(
                locs = locs,
                texTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                texId = slot.texId,
                texMatrix = slot.texMatrix,
                vpW = vpW,
                vpH = vpH,
                radiusPx = r,
                strokePx = strokePx,
                alpha = alpha * slot.liveAlpha,
            )
        }
    }

    private fun drawLiveOnly(
        slot: Slot,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radiusPx: Float,
        strokePx: Float,
        alpha: Float,
    ) {
        val locs = (if (slot.swapUv) swapLocs else copyLocs) ?: return
        val cellAspect = width / max(1f, height)
        val vidAspect = slot.aspect.coerceAtLeast(0.1f)
        val drawW: Float
        val drawH: Float
        if (cellAspect > vidAspect) {
            drawH = height
            drawW = height * vidAspect
        } else {
            drawW = width
            drawH = width / vidAspect
        }
        val vpX = (left + (width - drawW) * 0.5f).toInt()
        val vpY = (viewH - (top + (height + drawH) * 0.5f)).toInt()
        val vpW = drawW.toInt().coerceAtLeast(1)
        val vpH = drawH.toInt().coerceAtLeast(1)
        GLES20.glViewport(vpX, vpY, vpW, vpH)
        drawQuad(locs, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, slot.texId, slot.texMatrix, vpW, vpH, radiusPx, strokePx, alpha)
    }

    private fun drawQuad(
        locs: ProgramLocs,
        texTarget: Int,
        texId: Int,
        texMatrix: FloatArray,
        vpW: Int,
        vpH: Int,
        radiusPx: Float,
        strokePx: Float,
        alpha: Float,
    ) {
        GLES20.glUseProgram(locs.program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(texTarget, texId)
        GLES20.glUniformMatrix4fv(locs.uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform2f(locs.uSize, vpW.toFloat(), vpH.toFloat())
        GLES20.glUniform1f(locs.uRadius, radiusPx)
        GLES20.glUniform1f(locs.uStroke, strokePx)
        GLES20.glUniform1f(locs.uAlpha, alpha)

        vertexBuf.position(0)
        GLES20.glEnableVertexAttribArray(locs.aPos)
        GLES20.glVertexAttribPointer(locs.aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        uvBuf.position(0)
        GLES20.glEnableVertexAttribArray(locs.aTex)
        GLES20.glVertexAttribPointer(locs.aTex, 2, GLES20.GL_FLOAT, false, 0, uvBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(locs.aPos)
        GLES20.glDisableVertexAttribArray(locs.aTex)
    }

    override fun onPause() {
        stopAll()
        glReady.set(false)
        super.onPause()
    }

    override fun onDetachedFromWindow() {
        stopAll()
        glReady.set(false)
        super.onDetachedFromWindow()
    }

    private fun buildProgram(fragmentSrc: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
    }

    private fun createLocs(program: Int) = ProgramLocs(
        program = program,
        aPos = GLES20.glGetAttribLocation(program, "aPos"),
        aTex = GLES20.glGetAttribLocation(program, "aTex"),
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix"),
        uSize = GLES20.glGetUniformLocation(program, "uSize"),
        uRadius = GLES20.glGetUniformLocation(program, "uRadius"),
        uStroke = GLES20.glGetUniformLocation(program, "uStroke"),
        uAlpha = GLES20.glGetUniformLocation(program, "uAlpha"),
    )

    private fun compile(type: Int, src: String): Int = GLES20.glCreateShader(type).also {
        GLES20.glShaderSource(it, src)
        GLES20.glCompileShader(it)
    }

    private fun failureReason(message: String?): Int {
        val text = message.orEmpty().lowercase()
        return when {
            "timed out" in text || "timeout" in text -> R.string.camera_timeout
            "failed to connect" in text || "refused" in text || "unreachable" in text ||
                "no route" in text || "unknownhost" in text || "unable to resolve" in text -> R.string.camera_unreachable
            else -> R.string.connection_failed
        }
    }

    private companion object {
        const val FIRST_FRAME_TIMEOUT_MS = 20_000L
        const val EXPAND_IN_MS = 320L
        const val EXPAND_OUT_MS = 260L
        const val SLIDE_MS = 240L
        const val LIVE_FADE_MS = 180L
        const val HD_FADE_MS = 200L
        const val HD_UPGRADE_DELAY_MS = 200L
        const val SNAP_POLL_MS = 280L
        const val FOCUS_UP_MS = 220f
        const val FOCUS_DOWN_MS = 100f

        // Exact Iyal TV HomeTheme.EASE curve (fast crisp launch, silky settle, zero bounce).
        val EASE = PathInterpolator(0.04f, 0.89f, 0.18f, 0.99f)

        val QUAD_POS = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val QUAD_UV = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            varying vec2 vNorm;
            void main() {
                gl_Position = aPos;
                vTex = (uTexMatrix * aTex).xy;
                vNorm = aTex.xy;
            }
        """

        const val ROUNDED_HELPERS = """
            float roundBox(vec2 p, vec2 b, float r) {
                vec2 q = abs(p) - b + vec2(r);
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }
        """

        const val ROUNDED_OUT = """
            if (uRadius > 0.5 || uStroke > 0.5) {
                vec2 p = (vNorm - 0.5) * uSize;
                float d = roundBox(p, uSize * 0.5, uRadius);
                float edge = uRadius > 0.5 ? (1.0 - smoothstep(-1.0, 1.0, d)) : 1.0;
                if (uStroke > 0.5) {
                    float inner = smoothstep(-uStroke - 1.0, -uStroke + 1.0, d);
                    c = mix(c, vec3(0.95), inner);
                }
                gl_FragColor = vec4(c, edge * uAlpha);
            } else {
                gl_FragColor = vec4(c, uAlpha);
            }
        """

        const val FRAGMENT_COPY = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform vec2 uSize;
            uniform float uRadius;
            uniform float uStroke;
            uniform float uAlpha;
            varying vec2 vTex;
            varying vec2 vNorm;
            $ROUNDED_HELPERS
            void main() {
                vec3 c = texture2D(uTex, vTex).rgb;
                $ROUNDED_OUT
            }
        """

        const val FRAGMENT_2D = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uSize;
            uniform float uRadius;
            uniform float uStroke;
            uniform float uAlpha;
            varying vec2 vTex;
            varying vec2 vNorm;
            $ROUNDED_HELPERS
            void main() {
                vec3 c = texture2D(uTex, vTex).rgb;
                $ROUNDED_OUT
            }
        """

        // Exact BT.709 RGB-space Cb <-> Cr swap (column-major), branch-free.
        const val FRAGMENT_SWAP = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform vec2 uSize;
            uniform float uRadius;
            uniform float uStroke;
            uniform float uAlpha;
            varying vec2 vTex;
            varying vec2 vNorm;
            $ROUNDED_HELPERS
            void main() {
                vec3 raw = texture2D(uTex, vTex).rgb;
                const mat3 swapCbCr709 = mat3(
                    0.0322,  0.1726,  1.1404,
                    0.1082,  0.9807, -0.1275,
                    0.8596, -0.1533, -0.0129
                );
                vec3 c = clamp(swapCbCr709 * raw, 0.0, 1.0);
                $ROUNDED_OUT
            }
        """
    }
}
