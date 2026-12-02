package com.example.aio_musica.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState as SessionPlaybackState
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.example.aio_musica.MainActivity
import com.example.aio_musica.R
import com.example.aio_musica.library.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps music playing when the app is closed and shows the playback controls.
 *
 * The audio itself is owned by [PlaybackController]. This service only:
 *  - runs in the foreground while a song is playing so Android does not stop the app,
 *  - publishes the song to a [MediaSession], which gives the notification shade and lock
 *    screen the title, artist, timeline and play/pause/previous/next buttons,
 *  - sends button presses back to [PlaybackController].
 *
 * Tapping the notification opens the Music tab.
 */
class PlaybackService : Service() {

    private lateinit var notificationManager: NotificationManager
    private lateinit var session: MediaSession
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var isForeground = false

    override fun onCreate() {
        super.onCreate()

        notificationManager = getSystemService(NotificationManager::class.java)
        createChannel()

        session = MediaSession(this, SESSION_TAG).apply {
            @Suppress("DEPRECATION")
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = PlaybackController.play()
                override fun onPause() = PlaybackController.pause()
                override fun onSkipToNext() = PlaybackController.skipToNext(autoPlay = true)
                override fun onSkipToPrevious() =
                    PlaybackController.skipToPrevious(autoPlay = true)
                override fun onSeekTo(pos: Long) = PlaybackController.seekTo(pos.toInt())
                override fun onStop() {
                    PlaybackController.pause()
                    shutDown()
                }
            })
            isActive = true
        }

        // Runs right away with the current state, then again on every change.
        scope.launch {
            PlaybackController.state.collect { render(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> PlaybackController.play()
            ACTION_PAUSE -> PlaybackController.pause()
            ACTION_NEXT -> PlaybackController.skipToNext(autoPlay = true)
            ACTION_PREVIOUS -> PlaybackController.skipToPrevious(autoPlay = true)
            ACTION_DISMISS -> shutDown()
            else -> {
                // Started with startForegroundService(): Android requires a
                // foreground notification within a few seconds, even if paused already.
                val state = PlaybackController.state.value
                val song = state.currentSong
                if (song != null) {
                    promote(buildNotification(state, song))
                } else {
                    promote(placeholderNotification())
                    shutDown()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    /** Applies a new playback state to the session and the notification. */
    private fun render(state: PlaybackState) {
        val song = state.currentSong
        if (song == null || !state.isLoaded) {
            shutDown()
            return
        }

        updateSession(state, song)
        val notification = buildNotification(state, song)

        if (state.isPlaying) {
            promote(notification)
        } else {
            // Paused: keep the notification so it can be resumed, but let it be swiped away.
            if (isForeground) {
                stopForeground(STOP_FOREGROUND_DETACH)
                isForeground = false
            }
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun promote(notification: Notification) {
        try {
            startForeground(NOTIFICATION_ID, notification)
            isForeground = true
        } catch (e: IllegalStateException) {
            // Android blocked a foreground start from the background. Keep playing
            // and just show the notification.
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun shutDown() {
        session.isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        isForeground = false
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    /** Gives the system the song details, the timeline and the buttons it may show. */
    private fun updateSession(state: PlaybackState, song: Song) {
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, song.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, song.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, song.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs.toLong())
                .build()
        )

        var actions = SessionPlaybackState.ACTION_PLAY or
            SessionPlaybackState.ACTION_PAUSE or
            SessionPlaybackState.ACTION_PLAY_PAUSE or
            SessionPlaybackState.ACTION_SEEK_TO or
            SessionPlaybackState.ACTION_STOP
        if (state.queue.size > 1) {
            actions = actions or
                SessionPlaybackState.ACTION_SKIP_TO_NEXT or
                SessionPlaybackState.ACTION_SKIP_TO_PREVIOUS
        }

        session.setPlaybackState(
            SessionPlaybackState.Builder()
                .setActions(actions)
                .setState(
                    if (state.isPlaying) {
                        SessionPlaybackState.STATE_PLAYING
                    } else {
                        SessionPlaybackState.STATE_PAUSED
                    },
                    state.positionMs.toLong(),
                    if (state.isPlaying) 1f else 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        )
    }

    private fun buildNotification(state: PlaybackState, song: Song): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        // Buttons for Android versions that draw them from the notification itself.
        val hasQueue = state.queue.size > 1
        var buttonCount = 0
        if (hasQueue) {
            builder.addAction(
                action(android.R.drawable.ic_media_previous, R.string.player_previous, ACTION_PREVIOUS)
            )
            buttonCount++
        }
        builder.addAction(
            if (state.isPlaying) {
                action(android.R.drawable.ic_media_pause, R.string.player_pause, ACTION_PAUSE)
            } else {
                action(android.R.drawable.ic_media_play, R.string.player_play, ACTION_PLAY)
            }
        )
        buttonCount++
        if (hasQueue) {
            builder.addAction(
                action(android.R.drawable.ic_media_next, R.string.player_next, ACTION_NEXT)
            )
            buttonCount++
        }

        return builder
            .setSmallIcon(R.drawable.ic_notification_music)
            .setContentTitle(song.title)
            .setContentText(song.artist)
            .setContentIntent(openMusicTabIntent())
            .setDeleteIntent(servicePendingIntent(ACTION_DISMISS))
            .setOngoing(state.isPlaying)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(*IntArray(buttonCount.coerceAtMost(3)) { it })
            )
            .build()
    }

    /** Shown for an instant when the service is started but there is nothing to play. */
    private fun placeholderNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_notification_music)
            .setContentTitle(getString(R.string.app_name))
            .build()
    }

    private fun action(iconRes: Int, labelRes: Int, action: String): Notification.Action =
        Notification.Action.Builder(
            Icon.createWithResource(this, iconRes),
            getString(labelRes),
            servicePendingIntent(action)
        ).build()

    private fun servicePendingIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** Tapping the notification brings the app forward on the Music tab. */
    private fun openMusicTabIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_MUSIC_TAB, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.playback_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 1
        const val SESSION_TAG = "AioMusicaSession"

        const val ACTION_PLAY = "com.example.aio_musica.action.PLAY"
        const val ACTION_PAUSE = "com.example.aio_musica.action.PAUSE"
        const val ACTION_NEXT = "com.example.aio_musica.action.NEXT"
        const val ACTION_PREVIOUS = "com.example.aio_musica.action.PREVIOUS"
        const val ACTION_DISMISS = "com.example.aio_musica.action.DISMISS"
    }
}
