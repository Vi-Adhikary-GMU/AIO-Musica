package com.example.aio_musica

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.aio_musica.library.Library
import com.example.aio_musica.library.LibraryStorage
import com.example.aio_musica.library.Playlist
import com.example.aio_musica.library.Song
import com.example.aio_musica.playback.PlaybackController
import com.example.aio_musica.ui.MusicScreen
import com.example.aio_musica.ui.StemMixerViewModel
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.tabs.TabLayout
import org.junit.After
import org.hamcrest.CoreMatchers.allOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Shared test setup for Music and navigation integration tests.
 * Temporarily replaces the saved Library with test data, then releases playback
 * and restores the original Library. Run on a dedicated test emulator.
 */
abstract class MusicTestFixture {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val libraryFile = File(context.filesDir, "library.json")
    private var savedLibrary: ByteArray? = null
    private var backedUp = false
    private lateinit var fixtureFolder: File
    protected lateinit var alpha: Song
    protected lateinit var bravo: Song
    protected lateinit var charlie: Song
    protected var scenario: ActivityScenario<MainActivity>? = null

    /** Clears previous playback, saves Library data and creates isolated WAV fixtures. */
    @Before
    fun setUp() {
        savedLibrary = if (libraryFile.exists()) libraryFile.readBytes() else null
        backedUp = true
        clearPlayback()
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, Manifest.permission.POST_NOTIFICATIONS
            )
        }
        fixtureFolder = File(context.cacheDir, "music-test-${UUID.randomUUID()}")
        check(fixtureFolder.mkdirs())
        alpha = makeSong("Alpha")
        bravo = makeSong("Bravo")
        charlie = makeSong("Charlie")
        saveSongs()
    }

    /** Closes the UI, releases shared playback, restores saved data and deletes test WAVs. */
    @After
    fun tearDown() {
        try {
            scenario?.close()
        } finally {
            try {
                clearPlayback()
            } finally {
                if (backedUp) {
                    val original = savedLibrary
                    if (original == null) libraryFile.delete()
                    else libraryFile.writeBytes(original)
                }
                if (::fixtureFolder.isInitialized) fixtureFolder.deleteRecursively()
            }
        }
    }

    /** Releases MediaPlayer and clears its queue on the required main thread. */
    private fun clearPlayback() {
        instrumentation.runOnMainSync {
            PlaybackController.attach(context)
            PlaybackController.syncQueue(emptyList())
        }
        // The service observes the empty queue and removes its notification.
        instrumentation.waitForIdleSync()
    }

    /** Replaces the temporary Library with songs and an optional test playlist. */
    protected fun saveSongs(vararg songs: Song, playlistSongs: List<Song>? = null) {
        val library = Library()
        songs.forEach { library.addSong(it) }
        if (playlistSongs != null) {
            val playlist = Playlist("Test Playlist", library)
            library.addPlaylist(playlist)
            playlistSongs.forEach { playlist.addSong(it) }
        }
        LibraryStorage(context).save(library)
    }

    /** Launches the app and optionally opens a specified navigation destination. */
    protected fun launch(destination: Int = R.id.nav_file) {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        onActivity { it.findViewById<View>(R.id.brandingOverlay).visibility = View.GONE }
        navigate(destination)
    }

    /** Changes bottom navigation and executes the pending fragment transaction. */
    protected fun navigate(destination: Int) {
        onActivity { activity ->
            activity.findViewById<BottomNavigationView>(R.id.bottomNavigation)
                .selectedItemId = destination
            activity.supportFragmentManager.executePendingTransactions()
        }
    }

    /** Executes a UI action after pending playback and lifecycle updates settle. */
    protected fun onActivity(action: (MainActivity) -> Unit) {
        instrumentation.waitForIdleSync()
        scenario!!.onActivity { action(it) }
    }

    /** Creates a missing-file song for the invalid audio test. */
    protected fun brokenSong(): Song = Song(
        UUID.randomUUID().toString(), "Broken", "Fixture Artist", "Fixture Album",
        Uri.fromFile(File(fixtureFolder, "missing.wav")), "audio/wav"
    )

    /** Creates thirty seconds of silent PCM audio with a unique test-only ID. */
    private fun makeSong(title: String): Song {
        val file = File(fixtureFolder, "$title.wav")
        val sampleRate = 8000
        val dataBytes = sampleRate * 30 * 2
        val buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataBytes)
        buffer.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        buffer.putShort(1.toShort()).putShort(1.toShort())
        buffer.putInt(sampleRate).putInt(sampleRate * 2)
        buffer.putShort(2.toShort()).putShort(16.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes)
        file.writeBytes(buffer.array())
        return Song(UUID.randomUUID().toString(), title, "Fixture Artist", "Fixture Album",
            Uri.fromFile(file), "audio/wav")
    }
}

