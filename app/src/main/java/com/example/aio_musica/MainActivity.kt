package com.example.aio_musica

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.ImageButton
import android.widget.ProgressBar
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.aio_musica.mvsep.MvsepClient
import com.example.aio_musica.playback.PlaybackController
import com.example.aio_musica.playback.PlaybackState
import com.example.aio_musica.ui.formatPlaybackTime
import com.example.aio_musica.ui.FileScreen
import com.example.aio_musica.ui.LibraryScreen
import com.example.aio_musica.ui.MusicScreen
import com.example.aio_musica.ui.PlaylistScreen
import com.example.aio_musica.ui.StemMixerViewModel
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Main activity for AIO Musica.
 *
 * Hosts the application's navigation screens, initializes MVSEP
 * integration, and displays the startup branding animation.
 *
 * Navigation between File, Music, Playlist, and Library screens
 * is handled using fragments.
 */
class MainActivity : AppCompatActivity() {

    /**
     * Initializes the main application interface.
     *
     * Installs the system splash screen, loads the main layout,
     * configures MVSEP integration and bottom navigation, and
     * plays the branding animation on initial launch.
     *
     * @param savedInstanceState Previously saved activity state,
     * or null when the activity is first created.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()

        super.onCreate(savedInstanceState)

        // Fade out Android's system splash screen.
        splashScreen.setOnExitAnimationListener { provider ->
            provider.view.animate()
                .alpha(0f)
                .setDuration(350L)
                .withEndAction { provider.remove() }
                .start()
        }

        setContentView(R.layout.activity_main)

        // Initialize MVSEP integration using the configured API token.
        initializeMvsep()

        // Opened from the playback notification: go straight to Music.
        val openMusicTab = intent.getBooleanExtra(EXTRA_OPEN_MUSIC_TAB, false)

        // Play branding only on initial launch (not when returning to a song).
        if (savedInstanceState == null && !openMusicTab) {
            showBrandingAnimation()
        } else {
            findViewById<FrameLayout>(
                R.id.brandingOverlay
            ).visibility = View.GONE
        }

        // Apply system bar spacing to the main layout.
        ViewCompat.setOnApplyWindowInsetsListener(
            findViewById(R.id.main)
        ) { view, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars()
            )

            view.setPadding(
                systemBars.left,
                systemBars.top,
                systemBars.right,
                0
            )

            insets
        }

        // Configure navigation between application screens.
        val bottomNavigation =
            findViewById<BottomNavigationView>(R.id.bottomNavigation)

        bottomNavigation.setOnItemSelectedListener { item ->
            val selectedScreen: Fragment = when (item.itemId) {
                R.id.nav_file -> FileScreen()
                R.id.nav_music -> MusicScreen()
                R.id.nav_playlist -> PlaylistScreen()
                R.id.nav_library -> LibraryScreen()
                else -> return@setOnItemSelectedListener false
            }

            supportFragmentManager.beginTransaction()
                .replace(R.id.fragmentContainer, selectedScreen)
                .commit()

            // Update mini-player visibility for the selected screen.
            renderMiniPlayer(item.itemId, PlaybackController.state.value)
            true
        }

        // Display the File screen on initial launch, or Music when opened
        // from the playback notification.
        if (savedInstanceState == null) {
            bottomNavigation.selectedItemId =
                if (openMusicTab) R.id.nav_music else R.id.nav_file
        }

        // Initialize compact playback controls.
        setupMiniPlayer(bottomNavigation)
    }

    /**
     * Handles the playback notification being tapped while the app is
     * already running, by switching to the Music tab.
     *
     * @param intent The new intent delivered to this activity.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        if (intent.getBooleanExtra(EXTRA_OPEN_MUSIC_TAB, false)) {
            findViewById<BottomNavigationView>(R.id.bottomNavigation)
                .selectedItemId = R.id.nav_music
        }
    }

    companion object {
        /** Intent extra set by the playback notification to open the Music tab. */
        const val EXTRA_OPEN_MUSIC_TAB = "com.example.aio_musica.OPEN_MUSIC_TAB"
    }

    /**
     * Displays the AIO Musica startup branding animation.
     *
     * Randomly rotates the logo to one of five preset angles
     * (0, 15, 30, 45, or 60 degrees) on each initial launch.
     * The logo and title fade into view together, remain visible,
     * and then fade out to reveal the main application.
     *
     * Precondition: The main layout and branding views are loaded.
     * Postcondition: The branding overlay is hidden after animation.
     */
    private fun showBrandingAnimation() {
        val overlay = findViewById<FrameLayout>(R.id.brandingOverlay)
        val title = findViewById<TextView>(R.id.brandingTitle)
        val logo = findViewById<ImageView>(R.id.brandingLogo)

        // Pick a random logo rotation for this startup.
        logo.rotation = listOf(0f, 15f, 30f, 45f, 60f).random()

        // Start with both branding elements invisible.
        title.alpha = 0f
        logo.alpha = 0f

        // Fade in the logo and title.
        logo.animate().alpha(1f).setDuration(700L).start()

        title.animate().alpha(1f).setDuration(700L).withEndAction {

            // Hold the branding briefly before fading out.
            overlay.postDelayed({
                overlay.animate().alpha(0f).setDuration(1000L)
                    .withEndAction {
                        overlay.visibility = View.GONE
                    }.start()
            }, 1000L)
        }.start()
    }

    /**
     * Configures the stem mixer with the MVSEP repository.
     *
     * Reads the API token from the build configuration. If the
     * token is blank, initialization is skipped. Otherwise,
     * creates the repository and configures the shared mixer
     * ViewModel for track separation.
     *
     * Precondition: The activity has been created.
     * Postcondition: The mixer ViewModel is configured when
     * a nonblank API token is available.
     */
    private fun initializeMvsep() {
        val token = BuildConfig.MVSEP_API_TOKEN

        if (token.isBlank()) {
            return
        }

        val repository = MvsepClient.createRepository(token)

        val viewModel = ViewModelProvider(this)
            .get(StemMixerViewModel::class.java)

        viewModel.configure(repository)
    }

    /**
     * Initializes the compact music player and its controls.
     *
     * Observes the shared PlaybackController while the activity
     * is visible. Updates playback information without creating
     * or managing a separate audio player.
     *
     * @param navigation The application's bottom navigation view.
     */
    private fun setupMiniPlayer(navigation: BottomNavigationView) {
        val playPause =
            findViewById<ImageButton>(R.id.miniPlayerPlayPause)

        val next =
            findViewById<ImageButton>(R.id.miniPlayerNext)

        val titleArea =
            findViewById<View>(R.id.miniPlayerTitleArea)

        // Control the existing shared audio player.
        playPause.setOnClickListener {
            PlaybackController.toggle()
        }

        // Preserve the current playing or paused state when skipping.
        next.setOnClickListener {
            PlaybackController.skipToNext(
                autoPlay = PlaybackController.state.value.isPlaying
            )
        }

        // Return to the full music screen.
        titleArea.setOnClickListener {
            navigation.selectedItemId = R.id.nav_music
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {

                // Respond to song and playback state changes.
                launch {
                    PlaybackController.state.collect { state ->
                        renderMiniPlayer(
                            navigation.selectedItemId,
                            state
                        )
                    }
                }

                // Refresh the elapsed time while music is playing.
                launch {
                    while (true) {
                        val state = PlaybackController.state.value

                        if (state.isPlaying &&
                            findViewById<View>(
                                R.id.miniPlayer
                            ).visibility == View.VISIBLE
                        ) {
                            updateMiniPlayerProgress(state)
                        }

                        delay(500L)
                    }
                }
            }
        }
    }

    /**
     * Displays the mini-player for a loaded song when the user
     * is outside the Music screen.
     *
     * Updates the song title, playback button, skip availability,
     * and progress information to match the shared playback state.
     *
     * @param destinationId ID of the selected navigation destination.
     * @param state Current state of the shared audio player.
     */
    private fun renderMiniPlayer(
        destinationId: Int,
        state: PlaybackState
    ) {
        val miniPlayer = findViewById<View>(R.id.miniPlayer)
        val song = state.currentSong

        // Hide when Music is open or no playable song is loaded.
        if (destinationId == R.id.nav_music ||
            !state.isLoaded || song == null
        ) {
            miniPlayer.visibility = View.GONE
            return
        }

        miniPlayer.visibility = View.VISIBLE

        findViewById<TextView>(R.id.miniPlayerTitle).text =
            song.title

        val playPause =
            findViewById<ImageButton>(R.id.miniPlayerPlayPause)

        playPause.setImageResource(
            if (state.isPlaying) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play
        )

        playPause.contentDescription = getString(
            if (state.isPlaying) R.string.player_pause
            else R.string.player_play
        )

        val next = findViewById<ImageButton>(R.id.miniPlayerNext)

        // Skipping requires at least two songs.
        next.isEnabled = state.queue.size > 1
        next.alpha = if (next.isEnabled) 1f else 0.4f

        updateMiniPlayerProgress(state)
    }

    /**
     * Refreshes the elapsed playback time and progress indicator.
     *
     * Uses the live position from PlaybackController and restricts
     * it to the duration of the loaded song.
     *
     * @param state Current playback state containing song duration.
     */
    private fun updateMiniPlayerProgress(state: PlaybackState) {
        val position = PlaybackController.currentPosition()
            .coerceIn(0, state.durationMs)

        val progress =
            findViewById<ProgressBar>(R.id.miniPlayerProgress)

        progress.max = state.durationMs.coerceAtLeast(1)
        progress.progress = position

        findViewById<TextView>(R.id.miniPlayerTime).text =
            getString(
                R.string.mini_player_time,
                formatPlaybackTime(position),
                formatPlaybackTime(state.durationMs)
            )
    }
}