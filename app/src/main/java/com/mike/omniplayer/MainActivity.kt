package com.mike.omniplayer

import android.app.AlertDialog
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.mike.omniplayer.download.YouTubeDownloadHelper
import com.mike.omniplayer.download.YouTubeExtractor
import com.mike.omniplayer.download.model.MediaInfo
import com.mike.omniplayer.model.VideoItem
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var recyclerVideos: RecyclerView
    private lateinit var emptyState: android.widget.LinearLayout
    private lateinit var emptyStateText: android.widget.TextView
    private lateinit var btnGrantPermission: android.widget.Button

    private val requiredPermission =
        if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_VIDEO
        else android.Manifest.permission.READ_EXTERNAL_STORAGE

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) loadVideos() else showNoPermissionState()
    }

    // Only needed on API <=28: DownloadManager's setDestinationInExternalPublicDir requires
    // this pre-scoped-storage; API 29+ needs no runtime permission for it at all.
    private var pendingDownloadUrl: String? = null
    private val writePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val url = pendingDownloadUrl
        pendingDownloadUrl = null
        if (granted && url != null) fetchAndShowQualityPicker(url)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        recyclerVideos = findViewById(R.id.recyclerVideos)
        emptyState = findViewById(R.id.emptyState)
        emptyStateText = findViewById(R.id.emptyStateText)
        btnGrantPermission = findViewById(R.id.btnGrantPermission)
        recyclerVideos.layoutManager = GridLayoutManager(this, 3)

        btnGrantPermission.setOnClickListener {
            permissionLauncher.launch(requiredPermission)
        }

        findViewById<FloatingActionButton>(R.id.fabDownload).setOnClickListener {
            showUrlInputDialog()
        }

        checkPermissionAndLoad()
    }

    override fun onResume() {
        super.onResume()
        // Re-check in case the user granted permission from app settings
        if (ContextCompat.checkSelfPermission(this, requiredPermission) == PackageManager.PERMISSION_GRANTED) {
            if (recyclerVideos.visibility != android.view.View.VISIBLE) loadVideos()
        }
    }

    private fun checkPermissionAndLoad() {
        if (ContextCompat.checkSelfPermission(this, requiredPermission) == PackageManager.PERMISSION_GRANTED) {
            loadVideos()
        } else {
            permissionLauncher.launch(requiredPermission)
        }
    }

    private fun showNoPermissionState() {
        recyclerVideos.visibility = android.view.View.GONE
        emptyState.visibility = android.view.View.VISIBLE
        emptyStateText.text = getString(R.string.grant_permission)
        btnGrantPermission.visibility = android.view.View.VISIBLE
    }

    private fun loadVideos() {
        val videos = queryLocalVideos()
        if (videos.isEmpty()) {
            recyclerVideos.visibility = android.view.View.GONE
            emptyState.visibility = android.view.View.VISIBLE
            emptyStateText.text = getString(R.string.no_videos_found)
            btnGrantPermission.visibility = android.view.View.GONE
        } else {
            emptyState.visibility = android.view.View.GONE
            recyclerVideos.visibility = android.view.View.VISIBLE
            recyclerVideos.adapter = VideoListAdapter(videos) { item ->
                val startIndex = videos.indexOf(item).coerceAtLeast(0)
                PlayerActivity.startPlaylist(this, videos, startIndex)
            }
        }
    }

    private fun queryLocalVideos(): List<VideoItem> {
        val videos = mutableListOf<VideoItem>()
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE
        )
        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri: Uri = ContentUris.withAppendedId(collection, id)
                videos.add(
                    VideoItem(
                        id = id,
                        uri = uri,
                        title = cursor.getString(nameCol) ?: "Untitled",
                        durationMs = cursor.getLong(durationCol),
                        sizeBytes = cursor.getLong(sizeCol)
                    )
                )
            }
        }
        return videos
    }

    // ---------- YouTube download flow ----------

    private fun showUrlInputDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_youtube_url, null)
        val editUrl = dialogView.findViewById<android.widget.EditText>(R.id.editYoutubeUrl)
        val btnPaste = dialogView.findViewById<android.widget.Button>(R.id.btnPaste)

        btnPaste.setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).text?.toString()
                if (!text.isNullOrBlank()) {
                    editUrl.setText(text)
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.download_from_youtube)
            .setView(dialogView)
            .setPositiveButton("Fetch") { _, _ ->
                val url = editUrl.text.toString().trim()
                if (!YouTubeExtractor.looksLikeYouTubeUrl(url)) {
                    android.widget.Toast.makeText(this, R.string.not_a_youtube_link, android.widget.Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                requestWritePermissionThenFetch(url)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun requestWritePermissionThenFetch(url: String) {
        val needsLegacyWritePermission = Build.VERSION.SDK_INT <= 28
        if (!needsLegacyWritePermission ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            fetchAndShowQualityPicker(url)
        } else {
            pendingDownloadUrl = url
            writePermissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun fetchAndShowQualityPicker(url: String) {
        val progressDialog = AlertDialog.Builder(this)
            .setMessage(R.string.fetching_video_info)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val result = runCatching { YouTubeExtractor.extract(url) }
            progressDialog.dismiss()
            result.onSuccess { info -> showQualityPickerDialog(info) }
                .onFailure { error ->
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        getString(R.string.extraction_failed, error.message ?: "unknown error"),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
        }
    }

    private fun showQualityPickerDialog(info: MediaInfo) {
        val labels = info.streams.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_quality)
            .setItems(labels) { _, which ->
                val stream = info.streams[which]
                if (stream.audioUrlToMux != null && stream.audioFileExtensionToMux != null) {
                    // No single stream has both picture and sound (very common for Shorts) -
                    // download video+audio separately and combine them into one real file.
                    downloadAndMuxWithFeedback(info.title, stream)
                } else {
                    YouTubeDownloadHelper.enqueueDownload(this, info.title, stream)
                    android.widget.Toast.makeText(this, R.string.download_started, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun downloadAndMuxWithFeedback(title: String, stream: com.mike.omniplayer.download.model.StreamOption) {
        val progressDialog = AlertDialog.Builder(this)
            .setMessage(R.string.downloading_and_merging)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val result = runCatching {
                com.mike.omniplayer.download.StreamMuxer.downloadAndMux(
                    context = this@MainActivity,
                    title = title,
                    videoUrl = stream.url,
                    videoExt = stream.fileExtension ?: "mp4",
                    audioUrl = stream.audioUrlToMux!!,
                    audioExt = stream.audioFileExtensionToMux ?: "m4a"
                )
            }
            progressDialog.dismiss()
            result.onSuccess {
                android.widget.Toast.makeText(this@MainActivity, R.string.download_started, android.widget.Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                android.widget.Toast.makeText(
                    this@MainActivity,
                    getString(R.string.extraction_failed, error.message ?: "unknown error"),
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
