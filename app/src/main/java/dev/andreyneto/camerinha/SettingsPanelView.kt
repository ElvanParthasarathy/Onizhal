package dev.andreyneto.camerinha

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Exact 1:1 native-Views port of Iyal TV Home's LauncherSettingsPanel:
 * - radial #49494B -> #1F1F1F backdrop (stays rock-solid during page swaps)
 * - left 360 identity pane (top pad 186dp, icon 136dp, title 26sp)
 * - middle 300 translucent sliding list (LIST_TOP 58dp, ROW_HEIGHT 64dp, SELECTOR_TOP 184dp,
 *   stickyHeader bottom pad 33dp, borderless rows, crisp checkmarks for inline selections)
 * - right 300 translucent detail pane (padding 40/202/60/40dp, lineSpacing 2dp / 1.07x)
 * - exact Iyal TV animations: DecelerateInterpolator(1.5f) 200ms scroll, pure 150ms alpha swap,
 *   350ms debounced 150ms detail fade, 100ms press blink, 350ms in-place alpha open/close
 */
class SettingsPanelView(context: Context) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val fontRegular: Typeface? = runCatching { ResourcesCompat.getFont(context, R.font.elvansans_regular) }.getOrNull()
    private val fontMedium: Typeface? = runCatching { ResourcesCompat.getFont(context, R.font.elvansans_medium) }.getOrNull()

    private val scrollEase = DecelerateInterpolator(1.5f)
    private val windowEase = AccelerateDecelerateInterpolator()
    private val symbol: ImageView
    private val category: TextView
    private val stickyHeader: TextView
    private val viewport: FrameLayout
    private val rowsClip: FrameLayout
    private val host: FrameLayout
    private val rows: LinearLayout
    private val selector: View
    private val detailScroll: ScrollView
    private val detail: TextView

    private var selected: View? = null
    private var scrollAnim: ValueAnimator? = null
    private var pageHint: CharSequence = ""
    private var pendingDetail: CharSequence? = null
    private var shownDetail: CharSequence? = null
    private var hiding = false
    private val detailSwap = Runnable { pendingDetail?.let { showDetail(it, fade = true) } }

    var onBack: (() -> Unit)? = null

    init {
        orientation = HORIZONTAL
        background = SettingsBgDrawable(density)

        val identity = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(186), 0, 0)
        }
        addView(identity, col(360))
        symbol = ImageView(context).apply { setColorFilter(ICON_UNFOCUSED) }
        identity.addView(symbol, LayoutParams(dp(136), dp(136)))
        category = TextView(context).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(ICON_UNFOCUSED)
            typeface = fontRegular
            setPadding(0, dp(8), 0, 0)
        }
        identity.addView(category, LayoutParams(dp(256), LayoutParams.WRAP_CONTENT))

        viewport = FrameLayout(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x661C1C1C, 0x662B2B2B),
            )
        }
        addView(viewport, col(300))

        selector = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0xFFF0F0F0.toInt(), 0xFFDADADA.toInt()),
            )
            alpha = 0f
        }
        viewport.addView(
            selector,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT_DP)).apply {
                topMargin = dp(SELECTOR_TOP_DP)
            },
        )

        stickyHeader = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ICON_UNFOCUSED)
            typeface = fontMedium
            gravity = Gravity.BOTTOM or Gravity.START
            setPaddingRelative(dp(24), 0, dp(25), dp(33))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        viewport.addView(
            stickyHeader,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT_DP)).apply {
                topMargin = dp(LIST_TOP_DP)
            },
        )

        rowsClip = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
        }
        viewport.addView(
            rowsClip,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                topMargin = dp(ROWS_CLIP_TOP_DP)
            },
        )

        host = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            }
        }
        rowsClip.addView(host, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        rows = LinearLayout(context).apply {
            orientation = VERTICAL
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyRowColors() }
        }
        host.addView(rows, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            isFocusable = false
            isFillViewport = true
            setBackgroundColor(0x661A1A1A)
        }
        addView(detailScroll, col(300))

        detail = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(TEXT_UNFOCUSED)
            typeface = fontRegular
            setLineSpacing(dp(2).toFloat(), 1.07f)
            setPadding(dp(40), dp(202), dp(60), dp(40))
        }
        detailScroll.addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun dp(v: Int): Int = (density * v).roundToInt()
    private fun col(weight: Int) = LayoutParams(0, LayoutParams.MATCH_PARENT, weight.toFloat())

    /** Matches Iyal TV / stock Fire TV SettingsWindowAnimationStyle: 350ms in-place alpha fade. */
    fun fadeOpen() {
        hiding = false
        animate().cancel()
        visibility = VISIBLE
        alpha = 0f
        animate().alpha(1f).setDuration(WINDOW_FADE_MS).setInterpolator(windowEase).start()
    }

    /** Matches Iyal TV / stock Fire TV SettingsWindowAnimationStyle: 350ms in-place alpha fade. */
    fun fadeClose(onDone: () -> Unit) {
        if (visibility != VISIBLE || hiding) {
            onDone()
            return
        }
        hiding = true
        animate().cancel()
        animate().alpha(0f).setDuration(WINDOW_FADE_MS).setInterpolator(windowEase)
            .withEndAction {
                hiding = false
                visibility = GONE
                alpha = 1f
                onDone()
            }.start()
    }

    private var grid: SettingsGrid? = null
    private var gridLocale = ""

    internal fun showTiles(tiles: List<SettingsTile>, index: Int, open: (Int) -> Unit) {
        cancelScroll()
        removeCallbacks(detailSwap)
        selected = null
        rows.removeAllViews()
        for (i in 0 until childCount) getChildAt(i).visibility = GONE
        val locale = resources.configuration.locales.toLanguageTags()
        if (gridLocale != locale) {
            grid?.let { removeView(it) }
            grid = null
            gridLocale = locale
        }
        val tilesView = grid ?: SettingsGrid(context, tiles, open).also {
            grid = it
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        tilesView.visibility = VISIBLE
        tilesView.post { tilesView.focusTile(index) }
    }

    fun clearAndSetPage(
        title: CharSequence,
        iconRes: Int,
        hint: CharSequence = "",
        animate: Boolean = true,
        @Suppress("UNUSED_PARAMETER") forward: Boolean = true,
    ) {
        if (grid?.visibility == VISIBLE) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.visibility = if (child === grid) GONE else VISIBLE
            }
        }
        cancelScroll()
        removeCallbacks(detailSwap)
        pendingDetail = null
        shownDetail = null
        selected = null
        selector.alpha = 0f
        rows.removeAllViews()
        category.text = title
        stickyHeader.text = title.toString().uppercase(resources.configuration.locales[0])
        symbol.setImageResource(iconRes)
        pageHint = hint
        setHostY(dp(REST_HOST_Y_DP).toFloat())
        showDetail(pageHint, fade = animate && isLaidOut)
        if (animate && isLaidOut) {
            // Exact Iyal TV fadeInContent: pure 150ms alpha on foreground elements only (no slide).
            fadeInContent(symbol)
            fadeInContent(category)
            fadeInContent(stickyHeader)
            fadeInContent(rows)
        } else {
            resetVisual(symbol)
            resetVisual(category)
            resetVisual(stickyHeader)
            resetVisual(rows)
        }
    }

    fun refreshLocale(title: CharSequence, hint: CharSequence) {
        category.text = title
        stickyHeader.text = title.toString().uppercase(resources.configuration.locales[0])
        pageHint = hint
        removeCallbacks(detailSwap)
        pendingDetail = pageHint
        showDetail(pageHint, fade = false)
    }

    fun updateRowText(view: View, title: CharSequence, subtitle: CharSequence?, detailText: CharSequence?, checked: Boolean) {
        (view.getTag(TAG_TITLE) as? TextView)?.text = title
        (view.getTag(TAG_SUB) as? TextView)?.apply {
            text = subtitle ?: ""
            visibility = if (subtitle.isNullOrBlank()) GONE else VISIBLE
        }
        (view.getTag(TAG_CHECK) as? ImageView)?.visibility = if (checked) VISIBLE else GONE
        view.tag = detailText ?: subtitle ?: title
        if (view === selected) {
            removeCallbacks(detailSwap)
            pendingDetail = (view.tag as? CharSequence) ?: pageHint
            showDetail(pendingDetail!!, fade = true)
        }
    }

    fun addRow(
        title: CharSequence,
        subtitle: CharSequence? = null,
        detailText: CharSequence? = null,
        showChevron: Boolean = false,
        checked: Boolean = false,
        statusDotColor: Int? = null,
        onClick: (() -> Unit)? = null,
    ): View {
        val row = FrameLayout(context).apply {
            isFocusable = onClick != null
            isClickable = onClick != null
            isSoundEffectsEnabled = false // handled once in dispatchKeyEvent
            setPaddingRelative(dp(24), 0, dp(25), 0)
            tag = detailText ?: subtitle ?: title
        }
        val inner = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textCol = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(TEXT_UNFOCUSED)
            typeface = fontMedium
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val subView = TextView(context).apply {
            text = subtitle ?: ""
            visibility = if (subtitle.isNullOrBlank()) GONE else VISIBLE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(STATUS_UNFOCUSED)
            typeface = fontRegular
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(subView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        inner.addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        if (statusDotColor != null) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(statusDotColor)
                }
            }
            inner.addView(dot, LayoutParams(dp(8), dp(8)).apply { marginStart = dp(10) })
        }

        val checkView = ImageView(context).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(ICON_UNFOCUSED, PorterDuff.Mode.SRC_IN)
            visibility = if (checked) VISIBLE else GONE
        }
        inner.addView(checkView, LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })

        val chev = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(ICON_UNFOCUSED, PorterDuff.Mode.SRC_IN)
            visibility = if (showChevron && !checked) VISIBLE else GONE
        }
        inner.addView(chev, LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) })
        row.addView(inner, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        row.setTag(TAG_TITLE, titleView)
        row.setTag(TAG_SUB, subView)
        row.setTag(TAG_CHEV, chev)
        row.setTag(TAG_CHECK, checkView)

        if (onClick != null) {
            row.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) focusRow(v)
            }
            row.setOnClickListener {
                playSoundEffect(SoundEffectConstants.CLICK)
                onClick()
            }
        }
        row.addOnLayoutChangeListener { v, _, t, _, _, _, ot, _, _ ->
            if (v.hasFocus() && (v !== selected || t != ot)) focusRow(v)
        }
        rows.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT_DP)))
        return row
    }

    fun addNote(text: CharSequence, isError: Boolean = false) {
        val tv = TextView(context).apply {
            this.text = text
            isFocusable = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(if (isError) 0xFFFFD8D4.toInt() else STATUS_UNFOCUSED)
            typeface = fontRegular
            setPadding(dp(24), dp(8), dp(24), dp(8))
            if (isError) setBackgroundColor(0xFF4A1815.toInt())
        }
        rows.addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun rowViews(): List<View> = (0 until rows.childCount).map { rows.getChildAt(it) }

    fun focusRowIndex(index: Int) {
        post {
            val clamped = index.coerceIn(0, (rows.childCount - 1).coerceAtLeast(0))
            for (i in clamped until rows.childCount) {
                if (rows.getChildAt(i).requestFocus()) return@post
            }
            for (i in 0 until rows.childCount) {
                if (rows.getChildAt(i).requestFocus()) return@post
            }
        }
    }

    fun focusRowByKey(key: String?) {
        post {
            if (key != null) {
                for (i in 0 until rows.childCount) {
                    val v = rows.getChildAt(i)
                    if (v.getTag(TAG_KEY) == key && v.requestFocus()) return@post
                }
            }
            focusRowIndex(0)
        }
    }

    fun tagRowKey(view: View, key: String) {
        view.setTag(TAG_KEY, key)
    }

    fun focusedRowKey(): String? = (rows.findFocus()?.getTag(TAG_KEY) as? String)

    private fun focusRow(row: View) {
        if (!row.hasFocus() || row.height == 0) return
        val first = selected == null || selected?.parent !== rows
        selected?.takeIf { it !== row }?.apply {
            animate().cancel()
            alpha = 1f
        }
        selected = row
        selector.alpha = 1f
        cancelScroll()
        val targetY = dp(REST_HOST_Y_DP) - row.top.toFloat()
        if (first) {
            setHostY(targetY)
            applyRowColors()
        } else {
            val startY = host.translationY
            if (abs(targetY - startY) < 0.5f) {
                setHostY(targetY)
                applyRowColors()
            } else {
                scrollAnim = ValueAnimator.ofFloat(startY, targetY).apply {
                    duration = SCROLL_MS
                    interpolator = scrollEase
                    addUpdateListener { anim ->
                        setHostY(anim.animatedValue as Float)
                        applyRowColors()
                    }
                    start()
                }
            }
        }
        val body = (row.tag as? CharSequence)?.takeIf { it.isNotBlank() } ?: pageHint
        queueDetail(body, immediate = first)
    }

    private fun setHostY(y: Float) {
        host.translationY = y
        // Header rides with row 0 down to rest (120..184dp) and pins at 58..122dp.
        stickyHeader.translationY = y.coerceAtLeast(0f)
    }

    private fun cancelScroll() {
        scrollAnim?.cancel()
        scrollAnim = null
    }

    private fun applyRowColors() {
        val center = dp(REST_HOST_Y_DP) + dp(ROW_HEIGHT_DP) * 0.5f
        val hostY = host.translationY
        for (i in 0 until rows.childCount) {
            val child = rows.getChildAt(i)
            val titleView = child.getTag(TAG_TITLE) as? TextView ?: continue
            val subView = child.getTag(TAG_SUB) as? TextView ?: continue
            val chev = child.getTag(TAG_CHEV) as? ImageView
            val check = child.getTag(TAG_CHECK) as? ImageView
            val h = child.height
            if (h <= 0) continue
            val rowCenter = hostY + child.top + h * 0.5f
            val frac = min(1f, abs(rowCenter - center) / h)
            val iconColor = blendColor(BG_BASE, ICON_UNFOCUSED, frac)
            titleView.setTextColor(blendColor(BG_BASE, TEXT_UNFOCUSED, frac))
            subView.setTextColor(blendColor(STATUS_FOCUSED, STATUS_UNFOCUSED, frac))
            chev?.setColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
            check?.setColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
        }
    }

    private fun blendColor(start: Int, end: Int, frac: Float): Int {
        val inv = 1f - frac
        return Color.argb(
            (Color.alpha(start) * inv + Color.alpha(end) * frac).roundToInt(),
            (Color.red(start) * inv + Color.red(end) * frac).roundToInt(),
            (Color.green(start) * inv + Color.green(end) * frac).roundToInt(),
            (Color.blue(start) * inv + Color.blue(end) * frac).roundToInt(),
        )
    }

    private fun queueDetail(body: CharSequence, immediate: Boolean) {
        removeCallbacks(detailSwap)
        pendingDetail = body
        if (immediate) showDetail(body, fade = isLaidOut)
        else postDelayed(detailSwap, DETAIL_DEBOUNCE_MS)
    }

    private fun showDetail(body: CharSequence, fade: Boolean) {
        if (shownDetail != null && TextUtils.equals(shownDetail, body)) return
        shownDetail = body
        detail.animate().cancel()
        detail.text = body
        detailScroll.scrollTo(0, 0)
        if (fade) {
            detail.alpha = 0f
            detail.animate().alpha(1f).setDuration(DETAIL_FADE_MS).start()
        } else {
            detail.alpha = 1f
        }
    }

    private fun fadeInContent(v: View) {
        v.animate().cancel()
        v.alpha = 0f
        v.animate().alpha(1f).setDuration(DETAIL_FADE_MS).start()
    }

    private fun resetVisual(v: View) {
        v.animate().cancel()
        v.alpha = 1f
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (hiding) return true
        val key = event.keyCode
        if (key == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) onBack?.invoke()
            return true
        }
        if (grid?.visibility == VISIBLE) return super.dispatchKeyEvent(event)
        if ((key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) &&
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        ) {
            selected?.takeIf { it.hasFocus() }?.let { target ->
                target.animate().cancel()
                target.animate().alpha(0.2f).setDuration(PRESS_BLINK_MS)
                    .withEndAction { target.animate().alpha(1f).setDuration(PRESS_BLINK_MS).start() }
                    .start()
            }
        }
        if (key == KeyEvent.KEYCODE_DPAD_RIGHT || key == KeyEvent.KEYCODE_DPAD_LEFT) {
            val dir = if (key == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
            if (detailScroll.canScrollVertically(dir)) {
                if (event.action == KeyEvent.ACTION_DOWN) detailScroll.scrollBy(0, dir * dp(240))
                return true
            }
        }
        if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
            val dir = if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
            if (event.action == KeyEvent.ACTION_DOWN) {
                val cur = rows.indexOfChild(rows.findFocus())
                var i = cur + dir
                while (i in 0 until rows.childCount) {
                    if (rows.getChildAt(i).requestFocus()) {
                        playSoundEffect(if (dir > 0) SoundEffectConstants.NAVIGATION_DOWN else SoundEffectConstants.NAVIGATION_UP)
                        break
                    }
                    i += dir
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDetachedFromWindow() {
        cancelScroll()
        animate().cancel()
        removeCallbacks(detailSwap)
        super.onDetachedFromWindow()
    }

    private class SettingsBgDrawable(density: Float) : Drawable() {
        private val radiusPx = 600f * density
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private var cached: android.graphics.Bitmap? = null
        private var cachedW = 0
        private var cachedH = 0

        override fun onBoundsChange(b: Rect) {
            if (b.isEmpty) return
            if (cached != null && cachedW == b.width() && cachedH == b.height()) return
            cachedW = b.width()
            cachedH = b.height()
            // Cache radial gradient into a tiny 240x135 bitmap (64x fewer GPU fragment evals per frame).
            val bw = 240
            val bh = 135
            val bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.DITHER_FLAG).apply {
                shader = RadialGradient(
                    bw * 0.18f,
                    bh * 0.20f,
                    radiusPx * (bw.toFloat() / b.width().coerceAtLeast(1)),
                    0xFF49494B.toInt(),
                    0xFF1F1F1F.toInt(),
                    Shader.TileMode.CLAMP,
                )
            }
            c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), p)
            cached = bmp
        }

        override fun draw(canvas: Canvas) {
            val bmp = cached
            if (bmp != null && !bmp.isRecycled) canvas.drawBitmap(bmp, null, bounds, paint)
            else canvas.drawColor(0xFF1F1F1F.toInt())
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private companion object {
        const val LIST_TOP_DP = 58
        const val ROW_HEIGHT_DP = 64
        const val SELECTOR_TOP_DP = 184
        const val ROWS_CLIP_TOP_DP = LIST_TOP_DP + ROW_HEIGHT_DP // 122dp
        const val REST_HOST_Y_DP = SELECTOR_TOP_DP - ROWS_CLIP_TOP_DP // 62dp
        const val WINDOW_FADE_MS = 350L
        const val SCROLL_MS = 200L
        const val DETAIL_DEBOUNCE_MS = 350L
        const val DETAIL_FADE_MS = 150L
        const val PRESS_BLINK_MS = 100L
        const val BG_BASE = 0xFF1A1A1A.toInt()
        const val TEXT_UNFOCUSED = 0xFFC2C2C2.toInt()
        const val STATUS_UNFOCUSED = 0xFFAAAAAA.toInt()
        const val STATUS_FOCUSED = 0xFF424242.toInt()
        const val ICON_UNFOCUSED = 0xFFF0F0F0.toInt()
        const val TAG_TITLE = 0x7F0A0001
        const val TAG_SUB = 0x7F0A0002
        const val TAG_CHEV = 0x7F0A0003
        const val TAG_KEY = 0x7F0A0004
        const val TAG_CHECK = 0x7F0A0005
    }
}
