package dev.andreyneto.camerinha

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.LocaleList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure native Android Views Activity (zero Compose, zero OverlayService, zero auto-PiP popups).
 * - Always opens in Multiview (Grid) by default when cameras exist (pre-focuses last-watched tile).
 * - Single shared EGL CameraStageView keeps grid streams warm across Grid <-> Fullscreen transitions,
 *   animates smoothly with Iyal TV's HomeTheme.EASE curve, and caches tiny RGB_565 snapshots across
 *   Settings / backgrounding for zero black-flash returns.
 * - Direct native port of Iyal TV Home's LauncherSettingsPanel (borderless, inline language picker,
 *   directional swaps, smooth in-place alpha open/close).
 */
class MainActivity : Activity() {

    private enum class Mode { Grid, Full, Settings, Empty }

    private lateinit var store: CameraStore
    private lateinit var root: FrameLayout
    private lateinit var stage: CameraStageView
    private lateinit var statusLayer: FrameLayout
    private lateinit var fullChip: LinearLayout
    private lateinit var fullChipDot: View
    private lateinit var fullChipLabel: TextView
    private lateinit var settingsPanel: SettingsPanelView
    private lateinit var settingsController: SettingsController
    private lateinit var emptyView: LinearLayout

    private var fontRegular: Typeface? = null
    private var fontMedium: Typeface? = null
    private val ease = PathInterpolator(0.04f, 0.89f, 0.18f, 0.99f)

