package com.example.aio_musica.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.example.aio_musica.library.Song
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the player is doing right now.
 *
 * [positionMs] is only a snapshot taken when something happens (play, pause, seek, new
 * song). Use [PlaybackController.currentPosition] for a live value.
 *
 * @property queue Songs that can be played, in order.
 * @property index Position of the current song in [queue], or -1 for none.
 * @property isLoaded True when audio for the current song is ready to play.
 * @property isPlaying True while audio is being played.
 * @property positionMs Playback position at the last event, in milliseconds.
 * @property durationMs Length of the current song in milliseconds.
 * @property isPlaylistQueue True when playing from a playlist queue.
 */
data class PlaybackState(
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val isLoaded: Boolean = false,
    val isPlaying: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val isPlaylistQueue: Boolean = false
) {
    val currentSong: Song? get() = queue.getOrNull(index)
}

/** Index of the song after [index], wrapping to the start. Returns -1 for an empty queue. */
internal fun nextIndex(index: Int, size: Int): Int =
    if (size <= 0) -1 else (index + 1) % size

/** Index of the song before [index], wrapping to the end. Returns -1 for an empty queue. */
internal fun previousIndex(index: Int, size: Int): Int =
    if (size <= 0) -1 else (index - 1 + size) % size

/**
 * Owns the one MediaPlayer used for the Original tab.
 *
 * The player lives here instead of in MusicScreen so audio keeps going when the screen is
 * closed, the user switches tabs, or the app is sent to the background. [PlaybackService]
 * watches [state] and shows the notification with the playback controls; the notification
 * calls back into this object.
 *
 * All calls must be made on the main thread.
 */
object PlaybackController {

    private var appContext: Context? = null
    private var player: MediaPlayer? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val _loadErrors = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits once each time a song cannot be opened or playback fails. */
    val loadErrors: SharedFlow<Unit> = _loadErrors.asSharedFlow()

    private var focusRequest: AudioFocusRequest? = null
    private var resumeAfterFocusLoss = false
    private var noisyReceiverRegistered = false

    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    /** Pauses when headphones are unplugged or the Bluetooth speaker disconnects. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            pause()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeAfterFocusLoss = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeAfterFocusLoss = _state.value.isPlaying
                pause(abandonFocus = false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player?.setVolume(0.3f, 0.3f)
            AudioManager.AUDIOFOCUS_GAIN -> {
                player?.setVolume(1f, 1f)
                if (resumeAfterFocusLoss) {
                    resumeAfterFocusLoss = false
                    play()
                }
            }
        }
    }

    /** Gives the controller a context. Safe to call repeatedly. */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** Live playback position of the current song in milliseconds. */
    fun currentPosition(): Int = try {
        player?.currentPosition ?: _state.value.positionMs
    } catch (e: IllegalStateException) {
        _state.value.positionMs
    }

    /**
     * Updates the playback queue while preserving the current song
     * if it remains available in the supplied songs.
     *
     * Otherwise, releases the current player and prepares the first
     * available song without starting playback.
     *
     * @param songs Songs to include in the playback queue, in order.
     * @param isPlaylistQueue Whether the queue represents a playlist.
     */
    fun syncQueue(
        songs: List<Song>,
        isPlaylistQueue: Boolean = false
    ) {
        val current = _state.value.currentSong

        val keep = if (current != null && player != null) {
            songs.indexOfFirst {
                it.id == current.id && it.uri == current.uri
            }
        } else {
            -1
        }
        if (keep >= 0) {
            _state.update {
                it.copy(queue = songs,index = keep,isPlaylistQueue = isPlaylistQueue)
            }
            return
        }
        releasePlayer()
        _state.value = PlaybackState(queue = songs, isPlaylistQueue = isPlaylistQueue)
        if (songs.isNotEmpty()) {
            load(0, autoPlay = false)
        }
    }

    /**
     * Starts playback of a playlist from the specified song.
     *
     * Replaces the current queue with the supplied songs in order.
     * Invalid selections leave the current playback unchanged.
     *
     * Precondition: The controller has been attached to a context.
     *
     * @param songs Ordered songs belonging to the playlist.
     * @param startIndex Index of the song to begin playing.
     */
    fun playPlaylist(songs: List<Song>, startIndex: Int = 0) {
        if (startIndex !in songs.indices || appContext == null) {
            return
        }
        releasePlayer()
        _state.value = PlaybackState(queue = songs.toList(), isPlaylistQueue = true)
        load(startIndex, autoPlay = true)
    }

    /**
     * Removes a deleted Library song from the active playback queue.
     *
     * Preserves playback if the current song is unaffected.
     * If the current song is deleted, stops playback and prepares
     * the first remaining song without automatically playing it.
     * An empty queue clears the playback state.
     *
     * @param songId ID of the deleted Library song.
     */
    fun removeDeletedSong(songId: String) {
        val state = _state.value

        // Nothing to update if the song is not in the active queue.
        if (state.queue.none { it.id == songId }) return
        val remaining = state.queue.filterNot { it.id == songId }
        syncQueue(
            remaining,
            isPlaylistQueue = state.isPlaylistQueue && remaining.isNotEmpty()
        )
    }

