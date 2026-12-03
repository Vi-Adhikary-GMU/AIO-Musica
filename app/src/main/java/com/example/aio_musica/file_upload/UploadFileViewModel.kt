package com.example.aio_musica.file_upload

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import com.example.aio_musica.library.Library
import com.example.aio_musica.library.LibraryStorage
import com.example.aio_musica.library.Metadata

/**
 * Details the user typed (and the cover they picked) on the File screen.
 * Blank text means "use what the file's own tags say".
 * @param title Song title, or blank to use the tag / file name.
 * @param artist Artist name, or blank to use the tag.
 * @param album Album name, or blank to use the tag (a single has no album).
 * @param coverUri Song cover image the user picked, or null for none.
 */
data class SongDetails(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val coverUri: Uri? = null
)

/**
 * ViewModel for importing a file into the app.
 * Links to the actual progress bar. Watches the progress from FileRepository.kt
 * @param repository The FileRepository class that handles copying the file.
 * @param library The library containing songs and playlists
 * @param libraryStorage Handles saving the library to storage
 * @param ioDispatcher Used for reading the song's metadata and writing library.json off the main thread
 * @param coversDir Folder in app storage where song covers are saved (null = covers are not saved)
 * @param openCover Opens the picked cover image for reading (null = covers are not saved)
 */
class UploadFileViewModel (
    private val repository: FileRepository,
    private val library: Library,
    private val libraryStorage: LibraryStorage,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val coversDir: File? = null,
    private val openCover: ((Uri) -> InputStream?)? = null
) : ViewModel() {

    private val _state = MutableStateFlow(UploadSate())

    /**
     * State of the upload. Collect this from the UI.
     * (This is a StateFlow rather than Compose state because MainActivity uses XML Views.)
     */
    val state: StateFlow<UploadSate> = _state.asStateFlow()

    /**
     * Job for the upload.
     */
    private var uploadJob: Job? = null

    /**
     * Copies the chosen file into app storage.
     * Failures are reported through [UploadSate.errorMessage] rather than thrown:
     * - [CancellationException]: the upload was cancelled.
     * - [FileNotFoundException]: the file could not be found/opened.
     * - [IOException]: reading or writing failed (e.g. device storage is full).
     * @param content The URI of the file to import.
     * @param details Title, artist, album and cover the user typed. Anything left blank
     * falls back to the file's own tags.
     */
    fun uploadFile(content: Uri, details: SongDetails = SongDetails()) {
        if (_state.value.isUploading) return // Ignore picks while an upload is already running.

        uploadJob = repository
            .uploadFile(content)
            /**
             * Starts the upload.
             */
            .onStart {
                _state.update {
                    it.copy(
                        isUploading = true,
                        isUploadComplete = false,
                        progress = 0f,
                        errorMessage = null,
                        importedFile = null
                    )
                }
            }
            /**
             * Updates the progress of the upload.
             * Casts progress update to float and divides by total bytes to get a percentage.
             * The final update also carries the saved file.
             */
            .onEach { progressUpdate ->
                _state.update {
                    it.copy(
                        progress = if (progressUpdate.totalBytes > 0) {
                            progressUpdate.bytesSent.toFloat() / progressUpdate.totalBytes.toFloat()
                        } else {
                            it.progress
                        },
                        importedFile = progressUpdate.result ?: it.importedFile
                    )
                }
            }
            /**
             * Ends the upload.
             * If the upload is successful, the state is updated to reflect that,
             * and it adds the imported audio file to the library as a song.
             * If the upload is canceled, the state is updated to reflect that.
             * If the upload fails, the catch block below updates the state.
             */
            .onCompletion { cause ->
                if(cause == null) {
                    val importedFile =  _state.value.importedFile
                    if (importedFile != null) {
                        // Reading tags, saving the cover and writing library.json are blocking file operations.
                        withContext(ioDispatcher) {
                            val metadata = Metadata(
                                uri = Uri.fromFile(importedFile.file),
                                fallbackTitle = importedFile.displayName.substringBeforeLast('.'),
                                mimeType = importedFile.mimeType.ifBlank { "audio/mpeg" }
                            )
                            val found = metadata.generateSong()
                            // What the user typed wins; blank fields keep the file's own tags.
                            val song = found.copy(
                                title = details.title.trim().ifEmpty { found.title },
                                artist = details.artist.trim().ifEmpty { found.artist },
                                album = details.album.trim().ifEmpty { found.album },
                                coverPath = saveCover(details.coverUri, found.id)
                            )
                            library.addSong(song)
                            libraryStorage.save(library)
                        }
                    }
                    _state.update {
                        it.copy(
                            isUploading = false,
                            isUploadComplete = true,
                        )
                    }
                } else if(cause is CancellationException) {
                    _state.update {
                        it.copy(
                            isUploading = false,
                            errorMessage = "Upload cancelled",
                            isUploadComplete = false,
                            progress = 0f
                        )
                    }
                }
            }
            .catch { cause ->
                val message = when(cause) {
                    is FileNotFoundException -> "File not found"
                    is IOException -> "Couldn't copy file. Is your storage full?"
                    else -> "Something went wrong"
                }
                _state.update {
                    it.copy(
                        isUploading = false,
                        errorMessage = message
                    )
                }
            }
            .launchIn(viewModelScope)
    }

    /**
     * Cancels the upload
     */
    fun cancelUpload() {
        uploadJob?.cancel()
    }

    /**
     * Copies the picked song cover image into app storage so it still works if the original is deleted.
     * A problem with the cover never fails the import: the song just has no cover.
     * @param coverUri The image the user picked, or null.
     * @param songId The id of the song the cover belongs to (used as the file name).
     * @return The saved file's path, or null if there is no cover or it could not be saved.
     */
    private fun saveCover(coverUri: Uri?, songId: String): String? {
        val dir = coversDir ?: return null
        val open = openCover ?: return null
        if (coverUri == null) return null

        val target = File(dir, "$songId.img")
        return try {
            dir.mkdirs()
            val input = open(coverUri) ?: return null
            input.use { source -> target.outputStream().use { source.copyTo(it) } }
            target.absolutePath
        } catch (e: IOException) {
            target.delete()
            null
        } catch (e: SecurityException) {
            target.delete()
            null
        }
    }
}

data class UploadSate(
    val isUploading: Boolean = false,
    val isUploadComplete: Boolean = false,
    val progress: Float = 0f,
    val errorMessage: String? = null,
    /** The saved file once the upload completes. Use this to create a Song in the library. */
    val importedFile: ImportedFile? = null
)