    private var cameras: List<Camera> = emptyList()
    private var mode: Mode = Mode.Grid
    private var focusedIndex: Int = 0
    private var lastViewedId: String? = null
    private var started = false
    private var okDownAt = 0L
    private var okLongFired = false
    private val okLongRunnable = Runnable {
        if (okDownAt != 0L && !okLongFired && mode == Mode.Grid) {
            okLongFired = true
            openSettings()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        fontRegular = runCatching { ResourcesCompat.getFont(this, R.font.elvansans_regular) }.getOrNull()
        fontMedium = runCatching { ResourcesCompat.getFont(this, R.font.elvansans_medium) }.getOrNull()

        store = CameraStore(this)
        cameras = store.load()
        lastViewedId = store.lastViewedId
        addCameraFromIntent(intent)

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isSoundEffectsEnabled = true
        }

        stage = CameraStageView(this).apply {
            isFocusable = false
            setGridAudio(store.gridAudio)
            onOverlayChanged = { tiles -> renderStatusOverlay(tiles) }
        }
        root.addView(stage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        statusLayer = FrameLayout(this).apply { isFocusable = false }
        root.addView(statusLayer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // Fullscreen-only bottom-left name chip (hidden in multiview).
        fullChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(18), dp(8))
            background = GradientDrawable().apply {
                setColor(0xB8000000.toInt())
                cornerRadius = dp(20).toFloat()
            }
            visibility = View.GONE
            alpha = 0f
        }
        fullChipDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF32D74B.toInt())
            }
        }
        fullChip.addView(fullChipDot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) })
        fullChipLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xFFF5F5F7.toInt())
            typeface = fontMedium
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        fullChip.addView(fullChipLabel)
        root.addView(
            fullChip,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                marginStart = dp(48)
                bottomMargin = dp(27)
            },
        )

        settingsPanel = SettingsPanelView(this).apply { visibility = View.GONE }
        root.addView(settingsPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        settingsController = SettingsController(
            activity = this,
            panel = settingsPanel,
            getCameras = { cameras },
            setCameras = { list ->
                cameras = list
                store.save(list)
                focusedIndex = focusedIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
            },
            getGridAudio = { store.gridAudio },
            setGridAudio = { enabled ->
                store.gridAudio = enabled
                stage.setGridAudio(enabled)
            },
            onExit = { exitSettings() },
            onLanguageChanged = { code -> applyLocaleInPlace(code) },
        )

        emptyView = buildEmptyView(density)
        root.addView(emptyView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        setContentView(root)

        // Default launch is ALWAYS Multiview (Grid), pre-focusing the last-watched camera.
        val lastIdx = cameras.indexOfFirst { it.id == lastViewedId }
        if (cameras.isEmpty()) {
            mode = Mode.Empty
        } else {
            focusedIndex = if (lastIdx >= 0) lastIdx else 0
            mode = Mode.Grid
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        stage.onResume()
        applyMode(animateChip = false)
    }

    override fun onStop() {
        started = false
        root.removeCallbacks(okLongRunnable)
        okDownAt = 0L
        stage.stopAll()
        stage.onPause()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            CameraFrameCache.clear()
        }
    }

    override fun onDestroy() {
        settingsController.dispose()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        addCameraFromIntent(intent)
        if (started && mode != Mode.Settings) showGridOrEmpty()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Intentionally no PiP / overlay popup when exiting the app.
    }

    @Suppress("DEPRECATION")
    private fun applyLocaleInPlace(code: String) {
        LocaleHelper.set(this, code)
        val locale = if (code.isBlank()) {
            Resources.getSystem().configuration.locales[0]
        } else {
            Locale.forLanguageTag(code)
        }
        Locale.setDefault(locale)
        val config = Configuration(resources.configuration)
        config.setLocales(LocaleList(locale))
        resources.updateConfiguration(config, resources.displayMetrics)
        // Refresh empty-state strings too so switching back with 0 cameras matches immediately.
        val idx = root.indexOfChild(emptyView)
        if (idx >= 0) {
            val wasVisible = emptyView.visibility
            root.removeViewAt(idx)
            emptyView = buildEmptyView(resources.displayMetrics.density).apply { visibility = wasVisible }
            root.addView(emptyView, idx, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
    }

    private fun applyMode(animateChip: Boolean = true) {
        if (!started) return
        when (mode) {
            Mode.Empty -> {
                stage.stopAll()
                stage.visibility = View.GONE
                statusLayer.visibility = View.GONE
                hideFullChip(immediate = true)
                settingsPanel.visibility = View.GONE
                emptyView.visibility = View.VISIBLE
                emptyView.findViewWithTag<View>("empty_primary")?.requestFocus()
            }
            Mode.Grid -> {
                if (cameras.isEmpty()) { mode = Mode.Empty; applyMode(false); return }
                focusedIndex = focusedIndex.coerceIn(0, cameras.lastIndex)
                emptyView.visibility = View.GONE
                hideFullChip(immediate = !animateChip)
                stage.visibility = View.VISIBLE
                statusLayer.visibility = View.VISIBLE
                stage.showGrid(cameras, focusedIndex)
            }
            Mode.Full -> {
                if (cameras.isEmpty()) { mode = Mode.Empty; applyMode(false); return }
                focusedIndex = focusedIndex.coerceIn(0, cameras.lastIndex)
                val cam = cameras[focusedIndex]
                lastViewedId = cam.id
                store.lastViewedId = cam.id
                emptyView.visibility = View.GONE
                settingsPanel.visibility = View.GONE
                stage.visibility = View.VISIBLE
                statusLayer.visibility = View.VISIBLE
                fullChipLabel.text = cam.name
                showFullChip(animate = animateChip)
                stage.enterFullscreen(cameras, focusedIndex)
            }
            Mode.Settings -> {
                emptyView.visibility = View.GONE
                hideFullChip(immediate = true)
                statusLayer.visibility = View.GONE
                stage.stopAll()
                stage.visibility = View.GONE
                settingsPanel.fadeOpen()
            }
        }
    }

    private fun showFullChip(animate: Boolean) {
        fullChip.animate().cancel()
        fullChip.visibility = View.VISIBLE
        if (animate) {
            fullChip.alpha = 0f
            fullChip.translationY = 12f * resources.displayMetrics.density
            fullChip.animate().alpha(1f).translationY(0f).setDuration(240L).setInterpolator(ease).start()
        } else {
            fullChip.alpha = 1f
            fullChip.translationY = 0f
        }
    }

    private fun hideFullChip(immediate: Boolean) {
        fullChip.animate().cancel()
        if (immediate || fullChip.visibility != View.VISIBLE) {
            fullChip.visibility = View.GONE
            fullChip.alpha = 0f
            return
        }
        fullChip.animate().alpha(0f).translationY(10f * resources.displayMetrics.density)
            .setDuration(140L).withEndAction {
                fullChip.visibility = View.GONE
                fullChip.translationY = 0f
            }.start()
    }

    private fun showGridOrEmpty() {
        settingsPanel.visibility = View.GONE
        mode = if (cameras.isEmpty()) Mode.Empty else Mode.Grid
        applyMode(animateChip = true)
    }

    private fun exitSettings() {
        if (cameras.isEmpty()) {
            settingsPanel.fadeClose {
                mode = Mode.Empty
                applyMode(animateChip = false)
            }
            return
        }
        // Start stage right behind the fading Settings panel so cached frames appear with 0ms black flash!
        focusedIndex = focusedIndex.coerceIn(0, cameras.lastIndex)
        mode = Mode.Grid
        emptyView.visibility = View.GONE
        hideFullChip(immediate = true)
        stage.visibility = View.VISIBLE
        statusLayer.visibility = View.VISIBLE
        stage.showGrid(cameras, focusedIndex)
        settingsPanel.fadeClose {}
    }

    private fun openSettings(startAtDiscovery: Boolean = false, startNewCamera: Boolean = false) {
        mode = Mode.Settings
        settingsController.start(startAtDiscovery = startAtDiscovery, startNewCamera = startNewCamera)
        applyMode(animateChip = false)
    }

    private var visibleStatuses: List<CameraStageView.TileState> = emptyList()
    private var statusMode: Mode? = null

    private fun renderStatusOverlay(tiles: List<CameraStageView.TileState>) {
        val visible = if (mode == Mode.Grid || mode == Mode.Full) tiles.filter { it.statusText != null } else emptyList()
        if (visible == visibleStatuses && (visible.isEmpty() || mode == statusMode)) return
        statusMode = mode
        visibleStatuses = visible
        statusLayer.removeAllViews()
        if (visible.isEmpty()) return
        val density = resources.displayMetrics.density
        visible.forEach { t ->
            val text = t.statusText ?: return@forEach // Playing or cached tiles stay completely clean.
            val w = (t.right - t.left).roundToInt().coerceAtLeast(1)
            val h = (t.bottom - t.top).roundToInt().coerceAtLeast(1)
            val box = FrameLayout(this)
            if (t.isError) {
                val message = TextView(this).apply {
                    this.text = if (mode == Mode.Grid) "${t.camera.name}\n$text" else text
                    gravity = Gravity.CENTER
                    textSize = 13f
                    setTextColor(0xFFFFD8D4.toInt())
                    typeface = fontRegular
                    includeFontPadding = false
                    val x = (14 * density).roundToInt()
                    val y = (8 * density).roundToInt()
                    setPadding(x, y, x, y)
                    background = GradientDrawable().apply {
                        setColor(0xD94A1815.toInt())
                        cornerRadius = 12 * density
                    }
                }
                box.addView(message, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            } else {
                val size = (32 * density).roundToInt()
                val spinner = android.widget.ProgressBar(this).apply {
                    contentDescription = text
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(0xfff3e4d0.toInt())
                }
                box.addView(spinner, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
            }
            statusLayer.addView(
                box,
                FrameLayout.LayoutParams(w, h).apply {
                    leftMargin = t.left.roundToInt()
                    topMargin = t.top.roundToInt()
                },
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS) {
            if (event.action == KeyEvent.ACTION_UP && mode != Mode.Settings) openSettings()
            return true
        }
        if (mode == Mode.Settings || mode == Mode.Empty) {
            return super.dispatchKeyEvent(event)
        }
        if (mode == Mode.Grid) return handleGridKey(event)
        if (mode == Mode.Full) return handleFullKey(event)
        return super.dispatchKeyEvent(event)
    }

    private fun handleGridKey(event: KeyEvent): Boolean {
        val count = cameras.size
        if (count == 0) return true
        val cols = when {
            count <= 1 -> 1
            count == 2 -> 2
            count <= 4 -> 2
            count <= 6 -> 3
            else -> ceil(sqrt(count.toDouble())).toInt().coerceAtLeast(3)
        }
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> moveGridFocus(1, 0, cols, count, SoundEffectConstants.NAVIGATION_RIGHT)
                KeyEvent.KEYCODE_DPAD_LEFT -> moveGridFocus(-1, 0, cols, count, SoundEffectConstants.NAVIGATION_LEFT)
                KeyEvent.KEYCODE_DPAD_DOWN -> moveGridFocus(0, 1, cols, count, SoundEffectConstants.NAVIGATION_DOWN)
                KeyEvent.KEYCODE_DPAD_UP -> moveGridFocus(0, -1, cols, count, SoundEffectConstants.NAVIGATION_UP)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.isLongPress || (event.flags and KeyEvent.FLAG_LONG_PRESS) != 0) {
                        okLongFired = true
                        root.removeCallbacks(okLongRunnable)
                        openSettings()
                    } else if (event.repeatCount == 0) {
                        okDownAt = event.downTime
                        okLongFired = false
                        root.removeCallbacks(okLongRunnable)
                        root.postDelayed(okLongRunnable, 550L)
                    }
                }
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_UP) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    root.removeCallbacks(okLongRunnable)
                    val wasLong = okLongFired
                    okDownAt = 0L
                    okLongFired = false
                    if (!wasLong) {
                        root.playSoundEffect(SoundEffectConstants.CLICK)
                        mode = Mode.Full
                        applyMode(animateChip = true)
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        return true
    }

    private fun moveGridFocus(dx: Int, dy: Int, cols: Int, count: Int, sound: Int) {
        val row = focusedIndex / cols
        val col = focusedIndex % cols
        val rows = ceil(count.toDouble() / cols).toInt()
        val newCol = (col + dx).coerceIn(0, cols - 1)
        val newRow = (row + dy).coerceIn(0, rows - 1)
        val candidate = (newRow * cols + newCol).coerceAtMost(count - 1)
        if (candidate != focusedIndex) {
            focusedIndex = candidate
            stage.setFocusedIndex(candidate)
            root.playSoundEffect(sound)
        }
    }

    private fun handleFullKey(event: KeyEvent): Boolean {
        val count = cameras.size
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    root.playSoundEffect(SoundEffectConstants.CLICK)
                    mode = Mode.Grid
                    applyMode(animateChip = true)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN && count > 1) {
                    focusedIndex = (focusedIndex + 1) % count
                    val cam = cameras[focusedIndex]
                    lastViewedId = cam.id
                    store.lastViewedId = cam.id
                    fullChipLabel.text = cam.name
                    root.playSoundEffect(SoundEffectConstants.NAVIGATION_RIGHT)
                    stage.switchFullscreen(focusedIndex, forward = true)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.action == KeyEvent.ACTION_DOWN && count > 1) {
                    focusedIndex = (focusedIndex - 1 + count) % count
                    val cam = cameras[focusedIndex]
                    lastViewedId = cam.id
                    store.lastViewedId = cam.id
                    fullChipLabel.text = cam.name
                    root.playSoundEffect(SoundEffectConstants.NAVIGATION_LEFT)
                    stage.switchFullscreen(focusedIndex, forward = false)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun buildEmptyView(density: Float): LinearLayout {
        fun dp(v: Int): Int = (v * density).roundToInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(48), dp(27), dp(48), dp(27))
            val icon = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_videocam)
                setColorFilter(0xFF8E8E93.toInt(), PorterDuff.Mode.SRC_IN)
                background = GradientDrawable().apply {
                    setColor(0xFF2C2C2E.toInt())
                    cornerRadius = dp(28).toFloat()
                }
                setPadding(dp(22), dp(22), dp(22), dp(22))
            }
            addView(icon, LinearLayout.LayoutParams(dp(92), dp(92)))
            addView(
                TextView(this@MainActivity).apply {
                    text = getString(R.string.empty_title)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    setTextColor(Color.WHITE)
                    typeface = fontMedium
                    gravity = Gravity.CENTER
                    setPadding(0, dp(20), 0, dp(8))
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = getString(R.string.empty_body)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(0xFF9AA0A6.toInt())
                    typeface = fontRegular
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, dp(24))
                },
            )
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            fun pill(label: String, tagName: String, onClick: () -> Unit): TextView {
                return TextView(this@MainActivity).apply {
                    tag = tagName
                    text = label
                    isFocusable = true
                    isClickable = true
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = fontMedium
                    setPadding(dp(24), dp(12), dp(24), dp(12))
                    val restBg = GradientDrawable().apply { setColor(0xFF2C2C2E.toInt()); cornerRadius = dp(26).toFloat() }
                    val focusBg = GradientDrawable().apply { setColor(0xFFF2F2F2.toInt()); cornerRadius = dp(26).toFloat() }
                    background = restBg
                    setTextColor(Color.WHITE)
                    setOnFocusChangeListener { _, hasFocus ->
                        background = if (hasFocus) focusBg else restBg
                        setTextColor(if (hasFocus) Color.BLACK else Color.WHITE)
                        animate().scaleX(if (hasFocus) 1.04f else 1f).scaleY(if (hasFocus) 1.04f else 1f)
                            .setDuration(if (hasFocus) 220L else 100L).setInterpolator(ease).start()
                    }
                    setOnClickListener { onClick() }
                }
            }
            row.addView(pill(getString(R.string.search_network), "empty_primary") { openSettings(startAtDiscovery = true) })
            row.addView(View(this@MainActivity), LinearLayout.LayoutParams(dp(12), 1))
            row.addView(pill(getString(R.string.add_manually), "empty_manual") { openSettings(startNewCamera = true) })
            addView(row)
        }
    }

    private fun addCameraFromIntent(intent: Intent?) {
        val name = intent?.getStringExtra("name")?.trim().orEmpty()
        val url = intent?.getStringExtra("url")?.trim().orEmpty()
        if (name.isEmpty() || url.isEmpty()) return
        val sub = intent?.getStringExtra("sub")?.trim().orEmpty()
        val existing = cameras.firstOrNull { it.name == name }
        cameras = if (existing != null) cameras.map { if (it === existing) it.copy(url = url, subUrl = sub) else it }
        else cameras + Camera(name = name, url = url, subUrl = sub)
        store.save(cameras)
        intent?.removeExtra("url")
    }
}
