package app.brano.island

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.palette.graphics.Palette
import app.brano.R
import app.brano.widget.loadWidgetCover
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The island: a black pill around the front camera, above every app, showing what P-layer plays.
 * Tap it for a card with the progress bar and the controls; swipe it up to hide it until the next
 * song. It never reads the screen: it only draws the player's own state (see [IslandBus]).
 */
class IslandService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var view: IslandView
    private var anim: ValueAnimator? = null
    private var live = false

    private val hole = Rect()
    private var screenWidth = 0
    private var statusBar = 0
    private var openHeight = 0
    private val d get() = resources.displayMetrics.density

    private var lastTrack: Long? = null
    private var dismissedTrack: Long? = null
    private var coverAlbum: Long? = null
    private var coverJob: Job? = null
    private var timerJob: Job? = null
    private var appVisible = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        measure()
        view = IslandView(this, getString(R.string.island_now_playing))
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                when (view.mode) {
                    IslandView.COMPACT, IslandView.SONG -> expand()
                    IslandView.EXPANDED -> when {
                        view.playButton.contains(e.x, e.y) -> command(IslandCommand.PLAY_PAUSE)
                        view.prevButton.contains(e.x, e.y) -> command(IslandCommand.PREVIOUS)
                        view.nextButton.contains(e.x, e.y) -> command(IslandCommand.NEXT)
                        else -> openApp()
                    }
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (view.mode == IslandView.COMPACT) expand()
            }

            override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
                if (vy < -300 * d || (a != null && a.y - b.y > 24 * d)) {
                    dismiss()
                    return true
                }
                return false
            }
        })
        view.setOnTouchListener { _, e -> gestures.onTouchEvent(e) }
        lp = WindowManager.LayoutParams(
            1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        view.visibility = View.GONE
        wm.addView(view, lp)
        live = true
        running = true
        scope.launch {
            IslandBus.state.combine(IslandBus.appVisible) { s, visible -> s to visible }
                .collect { (s, visible) -> onState(s, visible) }
        }
    }

    /** Where the front camera is at the top: the pill wraps around it. */
    private fun measure() {
        var top: Rect? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val m = wm.maximumWindowMetrics
            screenWidth = m.bounds.width()
            top = m.windowInsets.displayCutout?.boundingRectTop
        } else {
            screenWidth = resources.displayMetrics.widthPixels
        }
        val r = if (top == null || top.isEmpty) {
            Rect(screenWidth / 2 - (9 * d).toInt(), (10 * d).toInt(), screenWidth / 2 + (9 * d).toInt(), (28 * d).toInt())
        } else {
            top
        }
        val radius = max((6 * d).toInt(), r.width() / 2)
        val cy = r.bottom - radius
        hole.set(r.centerX() - radius, cy - radius, r.centerX() + radius, cy + radius)
        @SuppressLint("DiscouragedApi", "InternalInsetResource")
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        statusBar = if (id > 0) resources.getDimensionPixelSize(id) else (34 * d).toInt()
        statusBar = max(statusBar, hole.bottom + (6 * d).toInt())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!live) return
        measure()
        shape(now = true)
    }

    private fun onState(s: IslandState?, visible: Boolean) {
        appVisible = visible
        view.state = s
        if (s == null) {
            lastTrack = null
            setMode(IslandView.HIDDEN)
            return
        }
        loadCover(s.albumId)
        val newTrack = s.trackId != lastTrack
        lastTrack = s.trackId
        if (newTrack) dismissedTrack = null
        when {
            dismissedTrack == s.trackId -> setMode(IslandView.HIDDEN)
            newTrack && s.isPlaying && view.mode != IslandView.EXPANDED -> {
                // A new song: show it for a moment, then shrink back around the camera.
                setMode(IslandView.SONG)
                if (!appVisible) vibrate()
                restartTimer(SONG_MS) { if (view.mode == IslandView.SONG) setMode(IslandView.COMPACT) }
            }
            s.isPlaying -> {
                if (view.mode == IslandView.HIDDEN) setMode(IslandView.COMPACT) else shape()
                if (view.mode == IslandView.COMPACT) timerJob?.cancel()
            }
            else -> {
                // Paused: stays a little while (to resume from it), then goes away.
                if (view.mode == IslandView.HIDDEN) return
                shape()
                if (view.mode != IslandView.EXPANDED) restartTimer(PAUSED_MS) { setMode(IslandView.HIDDEN) }
            }
        }
    }

    private fun loadCover(albumId: Long?) {
        if (albumId == coverAlbum) return
        coverAlbum = albumId
        coverJob?.cancel()
        if (albumId == null) {
            view.cover = null
            view.accent = IslandView.DEFAULT_ACCENT
            view.invalidate()
            return
        }
        coverJob = scope.launch {
            val bmp: Bitmap? = runCatching { loadWidgetCover(applicationContext, albumId) }.getOrNull()
            val accent = bmp?.let { b ->
                withContext(Dispatchers.Default) {
                    val p = Palette.from(b).generate()
                    p.vibrantSwatch?.rgb ?: p.lightVibrantSwatch?.rgb ?: p.dominantSwatch?.rgb
                }
            } ?: IslandView.DEFAULT_ACCENT
            view.cover = bmp
            view.accent = accent
            view.invalidate()
        }
    }

    private fun expand() {
        if (view.state == null) return
        setMode(IslandView.EXPANDED)
        vibrate()
        collapseLater()
    }

    private fun collapseLater() {
        restartTimer(EXPANDED_MS) {
            if (view.mode != IslandView.EXPANDED) return@restartTimer
            if (view.state?.isPlaying == true) setMode(IslandView.COMPACT) else setMode(IslandView.HIDDEN)
        }
    }

    private fun command(c: IslandCommand) {
        vibrate()
        IslandBus.send(c)
        collapseLater()
    }

    /** Swipe up: hidden until the next song. */
    private fun dismiss() {
        dismissedTrack = view.state?.trackId
        setMode(IslandView.HIDDEN)
    }

    private fun openApp() {
        setMode(if (view.state?.isPlaying == true) IslandView.COMPACT else IslandView.HIDDEN)
        val i = packageManager.getLaunchIntentForPackage(packageName) ?: return
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { startActivity(i) }
    }

    private fun restartTimer(ms: Long, block: () -> Unit) {
        timerJob?.cancel()
        timerJob = scope.launch {
            delay(ms)
            block()
        }
    }

    private fun setMode(m: Int) {
        if (m == IslandView.HIDDEN) timerJob?.cancel()
        view.mode = m
        shape()
    }

    private fun closedHeight(): Int =
        min((40 * d).toInt(), max(hole.height() + (8 * d).toInt(), (statusBar * .66f).roundToInt()))

    /** Brings the pill to the size of its mode, with a spring. */
    private fun shape(now: Boolean = false) {
        if (!live) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val m = if (appVisible || landscape) IslandView.HIDDEN else view.mode
        val gap = hole.width() + (16 * d).toInt()
        val closed = closedHeight()
        val margin = (28 * d).toInt()
        val target = when (m) {
            IslandView.COMPACT -> intArrayOf(gap + 2 * max(closed + (6 * d).toInt(), (view.rightWidth() + 28 * d).toInt()), closed)
            IslandView.SONG -> intArrayOf(screenWidth - margin, (84 * d).toInt())
            IslandView.EXPANDED -> intArrayOf(screenWidth - margin, (176 * d).toInt())
            else -> intArrayOf(gap, closed)
        }
        if (m == IslandView.SONG || m == IslandView.EXPANDED) openHeight = target[1]
        val shown = view.visibility == View.VISIBLE
        val from = if (shown) intArrayOf(lp.width, lp.height) else intArrayOf(gap, closed)
        if (m != IslandView.HIDDEN) view.visibility = View.VISIBLE else if (!shown) return
        if (from[0] == target[0] && from[1] == target[1] && !now) {
            view.invalidate()
            return
        }
        anim?.cancel()
        if (now) {
            apply(target[0], target[1], closed)
            if (m == IslandView.HIDDEN) view.visibility = View.GONE
            return
        }
        val big = target[1] > closed || from[1] > closed
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (m == IslandView.HIDDEN) 260L else if (big) 520L else 320L
            interpolator = if (m == IslandView.HIDDEN) DecelerateInterpolator() else OvershootInterpolator(if (big) 1.2f else .8f)
            addUpdateListener {
                val t = it.animatedValue as Float
                apply((from[0] + (target[0] - from[0]) * t).toInt(), (from[1] + (target[1] - from[1]) * t).toInt(), closed)
                if (m == IslandView.HIDDEN && t >= 1f) view.visibility = View.GONE
            }
            start()
        }
    }

    private fun apply(w: Int, h: Int, closed: Int) {
        val top = max(0, hole.centerY() - closed / 2 - (3 * d).toInt())
        lp.width = max(1, w)
        lp.height = max(1, h)
        lp.x = hole.centerX() - lp.width / 2
        // Open: drops just below the status bar, away from the edges, like a card.
        val k = ((h - closed) / max(1, openHeight - closed).toFloat()).coerceIn(0f, 1f)
        lp.y = (top + k * (statusBar + 4 * d - top)).roundToInt()
        view.holeX = hole.centerX() - lp.x
        view.holeWidth = hole.width() + (16 * d).toInt()
        view.closedHeight = closed
        view.openness = k
        runCatching { wm.updateViewLayout(view, lp) }
        view.invalidate()
    }

    private fun vibrate() {
        runCatching {
            val v = getSystemService(Vibrator::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            } else {
                v.vibrate(VibrationEffect.createOneShot(10, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        live = false
        running = false
        anim?.cancel()
        scope.cancel()
        if (::view.isInitialized) runCatching { wm.removeView(view) }
        super.onDestroy()
    }

    companion object {
        private const val SONG_MS = 4_000L
        private const val PAUSED_MS = 8_000L
        private const val EXPANDED_MS = 6_000L

        /** True while the island is switched on in Accessibility. */
        @Volatile var running = false
            private set
    }
}
