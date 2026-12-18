package app.brano.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import app.brano.MainActivity
import app.brano.data.db.PlayStatsDao
import app.brano.data.library.LibraryRepository
import app.brano.data.library.ref
import app.brano.data.settings.QueueState
import app.brano.data.settings.QueueStateStore
import app.brano.data.settings.onlyExisting
import app.brano.data.settings.restore
import app.brano.di.ApplicationScope
import app.brano.island.IslandBus
import app.brano.island.IslandCommand
import app.brano.island.IslandState
import app.brano.ui.theme.ArtworkSeedLoader
import app.brano.widget.WidgetState
import app.brano.widget.WidgetUpdater
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import android.content.Context
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import app.brano.data.settings.SettingsRepository
import app.brano.playback.eq.EqPreset
import app.brano.playback.eq.EqualizerController
import app.brano.playback.rg.ReplayGainPolicy
import app.brano.playback.rg.ReplayGainProcessor
import app.brano.playback.rg.ReplayGainSink
import app.brano.playback.rg.ReplayGainTags
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@AndroidEntryPoint
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {

    @Inject lateinit var libraryRepository: LibraryRepository
    @Inject lateinit var queueStateStore: QueueStateStore
    @Inject lateinit var playStatsDao: PlayStatsDao
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope
    @Inject lateinit var seeds: ArtworkSeedLoader
    @Inject lateinit var settingsRepository: SettingsRepository

    /** Equalizer preset on the player's audio session. */
    private val eq = EqualizerController()
    private var eqPreset = EqPreset.OFF

    /** ReplayGain: scales the samples; 1 when off or the song has no tags. */
    private val replayGain = ReplayGainProcessor()
    @Volatile private var replayGainOn = true

    /** Whole album in order: use album gain. Read by the sink on the playback thread. */
    @Volatile private var albumMode = false

    /** Home screen widget; does nothing when no widget is placed. */
    private lateinit var widget: WidgetUpdater

    /** Restoring the saved queue at start; playback resumption waits for it. */
    private lateinit var restoreJob: Job

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Playback service coroutine failed", e) },
    )

    private lateinit var player: ExoPlayer

    /** What the session exposes: shuffles for every controller and reports new lists. */
    private lateinit var shufflingPlayer: ShufflingPlayer
    private lateinit var session: MediaSession
    private lateinit var sleepTimer: SleepTimer
    private lateinit var playCountTracker: PlayCountTracker

    /** True once the player held items in this instance; until then an empty queue is never saved. */
    private var hadItems = false

    /** Player errors since something last played or the user last picked a track. */
    private var consecutiveErrors = 0

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setRenderersFactory(object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = ReplayGainSink(
                    DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(arrayOf(replayGain))
                        .build(),
                    replayGain,
                ) { metadata -> gainFor(metadata) }
            })
            .build()
        // Shuffle physically reorders the items (ShufflingPlayer), so the shuffle flag must not
        // reorder playback a second time: keep the timeline order in both modes.
        player.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(0))
        // A new list is a fresh start: earlier failures must not count towards pausing this one.
        shufflingPlayer = ShufflingPlayer(player) { consecutiveErrors = 0 }
        sleepTimer = SleepTimer(
            scope,
            onVolume = { player.volume = it },
            onExpire = { player.pause() },
        )
        playCountTracker = PlayCountTracker(::recordPlay)
        widget = WidgetUpdater.create(this, scope, seeds)
        WidgetUpdater.liveRefresh = { pushWidget(force = true) }
        IslandBus.commands = { c ->
            when (c) {
                IslandCommand.PLAY_PAUSE -> Util.handlePlayPauseButtonAction(session.player)
                IslandCommand.NEXT -> session.player.seekToNext()
                IslandCommand.PREVIOUS -> session.player.seekToPrevious()
            }
        }
        player.addListener(playerListener)
        eq.attach(player.audioSessionId)
        scope.launch {
            settingsRepository.settings.collect { s ->
                if (s.eqPreset != eqPreset) {
                    eqPreset = s.eqPreset
                    eq.apply(eqPreset)
                }
                replayGainOn = s.replayGain
                updateGain()
            }
        }

        val activityIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, shufflingPlayer)
            .setCallback(sessionCallback)
            .setSessionActivity(activityIntent)
            .build()

        restoreJob = scope.launch {
            if (restoreQueue() || player.mediaItemCount > 0) pushWidget()
        }
        scope.launch { sleepTimer.state.collect { session.setSessionExtras(it.toBundle()) } }
        scope.launch { progressLoop() }
        scope.launch { periodicSaveLoop() }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveState()
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        eq.release()
        WidgetUpdater.liveRefresh = null
        IslandBus.commands = null
        IslandBus.publish(null)
        saveState()
        player.removeListener(playerListener)
        session.release()
        player.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun pushWidget(force: Boolean = false) {
        val track = player.currentMediaItem?.let(MediaItemMapper::toTrackOrNull)
        val state = WidgetState.of(track, player.isPlaying)
        if (force) widget.refresh(state) else widget.update(state)
        pushIsland()
    }

    /** The island around the camera (see IslandService): track, play state and position. */
    private fun pushIsland() {
        val item = player.currentMediaItem
        val track = item?.let(MediaItemMapper::toTrackOrNull)
        if (item == null || track == null) {
            IslandBus.publish(null)
            return
        }
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: track.durationMs
        IslandBus.publish(
            IslandState(
                trackId = MediaItemMapper.idOf(item),
                title = track.title,
                artist = track.artist.orEmpty(),
                albumId = track.albumId,
                isPlaying = player.isPlaying,
                positionMs = player.currentPosition,
                durationMs = duration,
                atMs = SystemClock.elapsedRealtime(),
            ),
        )
    }

    /**
     * Puts the saved queue back, paused. False only when the library did not load in time: the
     * outcome is unknown, so the widget keeps showing the last track instead of the empty state.
     */
    private suspend fun restoreQueue(): Boolean {
        val saved = queueStateStore.load() ?: return true
        withTimeoutOrNull(RESTORE_TIMEOUT_MS) { libraryRepository.tracks.first { it.isNotEmpty() } }
            ?: return false
        if (player.mediaItemCount > 0) return true // a controller already started something
        val restored = withContext(Dispatchers.IO) {
            saved.restore(onlyExisting(libraryRepository::trackById) { File(it).exists() })
        } ?: return true
        if (player.mediaItemCount > 0) return true // started while checking the files
        player.repeatMode = saved.repeatMode
        player.setMediaItems(
            restored.tracks.map(MediaItemMapper::toMediaItem),
            restored.index,
            restored.positionMs,
        )
        shufflingPlayer.restoreShuffle(saved.shuffle, saved.unshuffledIds?.map(Long::toString))
        player.playWhenReady = false
        player.prepare()
        return true
    }

    private suspend fun progressLoop() {
        while (true) {
            delay(PROGRESS_INTERVAL_MS)
            if (player.isPlaying) playCountTracker.onProgress(player.currentPosition, player.duration)
        }
    }

    private suspend fun periodicSaveLoop() {
        while (true) {
            delay(SAVE_INTERVAL_MS)
            if (player.isPlaying) saveState()
        }
    }

    /** Snapshots the queue on the main thread, then writes it off the main thread in call order. */
    private fun saveState() {
        if (!PlaybackPolicy.shouldSaveQueue(player.mediaItemCount, hadItems)) return
        val state = QueueState(
            ids = List(player.mediaItemCount) { MediaItemMapper.idOf(player.getMediaItemAt(it)) },
            index = player.currentMediaItemIndex,
            positionMs = player.currentPosition,
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            unshuffledIds = shufflingPlayer.unshuffledIds?.mapNotNull(String::toLongOrNull),
        )
        appScope.launch(saveDispatcher) {
            runCatching { queueStateStore.save(state) }
                .onFailure { Log.e(TAG, "Saving queue state failed", it) }
        }
    }

    private fun recordPlay(id: Long) {
        val track = libraryRepository.trackById(id) ?: return
        val now = System.currentTimeMillis()
        appScope.launch(Dispatchers.IO) {
            runCatching { playStatsDao.increment(track.ref(), now) }
                .onFailure { Log.e(TAG, "Recording play failed", it) }
        }
    }

    /** Gain for a song's metadata with the current switch and album mode; called by the sink per song. */
    private fun gainFor(metadata: androidx.media3.common.Metadata?): Float {
        val gain = if (!replayGainOn) 1f else ReplayGainPolicy.linearGain(ReplayGainTags.from(metadata), albumMode)
        Log.d(TAG, "ReplayGain gain=%.3f album=%b".format(gain, albumMode))
        return gain
    }

    /** Sets the ReplayGain multiplier for the current song: album gain for a whole album in order, else track gain. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun updateGain() {
        val format = player.currentTracks.groups
            .firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let(group::getTrackFormat) }
        val albumIds = List(player.mediaItemCount) { player.getMediaItemAt(it) }.map { MediaItemMapper.toTrackOrNull(it)?.albumId ?: -1L }
        albumMode = ReplayGainPolicy.useAlbum(albumIds, shufflingPlayer.shuffleModeEnabled)
        // The sink sets each song's gain at its first samples; here only a settings or mode change is applied,
        // and only once the current song's metadata is known (never overwrite it with an empty one).
        if (format != null) replayGain.gain = gainFor(format.metadata)
    }

    private val playerListener = object : Player.Listener {
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = updateGain()

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            eq.attach(audioSessionId)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            ) {
                sleepTimer.onTrackEnded()
            }
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) consecutiveErrors = 0 // the user picked a track
            mediaItem?.let { playCountTracker.onTrackStarted(MediaItemMapper.idOf(it)) }
            pushWidget()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) = pushIsland()

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) sleepTimer.onTrackEnded()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) consecutiveErrors = 0 else saveState()
            pushWidget()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (!timeline.isEmpty) hadItems = true
            updateGain()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback error ${error.errorCodeName}", error)
            consecutiveErrors++
            val resume = player.playWhenReady
            val index = player.currentMediaItemIndex
            // Tell the UI explicitly: controllers never see playerError once prepare() below clears it.
            val title = player.currentMediaItem?.mediaMetadata?.title?.toString()
            session.broadcastCustomCommand(
                SessionCommand(ACTION_PLAYBACK_ERROR, Bundle.EMPTY),
                PlaybackErrors.args(title ?: error.errorCodeName),
            )
            val count = player.mediaItemCount
            if (index !in 0 until count) return
            when (PlaybackPolicy.afterError(error.errorCode, index, count, resume, consecutiveErrors)) {
                PlaybackPolicy.ErrorRecovery.PAUSE_AND_KEEP -> player.playWhenReady = false
                PlaybackPolicy.ErrorRecovery.REMOVE_AND_STOP -> {
                    player.removeMediaItem(index)
                    player.playWhenReady = false
                }
                PlaybackPolicy.ErrorRecovery.REMOVE_AND_PREPARE_PAUSED -> {
                    player.removeMediaItem(index)
                    player.playWhenReady = false
                    player.prepare()
                }
                PlaybackPolicy.ErrorRecovery.REMOVE_AND_PLAY -> {
                    player.removeMediaItem(index)
                    player.prepare()
                    player.play()
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (controller.packageName != packageName) {
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()
            }
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_SLEEP_START, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SLEEP_END_OF_TRACK, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SLEEP_CANCEL, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        /**
         * Play from the widget or a headset while the service was off: Media3 asks for something to
         * play. Waits for the saved queue to be restored and hands it back unchanged (order, track,
         * position); an empty list when there is nothing to resume.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                restoreJob.join()
                if (player.mediaItemCount > 0) {
                    shufflingPlayer.keepOrderOnce(List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId })
                }
                result.set(PlaybackResumption.of(player))
            }
            return result
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_SLEEP_START -> sleepTimer.start(args.getLong(EXTRA_MS))
                ACTION_SLEEP_END_OF_TRACK -> sleepTimer.startEndOfTrack()
                ACTION_SLEEP_CANCEL -> sleepTimer.cancel()
                else -> return Futures.immediateFuture(
                    SessionResult(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED),
                )
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** Items may arrive without a URI (e.g. from external controllers); resolve them by id. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.mapNotNull { item ->
                if (item.localConfiguration != null) {
                    item
                } else {
                    libraryRepository.trackById(MediaItemMapper.idOf(item))
                        ?.let(MediaItemMapper::toMediaItem)
                }
            }
            return Futures.immediateFuture(resolved.toMutableList())
        }
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val RESTORE_TIMEOUT_MS = 5_000L
        private const val SAVE_INTERVAL_MS = 5_000L
        private const val PROGRESS_INTERVAL_MS = 1_000L

        const val ACTION_SLEEP_START = "app.brano.SLEEP_START"
        const val ACTION_SLEEP_END_OF_TRACK = "app.brano.SLEEP_END_OF_TRACK"
        const val ACTION_SLEEP_CANCEL = "app.brano.SLEEP_CANCEL"
        const val EXTRA_MS = "ms"

        /** Sent by the service to its controllers when an item fails; args via [PlaybackErrors]. */
        const val ACTION_PLAYBACK_ERROR = "app.brano.PLAYBACK_ERROR"

        private const val EXTRA_SLEEP_KIND = "sleep_kind"
        private const val EXTRA_SLEEP_REMAINING_MS = "sleep_remaining_ms"
        private const val KIND_COUNTING = "counting"
        private const val KIND_END_OF_TRACK = "end_of_track"

        @OptIn(ExperimentalCoroutinesApi::class)
        private val saveDispatcher = Dispatchers.IO.limitedParallelism(1)

        internal fun SleepTimerState.toBundle(): Bundle = Bundle().also { b ->
            when (this) {
                SleepTimerState.Off -> Unit
                SleepTimerState.EndOfTrack -> b.putString(EXTRA_SLEEP_KIND, KIND_END_OF_TRACK)
                is SleepTimerState.Counting -> {
                    b.putString(EXTRA_SLEEP_KIND, KIND_COUNTING)
                    b.putLong(EXTRA_SLEEP_REMAINING_MS, remainingMs)
                }
            }
        }

        internal fun sleepStateOf(extras: Bundle): SleepTimerState =
            when (extras.getString(EXTRA_SLEEP_KIND)) {
                KIND_COUNTING -> SleepTimerState.Counting(extras.getLong(EXTRA_SLEEP_REMAINING_MS))
                KIND_END_OF_TRACK -> SleepTimerState.EndOfTrack
                else -> SleepTimerState.Off
            }
    }
}

