package com.pcshare.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Tiny view toolkit so the screens share one look (cards, buttons, text styles) without XML. */
class Ui(private val a: Activity) {
    val bg = a.getColor(R.color.bg)
    val card = a.getColor(R.color.card)
    val text = a.getColor(R.color.text)
    val muted = a.getColor(R.color.muted)
    val line = a.getColor(R.color.line)
    val accent = a.getColor(R.color.accent)
    val accentSoft = a.getColor(R.color.accent_soft)
    val ok = a.getColor(R.color.ok)
    val danger = a.getColor(R.color.danger)
    val okSoft = a.getColor(R.color.ok_soft)
    val warn = a.getColor(R.color.warn)
    val warnSoft = a.getColor(R.color.warn_soft)
    val dangerSoft = a.getColor(R.color.danger_soft)

    /** Colours for a connection state: [strong] for text/dots/borders, [soft] for the screen backdrop. */
    data class Tone(val strong: Int, val soft: Int)

    fun tone(state: String) = when (state) {
        "online" -> Tone(ok, okSoft)
        "connecting" -> Tone(warn, warnSoft)
        "offline", "idle" -> Tone(danger, dangerSoft)
        else -> Tone(accent, bg)
    }

    fun dp(v: Int) = (v * a.resources.displayMetrics.density).toInt()

    fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    fun column(padH: Int = 0, padV: Int = 0) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    fun row(gap: Int = 8, vararg views: View) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { if (i > 0) marginStart = dp(gap) })
        }
    }

    fun card() = column(18, 16).apply {
        background = shape(card, 18, line)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(14) }
    }

    fun label(s: String) = TextView(a).apply {
        text = s.uppercase(); textSize = 12f; setTextColor(muted); letterSpacing = 0.06f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); setPadding(0, 0, 0, dp(8))
    }

    fun title(s: String, size: Float = 20f) = TextView(a).apply {
        text = s; textSize = size; setTextColor(this@Ui.text)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun body(s: CharSequence, color: Int = text, size: Float = 15f) = TextView(a).apply {
        text = s; textSize = size; setTextColor(color); setLineSpacing(0f, 1.15f)
    }

    fun oneLine(s: String, color: Int = text, size: Float = 15f) = body(s, color, size).apply {
        isSingleLine = true; ellipsize = TextUtils.TruncateAt.MIDDLE
    }

    private fun baseButton(label: String, onClick: () -> Unit) = Button(a).apply {
        text = label; isAllCaps = false; textSize = 15f; stateListAnimator = null
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        minHeight = dp(46); minimumHeight = dp(46); setPadding(dp(18), 0, dp(18), 0)
        setOnClickListener { onClick() }
    }

    fun primary(label: String, onClick: () -> Unit) = baseButton(label, onClick).apply {
        setTextColor(Color.WHITE)
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape(accent, 12), null)
    }

    fun secondary(label: String, onClick: () -> Unit) = baseButton(label, onClick).apply {
        setTextColor(this@Ui.text)
        background = RippleDrawable(ColorStateList.valueOf(0x22888888), shape(Color.TRANSPARENT, 12, line), shape(Color.WHITE, 12))
    }

    fun flat(label: String, color: Int = accent, onClick: () -> Unit) = baseButton(label, onClick).apply {
        setTextColor(color); minHeight = dp(38); minimumHeight = dp(38); setPadding(dp(10), 0, dp(10), 0)
        background = RippleDrawable(ColorStateList.valueOf(0x22888888), null, shape(Color.WHITE, 10))
    }

    /** Full-width button with top margin. */
    fun wide(b: Button, top: Int = 10) = b.apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) }
    }

    fun badge(s: String, fg: Int = accent, bgc: Int = accentSoft) = TextView(a).apply {
        text = s; textSize = 12f; setTextColor(fg); background = shape(bgc, 20)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); setPadding(dp(10), dp(3), dp(10), dp(4))
    }

    /** Rounded status chip: a coloured dot and bold text, e.g. "● Connected". */
    fun statusPill(s: String, t: Tone) = TextView(a).apply {
        text = "●  $s"; textSize = 13f; setTextColor(t.strong); background = shape(card, 20, t.strong)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); setPadding(dp(12), dp(5), dp(12), dp(6))
    }

    fun fileIcon(name: String) = TextView(a).apply {
        val ext = name.substringAfterLast('.', "file").take(4).uppercase()
        text = ext; textSize = 10f; setTextColor(muted); gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); background = shape(bg, 10)
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
    }

    fun spacer(h: Int) = View(a).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }

    /** Draw behind the system bars and pad [root] so nothing hides under them (Android 15 is always edge-to-edge). */
    fun edgeToEdge(root: View) {
        if (Build.VERSION.SDK_INT >= 30) a.window.setDecorFitsSystemWindows(false)
        else @Suppress("DEPRECATION") {
            a.window.decorView.systemUiVisibility = a.window.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        val base = intArrayOf(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            else @Suppress("DEPRECATION") android.graphics.Insets.of(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            v.setPadding(base[0] + b.left, base[1] + b.top, base[2] + b.right, base[3] + b.bottom)
            insets
        }
    }
}