    /** Prepares the song at [index] without starting it. */
    fun select(index: Int) {
        load(index, autoPlay = false)
    }

    /** Moves to the next song, wrapping to the first. Starts it when [autoPlay] is true. */
    fun skipToNext(autoPlay: Boolean) {
        val s = _state.value
        if (s.queue.size < 2) return
        load(nextIndex(s.index, s.queue.size), autoPlay)
    }

    /** Moves to the previous song, wrapping to the last. Starts it when [autoPlay] is true. */
    fun skipToPrevious(autoPlay: Boolean) {
        val s = _state.value
        if (s.queue.size < 2) return
        load(previousIndex(s.index, s.queue.size), autoPlay)
    }

    fun toggle() {
        if (_state.value.isPlaying) pause() else play()
    }

    fun play() {
        val p = player ?: return
        if (!requestAudioFocus()) return

        try {
            p.start()
        } catch (e: IllegalStateException) {
            fail()
            return
        }

        registerNoisyReceiver()
        _state.update { it.copy(isPlaying = true, positionMs = p.currentPosition) }
        startService()
    }

    fun pause(abandonFocus: Boolean = true) {
        val p = player ?: return

        try {
            if (p.isPlaying) p.pause()
        } catch (e: IllegalStateException) {
            fail()
            return
        }

        unregisterNoisyReceiver()
        if (abandonFocus) abandonAudioFocus()
        _state.update { it.copy(isPlaying = false, positionMs = p.currentPosition) }
    }

    /** Jumps to [positionMs] in the current song. */
    fun seekTo(positionMs: Int) {
        val p = player ?: return
        val target = positionMs.coerceIn(0, _state.value.durationMs)

        try {
            p.seekTo(target)
        } catch (e: IllegalStateException) {
            fail()
            return
        }
        _state.update { it.copy(positionMs = target) }
    }

    /** Opens the song at [index], replacing whatever was loaded. */
    private fun load(index: Int, autoPlay: Boolean): Boolean {
        val context = appContext ?: return false
        val song = _state.value.queue.getOrNull(index) ?: return false

        releasePlayer()

        val newPlayer = try {
            MediaPlayer.create(
                context, song.uri, null, audioAttributes, AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        } catch (e: Exception) {
            null
        }

        if (newPlayer == null) {
            _state.update {
                it.copy(
                    index = index, isLoaded = false, isPlaying = false,
                    positionMs = 0, durationMs = 0
                )
            }
            _loadErrors.tryEmit(Unit)
            return false
        }

        // Keep the CPU awake so the song does not stall with the screen off.
        newPlayer.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
        newPlayer.setOnCompletionListener { onCompleted() }
        newPlayer.setOnErrorListener { _, _, _ ->
            fail()
            true
        }

        player = newPlayer
        _state.update {
            it.copy(
                index = index, isLoaded = true, isPlaying = false,
                positionMs = 0, durationMs = newPlayer.duration.coerceAtLeast(0)
            )
        }

        if (autoPlay) play()
        return true
    }

    /** Plays on to the next song, or rewinds and stops after the last one. */
    private fun onCompleted() {
        val s = _state.value
        if (s.index < s.queue.lastIndex) {
            load(s.index + 1, autoPlay = true)
            return
        }

        try {
            player?.seekTo(0)
        } catch (e: IllegalStateException) {
            // Nothing to rewind; the state below is still correct.
        }
        unregisterNoisyReceiver()
        abandonAudioFocus()
        _state.update { it.copy(isPlaying = false, positionMs = 0) }
    }

    /** Drops the broken player and tells the UI. */
    private fun fail() {
        releasePlayer()
        _state.update {
            it.copy(isLoaded = false, isPlaying = false, positionMs = 0, durationMs = 0)
        }
        _loadErrors.tryEmit(Unit)
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        resumeAfterFocusLoss = false
        unregisterNoisyReceiver()
        abandonAudioFocus()
    }

    /** Starts [PlaybackService] so the notification appears and the process stays alive. */
    private fun startService() {
        val context = appContext ?: return
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, PlaybackService::class.java)
            )
        } catch (e: IllegalStateException) {
            // Android refused a background start. Audio still plays; only the
            // notification is missing until the app is opened again.
        } catch (e: SecurityException) {
            // Foreground service permission missing; same fallback.
        }
    }

    private fun audioManager(): AudioManager? =
        appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun requestAudioFocus(): Boolean {
        val manager = audioManager() ?: return true

        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { focusRequest = it }
            manager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(
                focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
            )
        }

        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val manager = audioManager() ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { manager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(focusListener)
        }
    }

    private fun registerNoisyReceiver() {
        val context = appContext ?: return
        if (noisyReceiverRegistered) return

        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        val context = appContext ?: return
        if (!noisyReceiverRegistered) return

        context.unregisterReceiver(noisyReceiver)
        noisyReceiverRegistered = false
    }
}