/** Pure decisions of [PlaybackService], kept separate so they can be unit-tested. */
internal object PlaybackPolicy {
    enum class ErrorRecovery { REMOVE_AND_PLAY, REMOVE_AND_PREPARE_PAUSED, REMOVE_AND_STOP, PAUSE_AND_KEEP }

    /** After this many errors in a row without anything playing, stop skipping. */
    const val MAX_CONSECUTIVE_ERRORS = 3

    /** An empty queue is only persisted once this service instance actually held items. */
    fun shouldSaveQueue(itemCount: Int, hadItems: Boolean): Boolean = itemCount > 0 || hadItems

    /** IO (2xxx), parsing (3xxx) and decoding (4xxx) failures: the file itself cannot be played. */
    fun isSourceError(errorCode: Int): Boolean = errorCode in 2000..4999

    /**
     * What to do when the item at [index] of [itemCount] fails with [errorCode]. Only a source error
     * removes the item, and only while fewer than [MAX_CONSECUTIVE_ERRORS] errors happened in a row
     * ([consecutiveErrors] includes this one); anything else pauses and keeps the queue intact.
     * After a removal playback continues only if a next item exists and playback was already wanted.
     */
    fun afterError(
        errorCode: Int,
        index: Int,
        itemCount: Int,
        wasPlayWhenReady: Boolean,
        consecutiveErrors: Int,
    ): ErrorRecovery = when {
        !isSourceError(errorCode) || consecutiveErrors >= MAX_CONSECUTIVE_ERRORS -> ErrorRecovery.PAUSE_AND_KEEP
        index >= itemCount - 1 -> ErrorRecovery.REMOVE_AND_STOP
        wasPlayWhenReady -> ErrorRecovery.REMOVE_AND_PLAY
        else -> ErrorRecovery.REMOVE_AND_PREPARE_PAUSED
    }
}

/** Arguments of the [PlaybackService.ACTION_PLAYBACK_ERROR] command the service sends to its controllers. */
internal object PlaybackErrors {
    private const val EXTRA_TITLE = "title"

    fun args(title: String?): Bundle = Bundle().apply { putString(EXTRA_TITLE, title) }

    fun titleOf(args: Bundle, fallback: String = ""): String = args.getString(EXTRA_TITLE) ?: fallback
}
