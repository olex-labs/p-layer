package app.brano.island

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class IslandStateTest {
    private fun state(playing: Boolean, pos: Long = 10_000, dur: Long = 200_000) = IslandState(
        trackId = 1, title = "T", artist = "A", albumId = 2, isPlaying = playing,
        positionMs = pos, durationMs = dur, atMs = 1_000,
    )

    @Test fun position_movesOnWhilePlaying() {
        assertThat(state(playing = true).positionAt(6_000)).isEqualTo(15_000)
    }

    @Test fun position_staysWhilePaused() {
        assertThat(state(playing = false).positionAt(60_000)).isEqualTo(10_000)
    }

    @Test fun position_neverPassesTheEnd() {
        assertThat(state(playing = true, pos = 199_000).positionAt(100_000)).isEqualTo(200_000)
    }

    @Test fun progress_isUnknownWithoutLength() {
        assertThat(state(playing = true, dur = 0).progressAt(2_000)).isEqualTo(-1f)
        assertThat(state(playing = false, pos = 50_000).progressAt(2_000)).isEqualTo(.25f)
    }

    @Test fun time_isMinutesAndSeconds() {
        assertThat(formatIslandTime(0)).isEqualTo("0:00")
        assertThat(formatIslandTime(187_400)).isEqualTo("3:07")
        assertThat(formatIslandTime(3_723_000)).isEqualTo("1:02:03")
        assertThat(formatIslandTime(-5)).isEqualTo("0:00")
    }

    @Test fun commands_goToTheServiceOnlyWhileItRuns() {
        val got = mutableListOf<IslandCommand>()
        IslandBus.commands = null
        IslandBus.send(IslandCommand.NEXT)
        IslandBus.commands = { got += it }
        IslandBus.send(IslandCommand.PLAY_PAUSE)
        IslandBus.commands = null
        assertThat(got).containsExactly(IslandCommand.PLAY_PAUSE)
    }
}
