package id.dowku

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal class Palette(context: Context) {
    val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    val paper = context.getColor(R.color.dowku_paper)
    val surface = context.getColor(R.color.dowku_surface)
    val ink = context.getColor(R.color.dowku_ink)
    val muted = context.getColor(R.color.dowku_muted)
    val stroke = context.getColor(R.color.dowku_stroke)
    val accent = context.getColor(R.color.dowku_accent)
    val onAccent = context.getColor(R.color.dowku_on_accent)
    val leaf = context.getColor(R.color.dowku_leaf)
    val danger = context.getColor(R.color.dowku_danger)
    val blush = context.getColor(R.color.dowku_blush)
    val ripple = accent.withAlpha(if (isDark) 38 else 24)
    val accentRipple = onAccent.withAlpha(38)

    private fun Int.withAlpha(alpha: Int) = Color.argb(alpha, Color.red(this), Color.green(this), Color.blue(this))
}

internal enum class Glyph {
    DOWNLOAD, LINK, PASTE, ARROW, HISTORY, VIDEO, AUDIO, IMAGE, SHARE, MORE, CHECK, OPEN, CLOSE, THEME
}

internal fun MediaKind.glyph(): Glyph = when (this) {
    MediaKind.VIDEO -> Glyph.VIDEO
    MediaKind.AUDIO -> Glyph.AUDIO
    MediaKind.IMAGE -> Glyph.IMAGE
}

internal class DowkuUi(val context: Context) {
    val palette = Palette(context)
    private val heading = Typeface.create(context.resources.getFont(R.font.bricolage), 720, false)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val strong = Typeface.create(regular, 600, false)

    fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    fun text(value: String, size: Int, color: Int = palette.ink, bold: Boolean = false, display: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            typeface = when {
                display -> heading
                bold -> strong
                else -> regular
            }
            includeFontPadding = false
            if (size < 20) setLineSpacing(dp(3).toFloat(), 1f)
        }

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun pad(view: View, left: Int, top: Int, right: Int, bottom: Int) =
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom))

    fun space(column: LinearLayout, height: Int) {
        column.addView(View(context), LinearLayout.LayoutParams(1, dp(height)))
    }

    fun rule() = View(context).apply { setBackgroundColor(palette.stroke) }

    fun fill(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (border != null) setStroke(dp(1), border)
    }

    fun tap(color: Int, radius: Int, border: Int? = null, emphasized: Boolean = false) = RippleDrawable(
        ColorStateList.valueOf(if (emphasized) palette.accentRipple else palette.ripple), fill(color, radius, border),
        fill(Color.WHITE, radius)
    )

    fun icon(glyph: Glyph, color: Int = palette.ink) = GlyphView(context, glyph, color)

    fun tile(glyph: Glyph, size: Int, iconSize: Int, backgroundColor: Int = palette.leaf, ink: Int = palette.accent) =
        FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
            background = fill(backgroundColor, if (size > 40) 15 else 11)
            addView(icon(glyph, ink), FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER))
        }

    fun button(label: String, glyph: Glyph? = null, primary: Boolean = true, onClick: () -> Unit): LinearLayout {
        val color = if (primary) palette.onAccent else palette.accent
        return row().apply {
            minimumHeight = dp(if (primary) 56 else 48)
            gravity = Gravity.CENTER
            background = if (primary) tap(palette.accent, 15, emphasized = true) else tap(palette.leaf, 12)
            pad(this, 14, 0, 14, 0)
            contentDescription = label
            addView(text(label, if (primary) 15 else 13, color, bold = true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            if (glyph != null) addView(icon(glyph, color), LinearLayout.LayoutParams(dp(19), dp(19)).apply {
                marginStart = dp(10)
            })
            setOnClickListener { onClick() }
        }
    }
}

@SuppressLint("ViewConstructor") // Constructed in Kotlin with the glyph and color for its use.
internal class GlyphView(context: Context, private val glyph: Glyph, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.65f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        val save = canvas.save()
        canvas.translate((width - size) / 2f, (height - size) / 2f)
        canvas.scale(size / 24, size / 24)
        when (glyph) {
            Glyph.DOWNLOAD -> {
                lines(canvas, 12f, 3f, 12f, 15f)
                lines(canvas, 8f, 11f, 12f, 15f, 16f, 11f)
                lines(canvas, 4f, 15f, 4f, 20f, 20f, 20f, 20f, 15f)
            }
            Glyph.LINK -> {
                path.reset()
                path.moveTo(10f, 13f)
                path.cubicTo(8.5f, 11.6f, 8.5f, 9.6f, 10f, 8.1f)
                path.lineTo(14.2f, 4f)
                path.cubicTo(15.8f, 2.4f, 18.1f, 2.6f, 19.6f, 4.1f)
                path.cubicTo(21.1f, 5.6f, 21.3f, 7.9f, 19.7f, 9.5f)
                path.lineTo(17.4f, 11.8f)
                canvas.drawPath(path, paint)
                canvas.rotate(180f, 12f, 12f)
                canvas.drawPath(path, paint)
            }
            Glyph.PASTE -> {
                canvas.drawRoundRect(7f, 3f, 17f, 7f, 1.5f, 1.5f, paint)
                lines(canvas, 6f, 5f, 4f, 5f, 4f, 21f, 20f, 21f, 20f, 5f, 18f, 5f)
                lines(canvas, 8f, 12f, 16f, 12f)
                lines(canvas, 8f, 16f, 14f, 16f)
            }
            Glyph.ARROW -> {
                lines(canvas, 4f, 12f, 20f, 12f)
                lines(canvas, 14f, 6f, 20f, 12f, 14f, 18f)
            }
            Glyph.HISTORY -> {
                canvas.drawArc(3f, 3f, 21f, 21f, 214f, 298f, false, paint)
                lines(canvas, 3f, 4f, 3f, 10f, 9f, 10f)
                lines(canvas, 12f, 7f, 12f, 12f, 15.5f, 14f)
            }
            Glyph.VIDEO -> {
                canvas.drawRoundRect(3f, 5f, 21f, 19f, 2.7f, 2.7f, paint)
                lines(canvas, 10f, 9f, 15.5f, 12f, 10f, 15f, 10f, 9f)
            }
            Glyph.AUDIO -> {
                lines(canvas, 7f, 17f, 7f, 6f, 19f, 3.5f, 19f, 14.5f)
                lines(canvas, 7f, 10f, 19f, 7.5f)
                canvas.drawOval(2f, 16f, 7f, 20f, paint)
                canvas.drawOval(14f, 13.5f, 19f, 17.5f, paint)
            }
            Glyph.IMAGE -> {
                canvas.drawRoundRect(3f, 3f, 21f, 21f, 2.6f, 2.6f, paint)
                canvas.drawCircle(9f, 8.5f, 1.5f, paint)
                lines(canvas, 3.5f, 17.5f, 9.5f, 12.5f, 13f, 16f, 17f, 11.5f, 21f, 15.5f)
            }
            Glyph.SHARE -> {
                canvas.drawCircle(5f, 12f, 2.4f, paint)
                canvas.drawCircle(18.5f, 5f, 2.4f, paint)
                canvas.drawCircle(18.5f, 19f, 2.4f, paint)
                lines(canvas, 7.3f, 10.9f, 16.3f, 6.1f)
                lines(canvas, 7.3f, 13.1f, 16.3f, 17.9f)
            }
            Glyph.MORE -> {
                for (y in listOf(5f, 12f, 19f)) canvas.drawCircle(12f, y, 0.8f, paint)
            }
            Glyph.CHECK -> lines(canvas, 5f, 12.5f, 10f, 17.5f, 19f, 7f)
            Glyph.CLOSE -> {
                lines(canvas, 6f, 6f, 18f, 18f)
                lines(canvas, 18f, 6f, 6f, 18f)
            }
            Glyph.OPEN -> {
                lines(canvas, 10f, 4f, 4f, 4f, 4f, 20f, 20f, 20f, 20f, 14f)
                lines(canvas, 13f, 4f, 20f, 4f, 20f, 11f)
                lines(canvas, 10f, 14f, 20f, 4f)
            }
            Glyph.THEME -> {
                path.reset()
                path.moveTo(20.8f, 14.2f)
                path.cubicTo(17.3f, 20.8f, 8.1f, 22.1f, 4.4f, 15.5f)
                path.cubicTo(1.4f, 10.2f, 4.8f, 4.2f, 10.6f, 3.3f)
                path.cubicTo(7.4f, 9.8f, 13.7f, 16.6f, 20.8f, 14.2f)
                path.close()
                canvas.drawPath(path, paint)
            }
        }
        canvas.restoreToCount(save)
    }

    private fun lines(canvas: Canvas, vararg coordinates: Float) {
        path.reset()
        path.moveTo(coordinates[0], coordinates[1])
        for (index in 2 until coordinates.size step 2) path.lineTo(coordinates[index], coordinates[index + 1])
        canvas.drawPath(path, paint)
    }
}
