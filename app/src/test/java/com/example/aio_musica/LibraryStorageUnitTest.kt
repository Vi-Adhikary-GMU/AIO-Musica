package com.example.aio_musica

import android.content.Context
import android.net.Uri
import com.example.aio_musica.library.Library
import com.example.aio_musica.library.LibraryStorage
import com.example.aio_musica.library.Playlist
import com.example.aio_musica.library.Song
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.Timestamp

// All the tests for saving and loading the library with LibraryStorage

// Uri is an Android class, so we mock it for plain JVM unit tests.
// LibraryStorage saves song.uri.toString(), so the mock returns the text we give it.
private fun makeUri(text: String): Uri {
    val uri = mockk<Uri>()
    every { uri.toString() } returns text
    return uri
}

private fun makeSong(
    id: String,
    title: String = "Title $id",
    artist: String = "Artist $id",
    album: String = "Album $id",
    mimeType: String = "audio/mpeg",
    coverPath: String? = null
) = Song(
    id = id,
    title = title,
    artist = artist,
    album = album,
    uri = makeUri("file:///songs/$id.mp3"),
    mimeType = mimeType,
    coverPath = coverPath
)

// LibraryStorage.load() calls Uri.parse()
// Uri.parse is replaced with a mock Uri that remembers the text it was given
private fun mockUriParse() {
    mockkStatic(Uri::class)
    every { Uri.parse(any()) } answers { makeUri(firstArg()) }
}

// A fake Context whose filesDir is the given temporary folder
private fun makeContext(dir: File): Context {
    val context = mockk<Context>()
    every { context.filesDir } returns dir
    return context
}

class SongStorage {
    private lateinit var dir: File
    private lateinit var storage: LibraryStorage
    private lateinit var library: Library

    // Runs before every test so each test gets its own empty temporary folder
    @Before
    fun setUp() {
        mockUriParse()
        dir = Files.createTempDirectory("library-test").toFile()
        storage = LibraryStorage(makeContext(dir))
        library = Library()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        unmockkAll()
    }

