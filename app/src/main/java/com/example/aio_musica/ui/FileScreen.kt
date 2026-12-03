package com.example.aio_musica.ui

import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.aio_musica.R
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.example.aio_musica.file_upload.FileReader
import com.example.aio_musica.file_upload.FileRepository
import com.example.aio_musica.file_upload.SongDetails
import com.example.aio_musica.file_upload.UploadFileViewModel
import com.example.aio_musica.file_upload.UploadSate
import com.example.aio_musica.library.LibraryStorage
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class FileScreen : Fragment() {

    /**
     * Saves and loads the library data from storage when it's first accessed.
     */
    private val libraryStorage by lazy {
        LibraryStorage(requireContext().applicationContext)
    }

    /**
     * The previously saved library that loads when it's first accessed.
     */
    private val library by lazy {
        libraryStorage.load()
    }

    /**
     * The ViewModel needs a FileRepository, so it's created through a factory.
     * Picked files are copied into `filesDir/songs`, covers into `filesDir/covers`.
     */
    private val viewModel: UploadFileViewModel by viewModels {
        viewModelFactory {
            initializer {
                val appContext = requireContext().applicationContext
                UploadFileViewModel(
                    FileRepository(
                        fileReader = FileReader(appContext, Dispatchers.IO),
                        storageDir = File(appContext.filesDir, "songs"),
                        ioDispatcher = Dispatchers.IO
                    ),
                    library = library,
                    libraryStorage = libraryStorage,
                    coversDir = File(appContext.filesDir, "covers"),
                    openCover = { uri -> appContext.contentResolver.openInputStream(uri) }
                )
            }
        }
    }

    /** The song cover the user picked for the next song, or null. */
    private var coverUri: Uri? = null

    /** Remembers whether the last state was "complete" so the form is cleared only once per import. */
    private var lastComplete = false

    /**
     * Opens the system file picker (audio files only) and hands the chosen file, together with
     * what the user typed, to the ViewModel. The result is null if the user backed out.
     */
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.uploadFile(
                uri,
                SongDetails(
                    title = titleInput.text.toString(),
                    artist = artistInput.text.toString(),
                    album = albumInput.text.toString(),
                    coverUri = coverUri
                )
            )
        }
    }

    /** Opens the system image picker for the song cover. */
    private val pickCover = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            coverUri = uri
            coverPreview.setImageURI(uri)
        }
    }

    private lateinit var selectFileButton: MaterialButton
    private lateinit var cancelButton: MaterialButton
    private lateinit var progressIndicator: LinearProgressIndicator
    private lateinit var statusText: TextView
    private lateinit var titleInput: EditText
    private lateinit var artistInput: EditText
    private lateinit var albumInput: EditText
    private lateinit var chooseCoverButton: MaterialButton
    private lateinit var coverPreview: ImageView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(
            R.layout.file_screen,
            container,
            false
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        selectFileButton = view.findViewById(R.id.selectFileButton)
        cancelButton = view.findViewById(R.id.cancelButton)
        progressIndicator = view.findViewById(R.id.uploadProgress)
        statusText = view.findViewById(R.id.statusText)
        titleInput = view.findViewById(R.id.titleInput)
        artistInput = view.findViewById(R.id.artistInput)
        albumInput = view.findViewById(R.id.albumInput)
        chooseCoverButton = view.findViewById(R.id.chooseCoverButton)
        coverPreview = view.findViewById(R.id.coverPreview)

        // Come back to the same cover preview after the view is rebuilt (for example, rotation).
        coverUri?.let { coverPreview.setImageURI(it) }

        selectFileButton.setOnClickListener {
            pickFile.launch(arrayOf("audio/*"))
        }

        chooseCoverButton.setOnClickListener {
            pickCover.launch("image/*")
        }

        cancelButton.setOnClickListener {
            viewModel.cancelUpload()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect {
                    render(it)
                }
            }
        }
    }

    private fun render(state: UploadSate) {
        selectFileButton.isEnabled = !state.isUploading
        chooseCoverButton.isEnabled = !state.isUploading
        cancelButton.isVisible = state.isUploading

        val percent = (state.progress * 100).toInt().coerceIn(0, 100)
        progressIndicator.isInvisible = !state.isUploading
        progressIndicator.setProgressCompat(percent, true)

        // Empty the form once per successful import, so it is ready for the next song.
        // A failed or cancelled upload keeps what the user typed.
        if (state.isUploadComplete && !lastComplete) {
            clearForm()
        }
        lastComplete = state.isUploadComplete

        statusText.text = when {
            state.errorMessage != null -> state.errorMessage
            state.isUploading -> getString(R.string.status_uploading, percent)
            state.isUploadComplete -> getString(
                R.string.status_complete,
                state.importedFile?.displayName ?: ""
            )
            else -> getString(R.string.status_idle)
        }
    }

    private fun clearForm() {
        titleInput.text.clear()
        artistInput.text.clear()
        albumInput.text.clear()
        coverUri = null
        coverPreview.setImageResource(android.R.drawable.ic_menu_gallery)
    }
}