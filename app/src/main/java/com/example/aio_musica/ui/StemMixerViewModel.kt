package com.example.aio_musica.ui

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import androidx.lifecycle.viewModelScope
import com.example.aio_musica.mvsep.MvsepRepository
import com.example.aio_musica.mvsep.MvsepDownloader
import com.example.aio_musica.library.Song
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.ContentResolver
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Job


data class StemState(
    val id: String,
    val name: String,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val audioFile: File? = null
)

class StemMixerViewModel(
    /**
     * Downloader for saving separated audio files. Passed in so unit tests can replace it.
     */
    private val downloader: MvsepDownloader = MvsepDownloader(),
    /**
     * Dispatcher used for file copying. Unit tests pass a test dispatcher.
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    /**
     * Repository for MVSEP API operations.
     */
    private var mvsepRepository: MvsepRepository? = null

    /**
     * The audio player for the stems. It lives here instead of in the Mixer screen, because
     * this ViewModel survives tab switches. That way the song keeps its place when the user
     * leaves the Mixer and comes back.
     */
    val stemPlayer = StemPlayer()

    /**
     * Active separation coroutine.
     */
    private var separationJob: Job? = null

    /**
     * The id of the song the running separation belongs to (null when nothing is running).
     */
    private var separatingSongId: String? = null

    /**
     * The id of the song whose stems are in [stems] right now (null when there are none).
     */
    private var stemsSongId: String? = null
    /**
     * Current mixer tracks.
     */
    private val _stems = MutableStateFlow<List<StemState>>(emptyList())
    val stems: StateFlow<List<StemState>> = _stems.asStateFlow()

    /**
     * The song currently selected in the Original tab (set by MusicScreen).
     */
    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _currentSong.asStateFlow()

    /**
     * The stem the user asked to export while the "Save as" screen is open.
     */
    var pendingExportId: String? = null

    /**
     * Display order of stems: Vocals, Instrumental, the rest, Other last.
     */
    private val savedAudioExtensions = setOf("mp3")

    private val stemOrder = listOf("vocal", "instrum", "guitar", "piano", "bass", "drum", "other")

    /**
     * Indicates whether separation or downloading is in progress.
     */
    private val _isProcessing = MutableStateFlow(false)

    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    /**
     * Current processing status message.
     */
    private val _status = MutableStateFlow("")

    val status: StateFlow<String> = _status.asStateFlow()

    /**
     * Current error message, if any.
     */
    private val _error = MutableStateFlow<String?>(null)

    val error: StateFlow<String?> = _error.asStateFlow()

    /**
     * Remembers which song the Mixer can separate.
     *
     * If a separation is running for a different song (the user picked another song in the
     * Original tab), that separation is cancelled, because its result would belong to the
     * song they left.
     */
    fun setCurrentSong(song: Song?) {
        if (separationJob?.isActive == true && song?.id != separatingSongId) {
            cancelSeparation()
        }
        _currentSong.value = song
    }

    /**
     * Shows the stems for [song]. Separated stems stay saved in the song's folder, so picking
     * a song that was separated before brings its stems back without separating it again.
     *
     * Does nothing while a separation is running, and keeps the current stems (and any
     * volume or mute changes) when they already belong to [song].
     *
     * @param song The song now selected in the Original tab, or null for none.
     * @param songStemsDir The folder where this song's stems were saved, or null for none.
     */
    fun showStemsFor(song: Song?, songStemsDir: File?) {
        if (separationJob?.isActive == true) return
        val id = song?.id
        if (id != null && id == stemsSongId) return

        stemsSongId = id
        val saved = if (songStemsDir != null) readSavedStems(songStemsDir) else emptyList()
        _stems.value = saved
        _status.value = if (saved.isEmpty()) "" else "Loaded saved stems"
    }

    /**
     * Turns the audio files in a song's stem folder back into mixer tracks.
     * Unfinished downloads (.part files) and other files are ignored.
     */
    private fun readSavedStems(dir: File): List<StemState> {
        val files = dir.listFiles { file ->
            file.isFile && file.extension.lowercase() in savedAudioExtensions
        }.orEmpty()
        return files.map { file ->
            val name = file.nameWithoutExtension
            StemState(
                id = UUID.randomUUID().toString(),
                name = name,
                muted = isInstrumental(name),
                audioFile = file
            )
        }.sortedBy { orderOf(it.name) }
    }

    /**
     * Stops the running separation, if there is one. The status changes to
     * "Separation cancelled" and the Mixer is ready for another song.
     */
    fun cancelSeparation() {
        separationJob?.cancel()
    }

    /**
     * Configure MVSEP repository.
     */
    fun configure(repository: MvsepRepository) {
        mvsepRepository = repository
        _error.value = null
    }

    /**
     * Separates an audio file using MVSEP and downloads
     * the resulting audio stems.
     * After downloading, each stem is converted into a
     * [StemState] for use by the mixer interface.
     *
     * @param file Original audio file to separate.
     * @param destinationDir Directory where separated stems
     * will be stored.
     */
    fun separateSong(
        file: File,
        destinationDir: File
    ) {
        if (separationJob?.isActive == true) {
            return
        }
        val repository = mvsepRepository
        if (repository == null) {
            _error.value = "MVSEP repository is not configured."
            return
        }
        if (!file.exists() || !file.isFile) {
            _error.value = "Selected audio file does not exist."
            return
        }
        if (destinationDir.exists() && !destinationDir.isDirectory) {
            _error.value = "Destination path is not a directory."
            return
        }
        separatingSongId = _currentSong.value?.id
        separationJob = viewModelScope.launch {
            _isProcessing.value = true
            _error.value = null
            _status.value = "Uploading song..."
            _stems.value = emptyList()
            stemsSongId = null
            try {
                // Submit audio separation request.
                val result = repository.separateSong(file)
                _status.value = "Downloading separated tracks..."
                // This run replaces the saved stems of the song, so old files don't pile up.
                destinationDir.listFiles()?.forEach { it.delete() }
                // Download the generated audio stems.
                val downloaded = downloader.downloadStems(
                    stems = result,
                    destinationDir = destinationDir
                )
                // Convert downloaded files into mixer tracks.
                _stems.value = downloaded.map { stem ->
                    StemState(
                        id = UUID.randomUUID().toString(),
                        name = stem.name,
                        // Instrumental already contains the other instruments, so it starts muted.
                        muted = isInstrumental(stem.name),
                        audioFile = stem.file
                    )
                }.sortedBy { orderOf(it.name) }
                stemsSongId = separatingSongId
                _status.value = "Separation complete!"
            } catch (e: CancellationException) {
                _status.value = "Separation cancelled"
                throw e
            } catch (e: Exception) {
                _error.value = e.message
                    ?: "An error occurred during audio separation."
                _status.value = "Separation failed"
            } finally {
                _isProcessing.value = false
                separationJob = null
                separatingSongId = null
            }
        }
    }

    /**
     * Updates the playback volume of a specific stem.
     * Volume is restricted to the range 0.0 to 1.0.
     *
     * @param id Unique identifier of the stem.
     * @param volume Requested volume level.
     */
    fun setVolume(id: String, volume: Float) {
        updateStem(id) {
            it.copy(
                volume = volume.coerceIn(0f, 1f)
            )
        }
    }

    /**
     * Toggles the mute state of a specific stem.
     *
     * @param id Unique identifier of the stem.
     */
    fun toggleMute(id: String) {
        _stems.update { list ->
            val target = list.firstOrNull { it.id == id } ?: return@update list
            val unmuting = target.muted
            list.map { stem ->
                when {
                    stem.id == id -> stem.copy(muted = !stem.muted)
                    // Unmuting Instrumental mutes bass, drums, piano, guitar and other.
                    unmuting && isInstrumental(target.name) && isBackingStem(stem.name) ->
                        stem.copy(muted = true)
                    // Muting Instrumental brings the individual stems back.
                    !unmuting && isInstrumental(target.name) && isBackingStem(stem.name) ->
                        stem.copy(muted = false)
                    // Unmuting one of those mutes Instrumental, so nothing plays twice.
                    unmuting && isBackingStem(target.name) && isInstrumental(stem.name) ->
                        stem.copy(muted = true)
                    else -> stem
                }
            }
        }
    }

    private fun isInstrumental(name: String) = "instrum" in name.lowercase()

    /** Position of a stem in the display order. Unknown names go last. */
    private fun orderOf(name: String): Int {
        val n = name.lowercase()
        for ((index, key) in stemOrder.withIndex()) {
            if (key in n) return index
        }
        return stemOrder.size
    }

    /** The stems that are already inside Instrumental (everything except vocals). */
    private fun isBackingStem(name: String): Boolean {
        val n = name.lowercase()
        return listOf("bass", "drum", "piano", "guitar", "other").any { it in n }
    }

    /**
     * Retrieves the local audio file associated with a stem.
     *
     * @param id Unique identifier of the stem.
     * @return Audio file if found, otherwise null.
     */
    fun getStemFile(id: String): File? {
        return _stems.value
            .firstOrNull { it.id == id }
            ?.audioFile
    }

    /**
     * Copies a stem's audio file to a location the user picked in the
     * system "Save as" screen.
     *
     * @param id Unique identifier of the stem.
     * @param destination Document Uri chosen by the user.
     * @param resolver Used to open the destination for writing.
     */
    fun exportStem(id: String, destination: Uri, resolver: ContentResolver) {
        val file = getStemFile(id)
        if (file == null || !file.exists()) {
            _error.value = "Stem audio file not found."
            return
        }
        viewModelScope.launch {
            _status.value = "Exporting ${file.name}..."
            try {
                withContext(ioDispatcher) {
                    val output = resolver.openOutputStream(destination)
                        ?: throw IOException("Could not open the chosen location.")
                    output.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    }
                }
                _status.value = "Saved ${file.name}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = "Couldn't export: ${e.message}"
                _status.value = "Export failed"
            }
        }
    }

    /**
     * Frees the audio players when the app closes the ViewModel for good.
     */
    override fun onCleared() {
        stemPlayer.release()
        super.onCleared()
    }

    /**
     * Clears the current error message.
     */
    fun clearError() {
        _error.value = null
    }

    /**
     * Updates a stem using its unique identifier.
     *
     * @param id Unique identifier of the stem.
     * @param change Function producing the updated stem state.
     */
    private fun updateStem(id: String, change: (StemState) -> StemState) {
        _stems.update { list -> list.map { stem -> if (stem.id == id) {change(stem)} else {stem}}}
    }
}