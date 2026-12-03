package com.example.aio_musica

import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.aio_musica.ui.FileScreen
import com.example.aio_musica.ui.LibraryScreen
import com.example.aio_musica.ui.MusicScreen
import com.example.aio_musica.ui.PlaylistScreen
import com.google.android.material.tabs.TabLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Integration tests for the real activity's navigation and startup branding.
 * Playback tests use the same isolated fixture in MusicPlayerCoverageTest.
 */
@RunWith(AndroidJUnit4::class)
class MusicNavigationTest : MusicTestFixture() {

    /** Original and Mixer display only their respective content when selected. */
    @Test
    fun switchingMusicTabsUpdatesVisibility() {
        launch(R.id.nav_music)
        onActivity { activity ->
            assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is MusicScreen)
            val original = activity.findViewById<View>(R.id.originalContent)
            val mixer = activity.findViewById<View>(R.id.mixerContainer)
            val tabs = activity.findViewById<TabLayout>(R.id.musicTabs)
            assertEquals(View.VISIBLE, original.visibility)
            assertEquals(View.GONE, mixer.visibility)
            tabs.getTabAt(1)!!.select()
            assertEquals(View.GONE, original.visibility)
            assertEquals(View.VISIBLE, mixer.visibility)
            tabs.getTabAt(0)!!.select()
            assertEquals(View.VISIBLE, original.visibility)
            assertEquals(View.GONE, mixer.visibility)
        }
    }

    /** Each bottom navigation item opens its corresponding fragment. */
    @Test
    fun bottomNavigationOpensCorrectScreens() {
        launch()
        onActivity { assertTrue(it.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is FileScreen) }
        navigate(R.id.nav_music)
        onActivity { assertTrue(it.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is MusicScreen) }
        navigate(R.id.nav_playlist)
        onActivity { assertTrue(it.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is PlaylistScreen) }
        navigate(R.id.nav_library)
        onActivity { assertTrue(it.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is LibraryScreen) }
        navigate(R.id.nav_file)
        onActivity { assertTrue(it.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is FileScreen) }
    }

    /** Recreating the activity does not replay the startup branding animation. */
    @Test
    fun activityRecreationSkipsBranding() {
        launch()
        scenario!!.recreate()
        onActivity { assertEquals(View.GONE, it.findViewById<View>(R.id.brandingOverlay).visibility) }
    }
}