package com.mike.omniplayer

import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.TaskStackBuilder
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Owns the actual [ExoPlayer] + [MediaSession] for the app's single player screen.
 *
 * Why this exists: a bare ExoPlayer living only inside PlayerActivity has no way to keep
 * playing (or showing transport controls) once the Activity goes to the background - there's
 * nothing to back a system media notification. Wrapping it in a MediaSessionService gives us,
 * for free, the standard Android "now playing" notification with play/pause/next/previous
 * (built by Media3's DefaultMediaNotificationProvider from this session), which is what "audio
 * only mode plays in a notification on top" actually requires. PlayerActivity talks to the
 * player exclusively through a MediaController bound to this session, so UI and background
 * playback both stay in sync automatically.
 */
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    lateinit var trackSelector: DefaultTrackSelector
        private set

    override fun onCreate() {
        super.onCreate()
        trackSelector = DefaultTrackSelector(this)
        val player = ExoPlayer.Builder(this)
            .setTrackSelector(trackSelector)
            // Default repeat mode is OFF: "play and end" per requirement - the user can switch
            // to ALL (sequence) or ONE (loop) from the player screen.
            .build()
        player.repeatMode = Player.REPEAT_MODE_OFF

        val sessionActivityIntent = Intent(this, PlayerActivity::class.java)
        val sessionActivityPendingIntent = TaskStackBuilder.create(this).run {
            addNextIntentWithParentStack(sessionActivityIntent)
            getPendingIntent(
                0,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivityPendingIntent!!)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /**
     * Stop the service (and its notification) once nothing is playing and the app task has
     * been swiped away, rather than lingering as an empty foreground service.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val session = mediaSession ?: return
        if (session.player.playWhenReady.not() || session.player.mediaItemCount == 0) {
            session.player.pause()
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