/** Integration tests of the real Music screen, mini-player and playlist playback. */
@RunWith(AndroidJUnit4::class)
class MusicPlayerCoverageTest : MusicTestFixture() {

    /** Empty Library disables playback and hides the mini-player. */
    @Test
    fun emptyLibraryDisablesPlayerControls() {
        launch(R.id.nav_music)
        onActivity { activity ->
            val picker = activity.findViewById<Spinner>(R.id.songPicker)
            assertEquals(0, picker.adapter.count)
            assertFalse(picker.isEnabled)
            assertFalse(activity.findViewById<Button>(R.id.playPauseButton).isEnabled)
            assertFalse(activity.findViewById<Button>(R.id.previousSongButton).isEnabled)
            assertFalse(activity.findViewById<Button>(R.id.nextSongButton).isEnabled)
            assertFalse(activity.findViewById<SeekBar>(R.id.songProgress).isEnabled)
        }
        navigate(R.id.nav_library)
        onActivity { assertEquals(View.GONE, it.findViewById<View>(R.id.miniPlayer).visibility) }
    }

    /** Previous and Next wrap correctly in the Library queue. */
    @Test
    fun previousAndNextWrapBetweenSongs() {
        saveSongs(alpha, bravo)
        launch(R.id.nav_music)
        onActivity {
            assertEquals(alpha.id, PlaybackController.state.value.currentSong?.id)
            it.findViewById<Button>(R.id.previousSongButton).performClick()
        }
        onActivity {
            assertEquals("Bravo", it.findViewById<TextView>(R.id.songTitle).text.toString())
            it.findViewById<Button>(R.id.nextSongButton).performClick()
        }
        onActivity {
            assertEquals("Alpha", it.findViewById<TextView>(R.id.songTitle).text.toString())
            assertFalse(PlaybackController.state.value.isPlaying)
        }
    }

    /** Skipping while playing continues playback and updates the Mixer selection. */
    @Test
    fun switchingSongsKeepsPlaybackAndUpdatesMixer() {
        saveSongs(alpha, bravo)
        launch(R.id.nav_music)
        onActivity {
            assertEquals(alpha.id, ViewModelProvider(it)[StemMixerViewModel::class.java]
                .currentSong.value?.id)
            it.findViewById<Button>(R.id.playPauseButton).performClick()
        }
        onActivity {
            assertTrue(PlaybackController.state.value.isPlaying)
            it.findViewById<Button>(R.id.nextSongButton).performClick()
        }
        onActivity {
            assertEquals(bravo.id, ViewModelProvider(it)[StemMixerViewModel::class.java]
                .currentSong.value?.id)
            assertEquals("Bravo", it.findViewById<TextView>(R.id.songTitle).text.toString())
            assertTrue(PlaybackController.state.value.isPlaying)
            assertEquals(it.getString(R.string.player_pause),
                it.findViewById<Button>(R.id.playPauseButton).text.toString())
            it.findViewById<Button>(R.id.playPauseButton).performClick()
        }
        onActivity {
            assertFalse(PlaybackController.state.value.isPlaying)
            assertEquals(it.getString(R.string.player_play),
                it.findViewById<Button>(R.id.playPauseButton).text.toString())
        }
    }

