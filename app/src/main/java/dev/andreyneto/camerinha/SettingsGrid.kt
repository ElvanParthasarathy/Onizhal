package dev.andreyneto.camerinha

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import kotlin.math.roundToInt

internal data class SettingsTile(val label: Int, val icon: Int, val route: SettingsController.Route)

/** HomeSettingsPane geometry and motion, with no launcher dock above the first row. */
internal class SettingsGrid(context: Context, tiles: List<SettingsTile>, open: (Int) -> Unit) :
    LinearLayout(context) {
    private val d = resources.displayMetrics.density
    private fun dp(value: Int) = (value * d).roundToInt()
    private val ease = PathInterpolator(.04f, .89f, .18f, .99f)
    private val linear = LinearInterpolator()
    private val fade = DecelerateInterpolator()
    private val medium = ResourcesCompat.getFont(context, R.font.elvansans_medium)
    private val cards = tiles.mapIndexed { i, tile -> card(tile).apply { setOnClickListener { open(i) } } }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        clipChildren = false
        val cols = 5
        val gap = dp(5)
        val width = (resources.displayMetrics.widthPixels - dp(104) - gap * (cols - 1)) / cols
        addView(TextView(context).apply {
            setText(R.string.settings_title)
            typeface = medium
            textSize = 26f
            setTextColor(0xfff0f0f0.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        })
        cards.chunked(cols).forEach { group ->
            val row = LinearLayout(context).apply {
                clipChildren = false
                gravity = Gravity.CENTER_HORIZONTAL
            }
            addView(row, LayoutParams(-1, -2).apply { bottomMargin = gap })
            group.forEachIndexed { i, card ->
                row.addView(card, LayoutParams(width, dp(133)).apply { if (i > 0) marginStart = gap })
            }
        }
        cards.forEachIndexed { i, v ->
            v.nextFocusLeftId = cards[(i + cards.size - 1) % cards.size].id
            v.nextFocusRightId = cards[(i + 1) % cards.size].id
            v.nextFocusUpId = cards.getOrNull(i - cols)?.id ?: v.id
            v.nextFocusDownId = if (i < cols) cards[minOf(i + cols, cards.lastIndex)].id else v.id
        }
    }

    fun focusTile(index: Int) = cards[index].requestFocus()

    private fun card(tile: SettingsTile): View {
        val outer = FrameLayout(context).apply {
            id = View.generateViewId()
            isFocusable = true
            setDefaultFocusHighlightEnabled(false)
            clipChildren = false
        }
        fun background(top: Long, bottom: Long) = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top.toInt(), bottom.toInt())
        ).apply { cornerRadius = 8 * d }
        val rest = background(0xff474747, 0xff2b2b2b)
        val focus = background(0xff525252, 0xff333333)
        val inner = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(24), dp(10), dp(8))
            background = rest
        }
        outer.addView(inner, FrameLayout.LayoutParams(-1, -1))
        val muted = 0x99dadada.toInt()
        val icon = ImageView(context).apply { setImageResource(tile.icon); setColorFilter(muted) }
        inner.addView(icon, LayoutParams(dp(48), dp(48)))
        val label = TextView(context).apply {
            setText(tile.label)
            typeface = medium
            setTextColor(muted)
            gravity = Gravity.CENTER
            maxLines = 2
            setLineSpacing(0f, 1.1f)
            setPadding(0, dp(10), 0, 0)
            setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        inner.addView(label, LayoutParams(-1, -2))
        val bevel = object : View(context) {
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4*d }
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                pen.shader = LinearGradient(0f, h*.14f, w.toFloat(), h*.86f,
                    intArrayOf(0xff66625c.toInt(), 0xff9e978d.toInt(), 0xffd9cdba.toInt(),
                        0xfff3e4d0.toInt(), 0xffd9cdba.toInt(), 0xff9e978d.toInt(), 0xff66625c.toInt()),
                    floatArrayOf(0f, .24f, .42f, .5f, .58f, .76f, 1f), Shader.TileMode.CLAMP)
            }
            override fun onDraw(canvas: Canvas) {
                canvas.drawRoundRect(2*d, 2*d, width - 2*d, height - 2*d, 9.5f*d, 9.5f*d, pen)
            }
        }.apply { alpha = 0f }
        val m = -(3.4f*d).roundToInt()
        outer.addView(bevel, FrameLayout.LayoutParams(-1, -1).apply { setMargins(m, m, m, m) })
        fun scale(value: Float, ms: Long) {
            outer.animate().scaleX(value).scaleY(value).setDuration(ms)
                .setInterpolator(if (ms == 67L) linear else ease).start()
        }
        outer.setOnFocusChangeListener { v, active ->
            bevel.animate().alpha(if (active) 1f else 0f).setDuration(if (active) 250L else 85L)
                .setInterpolator(fade).start()
            scale(if (active) 1.099f else 1f, 400L)
            v.translationZ = if (active) 24*d else 0f
            v.elevation = if (active) 18*d else 0f
            (v.parent as? View)?.translationZ = if (active) 22*d else 0f
            inner.background = if (active) focus else rest
            val color = if (active) 0xfff0f0f0.toInt() else muted
            label.setTextColor(color)
            icon.setColorFilter(color)
        }
        outer.setOnKeyListener { v, key, event ->
            when (key) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    if (event.action == KeyEvent.ACTION_UP) scale(if (v.hasFocus()) 1.099f else 1f, 267L)
                    else if (event.repeatCount == 0) scale(.94f, 67L)
            }
            false
        }
        return outer
    }
}
