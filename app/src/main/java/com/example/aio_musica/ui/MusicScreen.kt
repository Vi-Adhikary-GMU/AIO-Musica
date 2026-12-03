package com.example.aio_musica.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.aio_musica.R
import com.example.aio_musica.library.LibraryViewModel
import com.example.aio_musica.library.Song
import com.example.aio_musica.playback.PlaybackController
import com.example.aio_musica.playback.PlaybackState
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Displays the Original Music Player and Mixer tabs.
 *
 * Reads imported songs from the shared LibraryViewModel and shows the controls for
 * [PlaybackController], which owns the audio. Because the player lives outside this
 * screen, a song keeps playing when the user changes tabs or leaves the app, and this
 * screen simply picks up the current song again when it reopens.
 */
class MusicScreen : Fragment() {

    private val libraryViewModel: LibraryViewModel by activityViewModels()
    private val stemMixerViewModel: StemMixerViewModel by activityViewModels()

    private var songs: List<Song> = emptyList()
    private var isSeeking = false
    private var askedForNotificationPermission = false

    /** The cover path currently drawn (null = the placeholder), so we only decode when it changes. */
    private var shownCoverPath: String? = null

    private lateinit var songPicker: Spinner
    private lateinit var albumArtwork: ImageView
    private lateinit var songTitle: TextView
    private lateinit var songArtist: TextView
    private lateinit var songProgress: SeekBar
    private lateinit var currentTime: TextView
    private lateinit var totalTime: TextView
    private lateinit var playPauseButton: Button
    private lateinit var previousButton: Button
    private lateinit var nextButton: Button