    /** Invalid audio disables playback and clears the Mixer selection. */
    @Test
    fun invalidAudioDisablesPlaybackAndClearsMixerSelection() {
        saveSongs(alpha, brokenSong())
        launch(R.id.nav_music)
        onActivity { it.findViewById<Spinner>(R.id.songPicker).setSelection(1) }
        onActivity {
            assertEquals("Broken", it.findViewById<TextView>(R.id.songTitle).text.toString())
            assertFalse(it.findViewById<Button>(R.id.playPauseButton).isEnabled)
            assertFalse(it.findViewById<SeekBar>(R.id.songProgress).isEnabled)
            assertNull(ViewModelProvider(it)[StemMixerViewModel::class.java].currentSong.value)
        }
    }

    /** Opening Mixer pauses Original playback and shows its empty stem controls. */
    @Test
    fun switchingToMixerPausesPlayback() {
        saveSongs(alpha)
        launch(R.id.nav_music)
        onActivity { it.findViewById<Button>(R.id.playPauseButton).performClick() }
        onActivity {
            assertTrue(PlaybackController.state.value.isPlaying)
            it.findViewById<TabLayout>(R.id.musicTabs).getTabAt(1)!!.select()
        }
        onActivity {
            assertFalse(PlaybackController.state.value.isPlaying)
            assertEquals(alpha.id, ViewModelProvider(it)[StemMixerViewModel::class.java]
                .currentSong.value?.id)
            assertEquals(View.VISIBLE, it.findViewById<TextView>(R.id.mixerEmptyMessage).visibility)
            assertFalse(it.findViewById<Button>(R.id.stemPlayButton).isEnabled)
            assertFalse(it.findViewById<SeekBar>(R.id.stemSeekBar).isEnabled)
            it.findViewById<TabLayout>(R.id.musicTabs).getTabAt(0)!!.select()
        }
        onActivity { assertFalse(PlaybackController.state.value.isPlaying) }
        navigate(R.id.nav_library)
        onActivity {
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.miniPlayer).visibility)
            assertFalse(it.findViewById<ImageButton>(R.id.miniPlayerNext).isEnabled)
        }
    }

    /** Seeking through the Original player's slider updates the controller position. */
    @Test
    fun seekingUpdatesPlaybackProgress() {
        saveSongs(alpha)
        launch(R.id.nav_music)
        onActivity { assertTrue(it.findViewById<SeekBar>(R.id.songProgress).isEnabled) }
        onView(withId(R.id.songProgress)).perform(click())
        onActivity {
            val state = PlaybackController.state.value
            assertTrue(state.positionMs > 0)
            assertTrue(state.positionMs < state.durationMs)
        }
    }

    /** Leaving Music preserves playback; mini-player controls, timer and shortcut work. */
    @Test
    fun miniPlayerControlsAndNavigation() {
        saveSongs(alpha, bravo)
        launch(R.id.nav_music)
        onActivity {
            assertEquals(View.GONE, it.findViewById<View>(R.id.miniPlayer).visibility)
            it.findViewById<Button>(R.id.playPauseButton).performClick()
        }
        navigate(R.id.nav_library)
        onActivity {
            assertTrue(PlaybackController.state.value.isPlaying)
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.miniPlayer).visibility)
            assertEquals("Alpha", it.findViewById<TextView>(R.id.miniPlayerTitle).text.toString())
        }
        // Allow the 500 ms UI timer to advance beyond the first displayed second.
        val deadline = SystemClock.elapsedRealtime() + 5000L
        var elapsed = 0
        while (elapsed < 1000 && SystemClock.elapsedRealtime() < deadline) {
            onActivity { elapsed = it.findViewById<ProgressBar>(R.id.miniPlayerProgress).progress }
            if (elapsed < 1000) SystemClock.sleep(100L)
        }
        assertTrue("Mini-player progress did not advance", elapsed >= 1000)
        onActivity {
            assertFalse(it.findViewById<TextView>(R.id.miniPlayerTime).text.toString().startsWith("0:00"))
            it.findViewById<ImageButton>(R.id.miniPlayerPlayPause).performClick()
        }
        onActivity {
            assertFalse(PlaybackController.state.value.isPlaying)
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.miniPlayer).visibility)
            assertEquals(it.getString(R.string.player_play),
                it.findViewById<ImageButton>(R.id.miniPlayerPlayPause).contentDescription.toString())
            it.findViewById<ImageButton>(R.id.miniPlayerPlayPause).performClick()
        }
        onActivity {
            assertTrue(PlaybackController.state.value.isPlaying)
            it.findViewById<ImageButton>(R.id.miniPlayerNext).performClick()
        }
        onActivity {
            assertEquals("Bravo", it.findViewById<TextView>(R.id.miniPlayerTitle).text.toString())
            assertTrue(PlaybackController.state.value.isPlaying)
            it.findViewById<View>(R.id.miniPlayerTitleArea).performClick()
            it.supportFragmentManager.executePendingTransactions()
        }
        onActivity {
            assertTrue(it.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is MusicScreen)
            assertEquals(View.GONE, it.findViewById<View>(R.id.miniPlayer).visibility)
            assertEquals(bravo.id, PlaybackController.state.value.currentSong?.id)
        }
    }

    /** Playing a playlist row and Shuffle Play use only that playlist, including after navigation. */
    @Test
    fun playlistPlaybackAndShuffle() {
        // Library order differs from playlist order; Charlie must never enter its queue.
        saveSongs(alpha, bravo, charlie, playlistSongs = listOf(bravo, alpha))
        openPlaylist()
        onActivity { assertTrue(it.findViewById<Button>(R.id.shufflePlayButton).isEnabled) }
        clickRow("Alpha")
        onActivity {
            val state = PlaybackController.state.value
            assertTrue(state.isPlaylistQueue)
            assertTrue(state.isPlaying)
            assertEquals(alpha.id, state.currentSong?.id)
            assertEquals(listOf(bravo.id, alpha.id), state.queue.map { song -> song.id })
            assertEquals(View.VISIBLE, it.findViewById<View>(R.id.miniPlayer).visibility)
            it.findViewById<ImageButton>(R.id.miniPlayerNext).performClick()
        }
        onActivity {
            assertEquals(bravo.id, PlaybackController.state.value.currentSong?.id)
            it.findViewById<Button>(R.id.shufflePlayButton).performClick()
        }
        var shuffledIds = emptyList<String>()
        onActivity {
            val state = PlaybackController.state.value
            shuffledIds = state.queue.map { song -> song.id }
            // Random order may legitimately equal the original order.
            assertEquals(2, shuffledIds.size)
            assertEquals(setOf(alpha.id, bravo.id), shuffledIds.toSet())
            assertEquals(shuffledIds.first(), state.currentSong?.id)
            assertTrue(state.isPlaying)
            it.findViewById<View>(R.id.miniPlayerTitleArea).performClick()
            it.supportFragmentManager.executePendingTransactions()
        }
        onActivity {
            assertEquals(shuffledIds, PlaybackController.state.value.queue.map { song -> song.id })
            assertTrue(PlaybackController.state.value.isPlaylistQueue)
            assertTrue(PlaybackController.state.value.isPlaying)
            it.findViewById<Button>(R.id.nextSongButton).performClick()
        }
        onActivity { assertEquals(shuffledIds[1], PlaybackController.state.value.currentSong?.id) }
    }

    /** Empty playlists cannot start shuffle playback. */
    @Test
    fun emptyPlaylistDisablesShuffle() {
        saveSongs(alpha, playlistSongs = emptyList())
        openPlaylist()
        onActivity {
            assertFalse(it.findViewById<Button>(R.id.shufflePlayButton).isEnabled)
            assertFalse(PlaybackController.state.value.isPlaying)
            assertEquals(View.GONE, it.findViewById<View>(R.id.miniPlayer).visibility)
        }
    }

    /** Opens the saved test playlist using its actual list row. */
    private fun openPlaylist() {
        launch(R.id.nav_playlist)
        clickRow("Test Playlist")
    }

    /** Taps the named row through the real UI and finishes pending navigation. */
    private fun clickRow(title: String) {
        onView(allOf(withId(R.id.rowTitle), withText(title))).perform(click())
        onActivity { it.supportFragmentManager.executePendingTransactions() }
    }
}
