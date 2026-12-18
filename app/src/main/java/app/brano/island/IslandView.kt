package app.brano.island

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The black pill around the front camera. The camera hole in the middle stays free; content sits
 * on both sides. Modes: [HIDDEN], [COMPACT] (cover with progress ring left, level bars right),
 * [SONG] (new track: cover, title and artist for a few seconds), [EXPANDED] (card with progress
 * bar and previous / play-pause / next).
 */
@SuppressLint("ViewConstructor")
class IslandView(context: Context, private val nowPlayingLabel: String) : View(context) {
    var mode = HIDDEN
    var state: IslandState? = null
    var cover: Bitmap? = null
    var accent: Int = DEFAULT_ACCENT

    /** Where the camera hole is, in this view's coordinates, and the height of the closed pill. */
    var holeX = 0
    var holeWidth = 0
    var closedHeight = 0

    /** 0 closed, 1 fully open: content of the open card fades in with it. */
    var openness = 0f

    val prevButton = RectF()
    val playButton = RectF()
    val nextButton = RectF()

    private val d = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val art = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    /** Width the right side of the closed pill needs (the level bars). */
    fun rightWidth(): Float = 22 * d

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = min(h / 2, 30 * d)
        bg.color = if (openness > 0f) 0xF0141416.toInt() else Color.BLACK
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, r, r, bg)
        val s = state ?: return
        val now = SystemClock.elapsedRealtime()
        val a = (255 * ((openness - .55f) / .45f).coerceIn(0f, 1f)).roundToInt()
        val side = (w - holeWidth) / 2
        when {
            mode == COMPACT && openness < .05f && side > 24 * d -> {
                val cy = closedHeight / 2f
                val rr = closedHeight / 2f - 3.5f * d
                val cx = side / 2 + 3 * d
                drawCover(c, cx - (rr - 4.5f * d), cy - (rr - 4.5f * d), 2 * (rr - 4.5f * d), rr, 255)
                drawRing(c, cx, cy, rr, 2.2f * d, s.progressAt(now), 255)
                drawBars(c, w - 14 * d - rightWidth(), cy, rightWidth(), 14 * d, s.isPlaying, 255)
                if (s.isPlaying) postInvalidateDelayed(FRAME_MS)
            }
            mode == SONG && a > 0 -> {
                val pad = 16 * d
                val size = 52 * d
                val y = (h - size) / 2
                drawCover(c, pad, y, size, 12 * d, a)
                val tx = pad + size + 12 * d
                val barsW = 26 * d
                val max = w - pad - barsW - 12 * d - tx
                drawText(c, nowPlayingLabel, tx, h / 2 - 14 * d, 12f, withAlpha(accent, a), max, false)
                drawText(c, s.title, tx, h / 2 + 4 * d, 16f, withAlpha(Color.WHITE, a), max, false)
                drawText(c, s.artist, tx, h / 2 + 22 * d, 13f, withAlpha(0xA6FFFFFF.toInt(), a * 65 / 100), max, false)
                drawBars(c, w - pad - barsW, h / 2, barsW, 18 * d, s.isPlaying, a)
                if (s.isPlaying) postInvalidateDelayed(FRAME_MS)
            }
            mode == EXPANDED && a > 0 -> drawCard(c, s, w, now, a)
        }
    }

    private fun drawCard(c: Canvas, s: IslandState, w: Float, now: Long, a: Int) {
        val pad = 16 * d
        val size = 56 * d
        drawCover(c, pad, pad, size, 12 * d, a)
        val tx = pad + size + 12 * d
        val barsW = 26 * d
        val max = w - pad - barsW - 10 * d - tx
        drawText(c, s.title, tx, pad + 22 * d, 16f, withAlpha(Color.WHITE, a), max, false)
        drawText(c, s.artist, tx, pad + 42 * d, 13f, withAlpha(0xA6FFFFFF.toInt(), a * 65 / 100), max, false)
        drawBars(c, w - pad - barsW, pad + size / 2, barsW, 18 * d, s.isPlaying, a)

        // Progress like YouTube Music: elapsed on the left, remaining on the right.
        val by = pad + size + 22 * d
        val pos = s.positionAt(now)
        val muted = withAlpha(0xB3FFFFFF.toInt(), a * 70 / 100)
        drawText(c, formatIslandTime(pos), pad, by + 4 * d, 12f, muted, 60 * d, false)
        val rest = if (s.durationMs > 0) "-" + formatIslandTime(s.durationMs - pos) else ""
        drawText(c, rest, w - pad, by + 4 * d, 12f, muted, 60 * d, true)
        val x0 = pad + 46 * d
        val x1 = w - pad - 50 * d
        fill.color = withAlpha(Color.WHITE, a / 5)
        rect.set(x0, by - 2 * d, x1, by + 2 * d)
        c.drawRoundRect(rect, 2 * d, 2 * d, fill)
        val p = s.progressAt(now)
        if (p >= 0) {
            fill.color = withAlpha(Color.WHITE, a)
            rect.set(x0, by - 2 * d, x0 + (x1 - x0) * p, by + 2 * d)
            c.drawRoundRect(rect, 2 * d, 2 * d, fill)
        }

        // Previous, play/pause (in the cover's colour), next.
        val cy = by + 40 * d
        val small = 20 * d
        val big = 26 * d
        val cx = w / 2
        prevButton.set(cx - 96 * d - small, cy - small, cx - 96 * d + small, cy + small)
        playButton.set(cx - big, cy - big, cx + big, cy + big)
        nextButton.set(cx + 96 * d - small, cy - small, cx + 96 * d + small, cy + small)
        fill.color = withAlpha(0xFF2C2C2E.toInt(), a)
        c.drawCircle(prevButton.centerX(), cy, small, fill)
        c.drawCircle(nextButton.centerX(), cy, small, fill)
        fill.color = withAlpha(accent, a)
        c.drawCircle(cx, cy, big, fill)
        fill.color = withAlpha(Color.WHITE, a)
        skipIcon(c, prevButton.centerX(), cy, 8 * d, forward = false)
        skipIcon(c, nextButton.centerX(), cy, 8 * d, forward = true)
        fill.color = withAlpha(if (isLight(accent)) Color.BLACK else Color.WHITE, a)
        if (s.isPlaying) {
            rect.set(cx - 8 * d, cy - 9 * d, cx - 3 * d, cy + 9 * d)
            c.drawRoundRect(rect, 1.5f * d, 1.5f * d, fill)
            rect.set(cx + 3 * d, cy - 9 * d, cx + 8 * d, cy + 9 * d)
            c.drawRoundRect(rect, 1.5f * d, 1.5f * d, fill)
        } else {
            path.reset()
            path.moveTo(cx - 6 * d, cy - 10 * d)
            path.lineTo(cx + 10 * d, cy)
            path.lineTo(cx - 6 * d, cy + 10 * d)
            path.close()
            c.drawPath(path, fill)
        }
        postInvalidateDelayed(if (s.isPlaying) FRAME_MS else 250)
    }

    private fun skipIcon(c: Canvas, cx: Float, cy: Float, k: Float, forward: Boolean) {
        val dir = if (forward) 1 else -1
        path.reset()
        path.moveTo(cx - dir * k, cy - k)
        path.lineTo(cx + dir * k * .55f, cy)
        path.lineTo(cx - dir * k, cy + k)
        path.close()
        c.drawPath(path, fill)
        val bx = cx + dir * k * .55f
        rect.set(min(bx, bx + dir * 2.5f * d), cy - k, max(bx, bx + dir * 2.5f * d), cy + k)
        c.drawRect(rect, fill)
    }

    /** Cover clipped to a rounded square (or a circle when [radius] is half the size). */
    private fun drawCover(c: Canvas, x: Float, y: Float, size: Float, radius: Float, a: Int) {
        val b = cover
        rect.set(x, y, x + size, y + size)
        if (b == null) {
            fill.color = withAlpha(0xFF2C2C2E.toInt(), a)
            c.drawRoundRect(rect, radius, radius, fill)
            // A small note in the accent colour.
            fill.color = withAlpha(accent, a)
            val cx = x + size / 2
            val cy = y + size / 2
            val k = size / 6
            c.drawCircle(cx - k * .4f, cy + k, k * .8f, fill)
            rect.set(cx + k * .2f, cy - k * 1.6f, cx + k * .55f, cy + k)
            c.drawRect(rect, fill)
            return
        }
        val shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val scale = max(size / b.width, size / b.height)
        val m = Matrix()
        m.setScale(scale, scale)
        m.postTranslate(x + (size - b.width * scale) / 2, y + (size - b.height * scale) / 2)
        shader.setLocalMatrix(m)
        art.shader = shader
        art.alpha = a
        c.drawRoundRect(rect, radius, radius, art)
        art.shader = null
        art.alpha = 255
    }

    private fun drawRing(c: Canvas, cx: Float, cy: Float, rr: Float, stroke: Float, p: Float, a: Int) {
        ring.style = Paint.Style.STROKE
        ring.strokeWidth = stroke
        ring.color = withAlpha(0x38FFFFFF, a)
        c.drawCircle(cx, cy, rr, ring)
        if (p < 0) return
        ring.color = withAlpha(accent, a)
        rect.set(cx - rr, cy - rr, cx + rr, cy + rr)
        c.drawArc(rect, -90f, 360 * max(.03f, p), false, ring)
    }

    /** Four level bars that dance while music plays and lie low when paused. */
    private fun drawBars(c: Canvas, x: Float, cy: Float, width: Float, height: Float, playing: Boolean, a: Int) {
        val n = 4
        val gap = width / (n * 2 - 1)
        val t = SystemClock.uptimeMillis() / 1000.0
        fill.color = withAlpha(accent, a)
        for (i in 0 until n) {
            val level = if (playing) {
                (.35 + .65 * (.5 + .5 * sin(2 * PI * (1.3 + i * .37) * t + i * 1.7))).toFloat()
            } else {
                .22f
            }
            val bh = max(gap, height * level)
            val bx = x + i * 2 * gap
            rect.set(bx, cy - bh / 2, bx + gap, cy + bh / 2)
            c.drawRoundRect(rect, gap / 2, gap / 2, fill)
        }
    }

    private fun drawText(c: Canvas, t: String, x: Float, y: Float, sp: Float, color: Int, max: Float, right: Boolean) {
        text.textSize = sp * d
        text.color = color
        text.textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT
        c.drawText(ellipsize(t, max), x, y, text)
    }

    private fun ellipsize(t: String, max: Float): String {
        if (text.measureText(t) <= max) return t
        var r = t
        while (r.length > 1 && text.measureText("$r…") > max) r = r.dropLast(1)
        return "$r…"
    }

    companion object {
        const val HIDDEN = 0
        const val COMPACT = 1
        const val SONG = 2
        const val EXPANDED = 3
        const val DEFAULT_ACCENT = 0xFFFF375F.toInt()
        private const val FRAME_MS = 50L

        fun withAlpha(color: Int, a: Int): Int =
            (color and 0x00FFFFFF) or ((Color.alpha(color) * a.coerceIn(0, 255) / 255) shl 24)

        fun isLight(color: Int): Boolean =
            (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000 > 160
    }
}
