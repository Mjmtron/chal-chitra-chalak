package com.mike.omniplayer

import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.google.common.util.concurrent.MoreExecutors
import com.mike.omniplayer.model.VideoItem
import java.util.concurrent.TimeUnit

class PlayerActivity : AppCompatActivity(), PlayerGestureController.Callbacks {

    companion object {
        private const val EXTRA_VIDEO_URI = "extra_video_uri"
        private const val EXTRA_VIDEO_TITLE = "extra_video_title"
        private const val EXTRA_PLAYLIST_URIS = "extra_playlist_uris"
        private const val EXTRA_PLAYLIST_TITLES = "extra_playlist_titles"
        private const val EXTRA_START_INDEX = "extra_start_index"

        private const val ACTION_PLAY_PAUSE = "com.mike.omniplayer.ACTION_PLAY_PAUSE"
        private const val ACTION_NEXT = "com.mike.omniplayer.ACTION_NEXT"
        private const val ACTION_AUDIO_ONLY = "com.mike.omniplayer.ACTION_AUDIO_ONLY"
        private const val PIP_REQUEST_PLAY_PAUSE = 1
        private const val PIP_REQUEST_NEXT = 2
        private const val PIP_REQUEST_AUDIO_ONLY = 3

        /** Opens a single video with no playlist context (e.g. from tests or a one-off link). */
        fun start(context: Context, uri: Uri, title: String? = null) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_VIDEO_URI, uri)
                putExtra(EXTRA_VIDEO_TITLE, title)
            }
            context.startActivity(intent)
        }

        /** Opens a video from a list, with Next able to advance through the rest of the list. */
        fun startPlaylist(context: Context, items: List<VideoItem>, startIndex: Int) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                putParcelableArrayListExtra(EXTRA_PLAYLIST_URIS, ArrayList(items.map { it.uri }))
                putStringArrayListExtra(EXTRA_PLAYLIST_TITLES, ArrayList(items.map { it.title }))
                putExtra(EXTRA_START_INDEX, startIndex)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var playerView: PlayerView
    private lateinit var topBar: LinearLayout
    private lateinit var videoTitle: TextView
    private lateinit var seekIndicator: TextView
    private lateinit var verticalIndicator: LinearLayout
    private lateinit var verticalIndicatorIcon: ImageView
    private lateinit var verticalIndicatorText: TextView
    private lateinit var speedBadge: TextView
    private lateinit var scrubIndicator: TextView
    private lateinit var zoomIndicator: TextView

    // The player lives in PlaybackService (a MediaSessionService) so audio-only playback keeps
    // going - with a real system notification and transport controls - even when this Activity
    // isn't in the foreground. This Activity only ever talks to it through a MediaController,
    // which implements the same Player interface an ExoPlayer instance would.
    private var exoPlayer: Player? = null
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private val hideHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var controllerVisible = true

    private var playlist: List<Pair<Uri, String>> = emptyList()
    private var currentIndex: Int = 0

    private val repeatModes = listOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE)

    private val fitModes = listOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    )
    private var fitModeIndex = 0

    private var pipReceiverRegistered = false
    private var audioOnlyModeActive = false

    // Android 13+ requires this at RUNTIME (declaring it in the manifest alone isn't enough)
    // before a foreground service is allowed to post a notification. Without it, the
    // audio-only-mode notification (from PlaybackService) can fail to show, and depending on
    // OS version can destabilize the foreground service entirely - worth asking for up front
    // rather than only discovering it the first time audio-only mode is used.
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* no-op either way - audio-only mode still works, just without a visible notification */ }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PLAY_PAUSE -> togglePlayPause()
                ACTION_NEXT -> playNext()
                ACTION_AUDIO_ONLY -> toggleAudioOnlyMode()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        window.decorView.systemUiVisibility = fullscreenFlags()

        bindViews()
        setupTopBarButtons()
        registerPipReceiver()
        ensureNotificationPermission()
        connectToPlaybackService()
    }

    private fun connectToPlaybackService() {
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                val controller = future.get()
                exoPlayer = controller
                setupPlayer(controller)
                // Intent may have arrived before the controller was ready.
                loadFromIntent(intent)
            },
            MoreExecutors.directExecutor()
        )
    }

    private fun registerPipReceiver() {
        if (pipReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_PLAY_PAUSE)
            addAction(ACTION_NEXT)
            addAction(ACTION_AUDIO_ONLY)
        }
        ContextCompat.registerReceiver(this, pipActionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        pipReceiverRegistered = true
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        topBar = findViewById(R.id.topBar)
        videoTitle = findViewById(R.id.videoTitle)
        seekIndicator = findViewById(R.id.seekIndicator)
        verticalIndicator = findViewById(R.id.verticalIndicator)
        verticalIndicatorIcon = findViewById(R.id.verticalIndicatorIcon)
        verticalIndicatorText = findViewById(R.id.verticalIndicatorText)
        speedBadge = findViewById(R.id.speedBadge)
        scrubIndicator = findViewById(R.id.scrubIndicator)
        zoomIndicator = findViewById(R.id.zoomIndicator)
    }

    private fun setupPlayer(player: MediaController) {
        playerView.player = player
        playerView.useController = true
        playerView.keepScreenOn = true

        // Keep our custom top bar's visibility synced with the built-in controller.
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                topBar.visibility = visibility
                controllerVisible = visibility == View.VISIBLE
            }
        )

        // Gesture layer sits on the raw video surface; PlayerView's own children
        // (buttons, seek bar) still get first shot at any touch inside their bounds.
        val gestureController = PlayerGestureController(
            context = this,
            activity = this,
            getPlayer = { exoPlayer },
            callbacks = this
        )
        playerView.setOnTouchListener(gestureController)

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePipParams()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    // Stay right here on the player screen when playback finishes - just
                    // surface the controls again (they auto-hide during playback) instead of
                    // leaving a bare video surface, or worse, letting anything navigate away.
                    playerView.showController()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // The controller (not us) is now the source of truth for which item is
                // playing - it advances automatically via seekToNext/seekToPrevious, the
                // built-in control view's prev/next buttons, and repeat mode. Keep our
                // title/index in sync rather than driving playback ourselves.
                val idx = player.currentMediaItemIndex
                if (idx in playlist.indices) {
                    currentIndex = idx
                    videoTitle.text = playlist[idx].second
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                android.widget.Toast.makeText(
                    this@PlayerActivity,
                    "Playback error: ${error.errorCodeName}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        })

        updateRepeatModeIcon()
    }

    private fun setupTopBarButtons() {
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnSubtitles).setOnClickListener { showSubtitleTrackDialog() }
        findViewById<ImageButton>(R.id.btnAudioTrack).setOnClickListener { showAudioTrackDialog() }
        findViewById<ImageButton>(R.id.btnPrevious).setOnClickListener { playPrevious() }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener { playNext() }
        findViewById<ImageButton>(R.id.btnRepeatMode).setOnClickListener { cycleRepeatMode() }
        findViewById<ImageButton>(R.id.btnAspectRatio).setOnClickListener { cycleFitMode() }
        findViewById<ImageButton>(R.id.btnRotate).setOnClickListener { toggleOrientation() }
    }

    private fun cycleFitMode() {
        fitModeIndex = (fitModeIndex + 1) % fitModes.size
        playerView.resizeMode = fitModes[fitModeIndex]
        val label = when (fitModes[fitModeIndex]) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> "Fit"
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Crop / Zoom"
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch to fill"
            else -> "Fit"
        }
        android.widget.Toast.makeText(this, label, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun toggleOrientation() {
        // SCREEN_ORIENTATION_LANDSCAPE pins the device to exactly one landscape direction
        // (normal), so flipping the device 180° in landscape did nothing - the screen never
        // followed. SENSOR_LANDSCAPE keeps us landscape-only (never flips to portrait) but lets
        // the sensor rotate freely between the normal and reverse landscape orientations.
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (exoPlayer != null) loadFromIntent(intent)
    }

    private fun loadFromIntent(intent: Intent) {
        val playlistUris = IntentCompat.getParcelableArrayListExtra(intent, EXTRA_PLAYLIST_URIS, Uri::class.java)
        val playlistTitles = intent.getStringArrayListExtra(EXTRA_PLAYLIST_TITLES)

        if (!playlistUris.isNullOrEmpty()) {
            playlist = playlistUris.mapIndexed { i, uri -> uri to (playlistTitles?.getOrNull(i) ?: "") }
            currentIndex = intent.getIntExtra(EXTRA_START_INDEX, 0).coerceIn(0, playlist.size - 1)
            loadPlaylistIntoPlayer()
            return
        }

        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> IntentCompat.getParcelableExtra(intent, EXTRA_VIDEO_URI, Uri::class.java)
        }

        if (uri == null) {
            // No video info in THIS intent - e.g. the user reopened the app (tapped the
            // notification, or the launcher icon) while audio-only playback was already
            // running in PlaybackService. That used to be treated as "nothing to play" and
            // the Activity closed itself immediately, which both hid the still-playing video
            // and looked like the whole app had crashed/closed. If the service already has a
            // playlist loaded, just resync the UI to it instead of bailing out.
            val player = exoPlayer
            if (player != null && player.mediaItemCount > 0) {
                val idx = player.currentMediaItemIndex
                if (idx in playlist.indices) {
                    currentIndex = idx
                    videoTitle.text = playlist[idx].second
                } else if (playlist.isNotEmpty()) {
                    currentIndex = idx.coerceIn(0, playlist.size - 1)
                }
                updateRepeatModeIcon()
                return
            }
            android.widget.Toast.makeText(this, "No video to play", android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val title = intent.getStringExtra(EXTRA_VIDEO_TITLE)
            ?: uri.lastPathSegment
            ?: ""

        // Single item, no real playlist - Next/Previous will just report there's nothing
        // else, and the built-in controller's prev/next buttons will be disabled.
        playlist = listOf(uri to title)
        currentIndex = 0
        loadPlaylistIntoPlayer()
    }

    /**
     * Loads the WHOLE playlist into the player's own media item list (rather than swapping a
     * single MediaItem in and out per track). This is what makes Previous/Next actually work:
     * ExoPlayer's built-in "has next/previous" state - which both our own buttons and the
     * default control view's prev/next/skip buttons rely on - is derived from how many media
     * items are actually loaded. With only ever one item present, there was never anything to
     * advance to or back from.
     */
    private fun loadPlaylistIntoPlayer() {
        val player = exoPlayer ?: return
        val mediaItems = playlist.map { (uri, _) -> MediaItem.fromUri(uri) }
        videoTitle.text = playlist.getOrNull(currentIndex)?.second.orEmpty()
        player.setMediaItems(mediaItems, currentIndex, 0L)
        player.prepare()
        player.playWhenReady = true
    }

    private fun playNext() {
        val player = exoPlayer ?: return
        if (!player.hasNextMediaItem()) {
            android.widget.Toast.makeText(this, "No more videos", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        player.seekToNextMediaItem()
        updatePipParams()
    }

    private fun playPrevious() {
        val player = exoPlayer ?: return
        if (!player.hasPreviousMediaItem()) {
            android.widget.Toast.makeText(this, "This is the first video", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        player.seekToPreviousMediaItem()
        updatePipParams()
    }

    private fun cycleRepeatMode() {
        val player = exoPlayer ?: return
        val currentPos = repeatModes.indexOf(player.repeatMode).takeIf { it >= 0 } ?: 0
        val nextMode = repeatModes[(currentPos + 1) % repeatModes.size]
        player.repeatMode = nextMode
        updateRepeatModeIcon()
    }

    private fun updateRepeatModeIcon() {
        val player = exoPlayer ?: return
        val btn = findViewById<ImageButton>(R.id.btnRepeatMode)
        when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> {
                btn.setImageResource(R.drawable.ic_repeat_all)
                btn.contentDescription = getString(R.string.repeat_all)
            }
            Player.REPEAT_MODE_ONE -> {
                btn.setImageResource(R.drawable.ic_repeat_one)
                btn.contentDescription = getString(R.string.repeat_one)
            }
            else -> {
                // Default: play through once and stop, per the app's intended default behavior.
                btn.setImageResource(R.drawable.ic_repeat_off)
                btn.contentDescription = getString(R.string.repeat_off)
            }
        }
    }

    private fun togglePlayPause() {
        val player = exoPlayer ?: return
        if (player.isPlaying) player.pause() else player.play()
        updatePipParams()
    }

    private fun toggleAudioOnlyMode() {
        val player = exoPlayer ?: return
        audioOnlyModeActive = !audioOnlyModeActive
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, audioOnlyModeActive)
            .build()
        if (audioOnlyModeActive && Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode) {
            // Audio-only mode plays via the system media notification instead - a PiP window
            // with no video track would just be an empty black rectangle. Backing out of PiP
            // hands control to the notification's play/pause/next/previous actions.
            try {
                moveTaskToBack(false)
            } catch (_: Exception) {
                // Best-effort; the notification (backed by PlaybackService's MediaSession)
                // still fully controls playback either way.
            }
        }
        updatePipParams()
    }

    // ---------- Subtitle / audio track selection ----------

    private fun showSubtitleTrackDialog() {
        val player = exoPlayer ?: return
        val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }

        val labels = mutableListOf(getString(R.string.off))
        val entries = mutableListOf<Pair<androidx.media3.common.TrackGroup, Int>?>(null)

        textGroups.forEach { group ->
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                labels.add(format.label ?: format.language ?: "Track ${entries.size}")
                entries.add(group.mediaTrackGroup to i)
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.select_subtitle_track)
            .setItems(labels.toTypedArray()) { _, which ->
                val selection = entries[which]
                val paramsBuilder = player.trackSelectionParameters.buildUpon()
                if (selection == null) {
                    paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                } else {
                    paramsBuilder
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(selection.first, selection.second))
                }
                player.trackSelectionParameters = paramsBuilder.build()
            }
            .show()
    }

    private fun showAudioTrackDialog() {
        val player = exoPlayer ?: return
        val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }

        val labels = mutableListOf<String>()
        val entries = mutableListOf<Pair<androidx.media3.common.TrackGroup, Int>>()

        audioGroups.forEach { group ->
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                labels.add(format.label ?: format.language ?: "Track ${entries.size + 1}")
                entries.add(group.mediaTrackGroup to i)
            }
        }

        if (labels.isEmpty()) {
            android.widget.Toast.makeText(this, "Only one audio track available", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.select_audio_track)
            .setItems(labels.toTypedArray()) { _, which ->
                val selection = entries[which]
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(selection.first, selection.second))
                    .build()
            }
            .show()
    }

    // ---------- PlayerGestureController.Callbacks ----------

    override fun onSingleTap() {
        if (controllerVisible) playerView.hideController() else playerView.showController()
    }

    override fun onSeekBy(deltaSeconds: Int, isForward: Boolean) {
        seekIndicator.text = if (isForward) "» +${deltaSeconds}s" else "«  -${deltaSeconds}s"
        flashView(seekIndicator)
    }

    override fun onSpeedBoost(active: Boolean) {
        speedBadge.visibility = if (active) View.VISIBLE else View.GONE
    }

    override fun onBrightnessChanged(percent: Int) {
        verticalIndicatorIcon.setImageResource(R.drawable.ic_brightness)
        verticalIndicatorText.text = "$percent%"
        verticalIndicator.visibility = View.VISIBLE
    }

    override fun onVolumeChanged(percent: Int) {
        verticalIndicatorIcon.setImageResource(R.drawable.ic_volume)
        verticalIndicatorText.text = "$percent%"
        verticalIndicator.visibility = View.VISIBLE
    }

    override fun onScrubStart() {
        playerView.showController()
        scrubIndicator.visibility = View.VISIBLE
    }

    override fun onScrub(newPositionMs: Long, durationMs: Long) {
        scrubIndicator.text = "${formatTime(newPositionMs)} / ${formatTime(durationMs)}"
    }

    override fun onScrubEnd(commitPositionMs: Long) {
        scrubIndicator.visibility = View.GONE
    }

    override fun onIndicatorsShouldHide() {
        verticalIndicator.visibility = View.GONE
    }

    private val hideZoomRunnable = Runnable { zoomIndicator.visibility = View.GONE }

    override fun onZoomChanged(zoomPercent: Int) {
        zoomIndicator.text = "Zoom $zoomPercent%"
        zoomIndicator.visibility = View.VISIBLE
        hideHandler.removeCallbacks(hideZoomRunnable)
        hideHandler.postDelayed(hideZoomRunnable, 900)
    }

    private fun flashView(view: View) {
        view.visibility = View.VISIBLE
        view.animate().cancel()
        view.alpha = 1f
        hideHandler.removeCallbacksAndMessages(view)
        view.animate().alpha(0f).setStartDelay(500).setDuration(250).withEndAction {
            view.visibility = View.GONE
            view.alpha = 1f
        }.start()
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val h = TimeUnit.SECONDS.toHours(totalSeconds)
        val m = TimeUnit.SECONDS.toMinutes(totalSeconds) % 60
        val s = totalSeconds % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    @Suppress("DEPRECATION")
    private fun fullscreenFlags(): Int {
        return View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    override fun onResume() {
        super.onResume()
        // Audio-only mode is a background feature (system notification, PiP off) - if the
        // user comes back to the actual player screen, they clearly want to see video again,
        // so switch it back on automatically rather than leaving them looking at a video
        // screen with no picture.
        if (audioOnlyModeActive) {
            toggleAudioOnlyMode()
        }
    }

    override fun onPause() {
        super.onPause()
        // Audio-only mode is meant to keep playing in the background via the system media
        // notification - don't pause just because the Activity itself went to the background.
        if (audioOnlyModeActive) return
        if (Build.VERSION.SDK_INT < 26 || !isInPictureInPictureMode) {
            exoPlayer?.pause()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Home pressed (or similar) while a video is actually playing -> drop into PiP
        // instead of just pausing in the background. Audio-only mode skips PiP entirely -
        // there's no picture to show, and playback + controls continue via the system media
        // notification (PlaybackService's MediaSession) instead.
        if (!audioOnlyModeActive && Build.VERSION.SDK_INT >= 26 && exoPlayer?.isPlaying == true) {
            try {
                enterPictureInPictureMode(buildPipParams())
            } catch (_: IllegalStateException) {
                // Device/launcher doesn't actually support PiP despite the API level - ignore,
                // falls back to a normal pause via onPause().
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // The tiny PiP window has no room for our own chrome - Android draws its own
        // audio-only/play-pause/next row using the RemoteActions below. Tapping the PiP
        // window itself is handled by the system and expands back to this full-screen Activity.
        topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        playerView.useController = !isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            verticalIndicator.visibility = View.GONE
            seekIndicator.visibility = View.GONE
            scrubIndicator.visibility = View.GONE
            zoomIndicator.visibility = View.GONE
            speedBadge.visibility = View.GONE
        }
    }

    private fun buildPipParams(): PictureInPictureParams {
        val isPlaying = exoPlayer?.isPlaying == true
        val builder = PictureInPictureParams.Builder()

        if (Build.VERSION.SDK_INT >= 26) {
            val playPauseAction = RemoteAction(
                Icon.createWithResource(this, if (isPlaying) R.drawable.ic_pip_pause else R.drawable.ic_pip_play),
                getString(if (isPlaying) R.string.pip_pause else R.string.pip_play),
                getString(if (isPlaying) R.string.pip_pause else R.string.pip_play),
                pendingIntentFor(ACTION_PLAY_PAUSE, PIP_REQUEST_PLAY_PAUSE)
            )
            val nextAction = RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_next),
                getString(R.string.pip_next),
                getString(R.string.pip_next),
                pendingIntentFor(ACTION_NEXT, PIP_REQUEST_NEXT)
            )
            val audioOnlyAction = RemoteAction(
                Icon.createWithResource(this, if (audioOnlyModeActive) R.drawable.ic_pip_video else R.drawable.ic_pip_audio_only),
                getString(if (audioOnlyModeActive) R.string.pip_switch_to_video else R.string.pip_audio_only),
                getString(if (audioOnlyModeActive) R.string.pip_switch_to_video else R.string.pip_audio_only),
                pendingIntentFor(ACTION_AUDIO_ONLY, PIP_REQUEST_AUDIO_ONLY)
            )
            builder.setActions(listOf(audioOnlyAction, playPauseAction, nextAction))

            val videoSize = exoPlayer?.videoSize
            if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
                // PiP aspect ratio must stay within [1:2.39, 2.39:1] - clamp defensively.
                val ratio = (videoSize.width.toFloat() / videoSize.height.toFloat()).coerceIn(0.42f, 2.39f)
                builder.setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
            }
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode) {
            setPictureInPictureParams(buildPipParams())
        }
    }

    private fun pendingIntentFor(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(action).setPackage(packageName)
        return PendingIntent.getBroadcast(this, requestCode, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (pipReceiverRegistered) {
            unregisterReceiver(pipActionReceiver)
            pipReceiverRegistered = false
        }
        // Release only the MediaController - the actual player lives in PlaybackService and
        // must keep running so audio-only playback can continue in the background.
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        exoPlayer = null
    }
}
