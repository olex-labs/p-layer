package app.brano.island

import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the island shows: the playing track and where it is, as of [atMs] (elapsed realtime). */
data class IslandState(
    val trackId: Long,
    val title: String,
    val artist: String,
    val albumId: Long?,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val atMs: Long,
) {
    /** Position now, moving on by itself while playing, never past the end. */
    fun positionAt(nowMs: Long): Long {
        val p = if (isPlaying) positionMs + (nowMs - atMs).coerceAtLeast(0) else positionMs
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }

    /** 0..1, or -1 when the length is unknown. */
    fun progressAt(nowMs: Long): Float =
        if (durationMs <= 0) -1f else (positionAt(nowMs).toFloat() / durationMs).coerceIn(0f, 1f)
}

enum class IslandCommand { PLAY_PAUSE, NEXT, PREVIOUS }

/**
 * Same-process link between the playback service and the island. The service publishes its state
 * and takes commands while it runs; both are null when it is off, and the island then hides.
 */
object IslandBus {
    private val _state = MutableStateFlow<IslandState?>(null)
    val state: StateFlow<IslandState?> = _state.asStateFlow()

    /** Set by the playback service while it runs. */
    @Volatile var commands: ((IslandCommand) -> Unit)? = null

    /** True while the app is on screen: the island stays out of the way there. */
    private val _appVisible = MutableStateFlow(false)
    val appVisible: StateFlow<Boolean> = _appVisible.asStateFlow()

    fun publish(s: IslandState?) {
        _state.value = s
    }

    fun setAppVisible(visible: Boolean) {
        _appVisible.value = visible
    }

    fun send(c: IslandCommand) {
        commands?.invoke(c)
    }
}

/** "3:07" or "1:02:03". */
fun formatIslandTime(ms: Long): String {
    val s = (ms.coerceAtLeast(0) / 1000)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ROOT, "%d:%02d", m, sec)
}