    // test1: save a library with one song and load it back, the song should exist
    @Test
    fun saveLoad_oneSong_songExists() {
        library.addSong(makeSong("1"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(1, loaded.getSongs().size)
        assertTrue(loaded.containsSong("1"))
    }

    // test2: save three songs, all three should be loaded
    @Test
    fun saveLoad_multipleSongs_allSongsLoaded() {
        library.addSong(makeSong("1"))
        library.addSong(makeSong("2"))
        library.addSong(makeSong("3"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(3, loaded.getSongs().size)
    }

    // test3: song ids should be the same after loading
    @Test
    fun saveLoad_songIds_arePreserved() {
        library.addSong(makeSong("abc"))
        library.addSong(makeSong("xyz"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(setOf("abc", "xyz"), loaded.getSongs().keys)
    }

    // test4: song title should be the same after loading
    @Test
    fun saveLoad_songTitle_isPreserved() {
        library.addSong(makeSong("1", title = "Bohemian Rhapsody"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals("Bohemian Rhapsody", loaded.getSongs()["1"]?.title)
    }

    // test5: song artist and album should be the same after loading
    @Test
    fun saveLoad_artistAndAlbum_arePreserved() {
        library.addSong(makeSong("1", artist = "Queen", album = "A Night at the Opera"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals("Queen", loaded.getSongs()["1"]?.artist)
        assertEquals("A Night at the Opera", loaded.getSongs()["1"]?.album)
    }

    // test6: song mime type should be the same after loading
    @Test
    fun saveLoad_mimeType_isPreserved() {
        library.addSong(makeSong("1", mimeType = "audio/flac"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals("audio/flac", loaded.getSongs()["1"]?.mimeType)
    }

    // test7: song uri should be the same after loading (compared as text)
    @Test
    fun saveLoad_songUri_isPreserved() {
        library.addSong(makeSong("1"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals("file:///songs/1.mp3", loaded.getSongs()["1"]?.uri.toString())
    }
}

class PlaylistStorage {
    private lateinit var dir: File
    private lateinit var storage: LibraryStorage
    private lateinit var library: Library

    @Before
    fun setUp() {
        mockUriParse()
        dir = Files.createTempDirectory("library-test").toFile()
        storage = LibraryStorage(makeContext(dir))
        library = Library()
        library.addSong(makeSong("1"))
        library.addSong(makeSong("2"))
        library.addSong(makeSong("3"))
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        unmockkAll()
    }

    // test8: save a library with one playlist and load it back, the playlist should exist
    @Test
    fun saveLoad_onePlaylist_playlistExists() {
        library.addPlaylist(Playlist("Road Trip", library))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(1, loaded.getPlaylists().size)
    }

    // test9: playlist name should be the same after loading
    @Test
    fun saveLoad_playlistName_isPreserved() {
        library.addPlaylist(Playlist("Road Trip", library))

        storage.save(library)
        val loaded = storage.load()

        assertTrue(loaded.getPlaylists().containsKey("Road Trip"))
        assertEquals("Road Trip", loaded.getPlaylists()["Road Trip"]?.getName())
    }

    // test10: ids of the songs in the playlist should be the same after loading
    @Test
    fun saveLoad_playlistSongIds_arePreserved() {
        val playlist = Playlist("Road Trip", library)
        library.addPlaylist(playlist)
        playlist.addSong(library.getSongs().getValue("1"))
        playlist.addSong(library.getSongs().getValue("2"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(listOf("1", "2"), loaded.getPlaylists().getValue("Road Trip").getSongIDs())
    }

    // test11: the time the playlist was created should be the same after loading
    @Test
    fun saveLoad_playlistDateCreated_isPreserved() {
        library.addPlaylist(Playlist("Road Trip", library, Timestamp(1_700_000_000_000L)))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(1_700_000_000_000L, loaded.getPlaylists().getValue("Road Trip").getDateCreated().time)
    }

    // test12: save three playlists, all three should be loaded
    @Test
    fun saveLoad_multiplePlaylists_allPlaylistsLoaded() {
        library.addPlaylist(Playlist("Rock", library))
        library.addPlaylist(Playlist("Jazz", library))
        library.addPlaylist(Playlist("Study", library))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(setOf("Rock", "Jazz", "Study"), loaded.getPlaylists().keys)
    }

    // test13: a playlist with several songs keeps the order the songs were added in
    @Test
    fun saveLoad_playlistWithSeveralSongs_keepsSongOrder() {
        val playlist = Playlist("Road Trip", library)
        library.addPlaylist(playlist)
        playlist.addSong(library.getSongs().getValue("3"))
        playlist.addSong(library.getSongs().getValue("1"))
        playlist.addSong(library.getSongs().getValue("2"))

        storage.save(library)
        val loaded = storage.load()

        assertEquals(listOf("3", "1", "2"), loaded.getPlaylists().getValue("Road Trip").getSongIDs())
    }
}

class EmptyLibraryStorage {
    private lateinit var dir: File
    private lateinit var storage: LibraryStorage

    @Before
    fun setUp() {
        mockUriParse()
        dir = Files.createTempDirectory("library-test").toFile()
        storage = LibraryStorage(makeContext(dir))
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        unmockkAll()
    }

    // test14: loading when library.json does not exist returns an empty library
    @Test
    fun load_noFile_returnsEmptyLibrary() {
        val loaded = storage.load()

        assertEquals(0, loaded.getSongs().size)
        assertEquals(0, loaded.getPlaylists().size)
    }

    // test15: save an empty library and load it back, no songs and no playlists
    @Test
    fun saveLoad_emptyLibrary_stillEmpty() {
        storage.save(Library())
        val loaded = storage.load()

        assertEquals(0, loaded.getSongs().size)
        assertEquals(0, loaded.getPlaylists().size)
    }
}

class StorageFile {
    private lateinit var dir: File
    private lateinit var storage: LibraryStorage
    private lateinit var library: Library

    @Before
    fun setUp() {
        mockUriParse()
        dir = Files.createTempDirectory("library-test").toFile()
        storage = LibraryStorage(makeContext(dir))
        library = Library()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        unmockkAll()
    }

    // test16: saving creates library.json in the files directory
    @Test
    fun save_createsLibraryJsonFile() {
        assertFalse(File(dir, "library.json").exists())

        storage.save(library)

        assertTrue(File(dir, "library.json").exists())
    }

    // test17: save, change the library, save again, load should give the changed library
    @Test
    fun save_afterModifyingLibrary_loadReturnsUpdatedLibrary() {
        val song1 = makeSong("1")
        library.addSong(song1)
        storage.save(library)

        library.addSong(makeSong("2"))
        library.removeSong(song1)
        library.addPlaylist(Playlist("New Playlist", library))
        storage.save(library)
        val loaded = storage.load()

        assertEquals(setOf("2"), loaded.getSongs().keys)
        assertTrue(loaded.getPlaylists().containsKey("New Playlist"))
    }
}

class CoverPathStorage {
    private lateinit var dir: File
    private lateinit var storage: LibraryStorage
    private lateinit var library: Library

    @Before
    fun setUp() {
        mockUriParse()
        dir = Files.createTempDirectory("library-test").toFile()
        storage = LibraryStorage(makeContext(dir))
        library = Library()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        unmockkAll()
    }
    private fun writeLibraryJson(text: String) = File(dir, "library.json").writeText(text)

    // test18: a song's cover path is the same after loading
    @Test
    fun saveLoad_coverPath_isPreserved() {
        library.addSong(makeSong("1", coverPath = "/data/covers/1.img"))
        storage.save(library)
        val loaded = storage.load()
        assertEquals("/data/covers/1.img", loaded.getSongs()["1"]?.coverPath)
    }

    // test19: a song without a cover still has no cover after loading
    @Test
    fun saveLoad_songWithoutCover_hasNoCover() {
        library.addSong(makeSong("1"))

        storage.save(library)
        val loaded = storage.load()

        assertNull(loaded.getSongs()["1"]?.coverPath)
    }

    // test20: a song without a cover does not get a coverPath entry in library.json
    @Test
    fun save_songWithoutCover_doesNotWriteACoverPathEntry() {
        library.addSong(makeSong("1"))
        storage.save(library)
        val song = JSONObject(File(dir, "library.json").readText())
            .getJSONArray("songs").getJSONObject(0)
        assertFalse(song.has("coverPath"))
    }

    // test21: a library.json from before covers existed still loads, with no cover
    @Test
    fun load_fileWithoutCoverPath_loadsSongsWithNoCover() {
        writeLibraryJson(
            """{"songs":[{"id":"old","title":"Old","artist":"A","album":"B",""" +
                    """"uri":"file:///songs/old.mp3","mimeType":"audio/mpeg"}],"playlists":[]}"""
        )
        val song = storage.load().getSongs().getValue("old")
        assertEquals("Old", song.title)
        assertNull(song.coverPath)
    }

    // test22: an empty coverPath text counts as no cover
    @Test
    fun load_emptyCoverPath_isTreatedAsNoCover() {
        writeLibraryJson(
            """{"songs":[{"id":"1","title":"T","artist":"A","album":"B",""" +
                    """"uri":"file:///songs/1.mp3","mimeType":"audio/mpeg","coverPath":""}],"playlists":[]}"""
        )
        assertNull(storage.load().getSongs().getValue("1").coverPath)
    }

    // test23: covers of several songs do not get mixed up
    @Test
    fun saveLoad_eachSongKeepsItsOwnCover() {
        library.addSong(makeSong("1", coverPath = "/covers/1.img"))
        library.addSong(makeSong("2"))
        library.addSong(makeSong("3", coverPath = "/covers/3.img"))
        storage.save(library)
        val loaded = storage.load()
        assertEquals("/covers/1.img", loaded.getSongs().getValue("1").coverPath)
        assertNull(loaded.getSongs().getValue("2").coverPath)
        assertEquals("/covers/3.img", loaded.getSongs().getValue("3").coverPath)
    }
}

class LibraryFileEdgeCases {
    private lateinit var dir: File
    private lateinit var storage: LibraryStorage
    private lateinit var library: Library

    @Before
    fun setUp() {
        mockUriParse()
        dir = Files.createTempDirectory("library-test").toFile()
        storage = LibraryStorage(makeContext(dir))
        library = Library()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        unmockkAll()
    }

    private fun writeLibraryJson(text: String) = File(dir, "library.json").writeText(text)

    // test24: saving leaves no temporary file behind
    @Test
    fun save_leavesNoTemporaryFileBehind() {
        library.addSong(makeSong("1"))
        storage.save(library)
        assertFalse(File(dir, "library.json.tmp").exists())
    }

    // test25: saving twice replaces the old file with the new contents
    @Test
    fun save_twice_theSecondSaveReplacesTheFirst() {
        library.addSong(makeSong("1"))
        storage.save(library)
        library.addSong(makeSong("2"))
        storage.save(library)
        assertEquals(setOf("1", "2"), storage.load().getSongs().keys)
        assertFalse(File(dir, "library.json.tmp").exists())
    }

    // test26: if the first rename fails, the old file is deleted and the rename is tried again.
    // An empty folder named library.json blocks the first rename but can be deleted.
    @Test
    fun save_whenAnEmptyFolderBlocksTheFile_removesItAndStillSaves() {
        File(dir, "library.json").mkdirs()
        library.addSong(makeSong("1"))
        storage.save(library)
        assertTrue(File(dir, "library.json").isFile)
        assertEquals(setOf("1"), storage.load().getSongs().keys)
        assertFalse(File(dir, "library.json.tmp").exists())
    }

    // test27: if the file can never be replaced, save throws and cleans up the temporary file.
    // A folder with something inside cannot be renamed over or deleted.
    @Test
    fun save_whenTheFileCannotBeReplaced_throwsAndRemovesTheTemporaryFile() {
        val blocker = File(dir, "library.json")
        blocker.mkdirs()
        File(blocker, "keep.txt").writeText("keep")
        library.addSong(makeSong("1"))
        assertThrows(java.io.IOException::class.java) {
            storage.save(library)
        }
        assertFalse(File(dir, "library.json.tmp").exists())
        assertTrue(File(blocker, "keep.txt").exists())
    }

    // test28: a playlist that lists a song that is not in the library keeps only the real songs
    @Test
    fun load_playlistWithAMissingSong_skipsThatSong() {
        writeLibraryJson(
            """{"songs":[{"id":"1","title":"T","artist":"A","album":"B",""" +
                    """"uri":"file:///songs/1.mp3","mimeType":"audio/mpeg"}],""" +
                    """"playlists":[{"name":"Mix","date":1000,"songIDs":["ghost","1"]}]}"""
        )
        val playlist = storage.load().getPlaylists().getValue("Mix")
        assertEquals(listOf("1"), playlist.getSongIDs())
    }

    // test29: a file that is not valid JSON throws JSONException
    @Test
    fun load_corruptFile_throwsJSONException() {
        writeLibraryJson("this is not json")
        assertThrows(JSONException::class.java) { storage.load() }
    }

    // test30: a song that is missing a required field throws JSONException
    @Test
    fun load_songMissingARequiredField_throwsJSONException() {
        writeLibraryJson("""{"songs":[{"id":"1"}],"playlists":[]}""")
        assertThrows(JSONException::class.java) { storage.load() }
    }

    // test31: a file without a songs list throws JSONException
    @Test
    fun load_fileWithoutASongsList_throwsJSONException() {
        writeLibraryJson("""{"playlists":[]}""")
        assertThrows(JSONException::class.java) { storage.load() }
    }
}