    /** Playback works whatever the answer; without it only the notification is missing. */
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /**
     * Creates the Music screen layout.
     */
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.music_screen, container, false)
    }

    /**
     * Initializes the tabs and Original Music Player.
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupTabs(view)
        setupPlayer(view)
        observePlayback()
    }

    /**
     * Configures the existing Original and Mixer tabs.
     *
     * Creates the Mixer fragment once and switches visibility
     * between the two interfaces.
     */
    private fun setupTabs(view: View) {
        val tabs = view.findViewById<TabLayout>(R.id.musicTabs)
        val originalContent = view.findViewById<View>(R.id.originalContent)
        val mixerContainer = view.findViewById<View>(R.id.mixerContainer)

        if (childFragmentManager.findFragmentById(R.id.mixerContainer) == null) {
            childFragmentManager.beginTransaction()
                .replace(R.id.mixerContainer, StemMixerScreen())
                .commit()
        }

        fun showMixer(show: Boolean) {
            originalContent.visibility = if (show) View.GONE else View.VISIBLE
            mixerContainer.visibility = if (show) View.VISIBLE else View.GONE

            // Pause the original song when opening the Mixer.
            if (show && PlaybackController.state.value.isPlaying) {
                PlaybackController.pause()
            }
        }

        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                showMixer(tab.position == 1)
            }

            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        showMixer(tabs.selectedTabPosition == 1)
    }

    /**
     * Connects the Original player controls to the Library.
     *
     * Reloads the saved songs, hands them to the player, populates the song
     * selector, and configures playback buttons and seeking.
     */
    private fun setupPlayer(view: View) {
        songPicker = view.findViewById(R.id.songPicker)
        albumArtwork = view.findViewById(R.id.albumArtwork)
        shownCoverPath = null // The view is new, so draw the cover again.
        songTitle = view.findViewById(R.id.songTitle)
        songArtist = view.findViewById(R.id.songArtist)
        songProgress = view.findViewById(R.id.songProgress)
        currentTime = view.findViewById(R.id.currentTime)
        totalTime = view.findViewById(R.id.totalTime)
        playPauseButton = view.findViewById(R.id.playPauseButton)
        previousButton = view.findViewById(R.id.previousSongButton)
        nextButton = view.findViewById(R.id.nextSongButton)

        // Load songs previously imported into the Library. A song that is already
        // playing stays untouched as long as it is still in the Library.
        PlaybackController.attach(requireContext())
        libraryViewModel.reload()
        songs = libraryViewModel.state.value.songs

        // Preserve the playlist queue when returning to Music.
        val playbackState = PlaybackController.state.value
        if (playbackState.isPlaylistQueue) {
            val songsById = songs.associateBy { it.id }
            val playlistQueue = playbackState.queue.mapNotNull {
                songsById[it.id]
            }
            if (playlistQueue.isNotEmpty()) {
                PlaybackController.syncQueue(playlistQueue, isPlaylistQueue = true)
            } else {
                PlaybackController.syncQueue(songs)
            }
        } else {
            PlaybackController.syncQueue(songs)
        }

        val songNames = songs.map { "${it.title} - ${it.artist}" }

        val adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            songNames
        )

        adapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )
        songPicker.adapter = adapter

        // Show the song that is already loaded (for example after changing tabs).
        val currentIndex = songs.indexOfFirst {
            it.id == PlaybackController.state.value.currentSong?.id
        }
        if (currentIndex in songs.indices) {
            songPicker.setSelection(currentIndex, false)
        }

        songPicker.isEnabled = songs.isNotEmpty()

        // Prepare the selected song without automatically playing it.
        songPicker.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    selectedView: View?,
                    position: Int,
                    id: Long
                ) {
                    val selectedSong = songs.getOrNull(position) ?: return
                    if (selectedSong.id != PlaybackController.state.value.currentSong?.id) {
                        PlaybackController.syncQueue(songs)
                        PlaybackController.select(position)
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        playPauseButton.setOnClickListener {
            askForNotificationPermissionOnce()
            PlaybackController.toggle()
        }

        // The selector follows along in render().
        previousButton.setOnClickListener {
            PlaybackController.skipToPrevious(
                autoPlay = PlaybackController.state.value.isPlaying
            )
        }

        nextButton.setOnClickListener {
            PlaybackController.skipToNext(
                autoPlay = PlaybackController.state.value.isPlaying
            )
        }

        // Allow the user to move to a specific playback position.
        songProgress.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (fromUser) {
                        currentTime.text = formatPlaybackTime(progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isSeeking = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    PlaybackController.seekTo(songProgress.progress)
                    isSeeking = false
                }
            }
        )
    }

    /**
     * Keeps the controls in step with the player while this screen is visible.
     *
     * Covers changes made here and changes made from the notification, such as
     * Next or a new position on the timeline.
     */
    private fun observePlayback() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    PlaybackController.state.collect { render(it) }
                }
                launch {
                    PlaybackController.loadErrors.collect {
                        Toast.makeText(
                            requireContext(),
                            R.string.player_load_error,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                // Moves the timeline roughly every 500 milliseconds while playing.
                launch {
                    while (true) {
                        if (PlaybackController.state.value.isPlaying && !isSeeking) {
                            showPosition(PlaybackController.currentPosition())
                        }
                        delay(500L)
                    }
                }
            }
        }
    }

    /** Draws the song, buttons and timeline for [state]. */
    private fun render(state: PlaybackState) {
        val song = state.currentSong
        songTitle.text = song?.title ?: getString(R.string.player_no_song)
        songArtist.text = song?.artist ?: getString(R.string.player_unknown_artist)
        showCover(song?.coverPath)

        val libraryIndex = songs.indexOfFirst {
            it.id == song?.id
        }
        if (libraryIndex >= 0 && songPicker.selectedItemPosition != libraryIndex) {
            songPicker.setSelection(libraryIndex, false)
        }

        previousButton.isEnabled = state.queue.size > 1
        nextButton.isEnabled = state.queue.size > 1
        playPauseButton.isEnabled = state.isLoaded
        playPauseButton.setText(
            if (state.isPlaying) R.string.player_pause else R.string.player_play
        )

        songProgress.isEnabled = state.isLoaded
        songProgress.max = state.durationMs
        totalTime.text = formatPlaybackTime(state.durationMs)
        if (!isSeeking) {
            showPosition(if (state.isLoaded) PlaybackController.currentPosition() else 0)
        }

        // Tell the Mixer which song it can separate.
        stemMixerViewModel.setCurrentSong(if (state.isLoaded) song else null)
    }

    private fun showPosition(positionMs: Int) {
        songProgress.progress = positionMs
        currentTime.text = formatPlaybackTime(positionMs)
    }

    /** Shows the song's cover, or the placeholder icon when it has none. */
    private fun showCover(path: String?) {
        if (path == shownCoverPath) return
        shownCoverPath = path

        val cover = path?.let { loadCover(it) }
        if (cover != null) {
            albumArtwork.setImageBitmap(cover)
        } else {
            albumArtwork.setImageResource(android.R.drawable.ic_menu_gallery)
        }
    }

    /** Decodes a cover at a sensible size so huge images don't use too much memory. */
    private fun loadCover(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /**
     * Asks once for permission to show the playback notification (Android 13+).
     *
     * Music starts either way; without permission the controls just are not
     * shown outside the app.
     */
    private fun askForNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (askedForNotificationPermission) return
        askedForNotificationPermission = true

        val granted = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

/**
 * Formats a playback position in minutes and seconds.
 *
 * @param milliseconds Playback time in milliseconds.
 * @return Formatted time such as "2:15". Negative values become "0:00".
 */
internal fun formatPlaybackTime(milliseconds: Int): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}