package com.mike.omniplayer

import android.content.Context
import android.media.AudioManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Handles all YouTube-style touch gestures on top of the video surface:
 *
 *  - Double tap left/right half -> seek -10s / +10s
 *  - Long press (anywhere)      -> 2x playback speed while held
 *  - Vertical swipe, left half  -> screen brightness
 *  - Vertical swipe, right half -> media volume
 *  - Horizontal swipe           -> scrub the timeline (seek preview, commits on release)
 *  - Single tap                 -> toggle the player controller visibility
 *
 * This is attached directly to the PlayerView via setOnTouchListener. Because PlayerView
 * is a ViewGroup, its own children (play/pause button, seek bar, etc.) always get first
 * chance at a touch - this listener only ever sees touches that land on the bare video
 * surface, so built-in controls keep working normally alongside the custom gestures.
 */
class PlayerGestureController(
    private val context: Context,
    private val activity: android.app.Activity,
    private val getPlayer: () -> Player?,
    private val callbacks: Callbacks
) : View.OnTouchListener {

    interface Callbacks {
        fun onSingleTap()
        fun onSeekBy(deltaSeconds: Int, isForward: Boolean)
        fun onSpeedBoost(active: Boolean)
        fun onBrightnessChanged(percent: Int)
        fun onVolumeChanged(percent: Int)
        fun onScrubStart()
        fun onScrub(newPositionMs: Long, durationMs: Long)
        fun onScrubEnd(commitPositionMs: Long)
        fun onIndicatorsShouldHide()
        fun onZoomChanged(zoomPercent: Int)
    }

    private enum class DragMode { NONE, BRIGHTNESS, VOLUME, SCRUB }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    private var dragMode = DragMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var startVolume = 0
    private var startBrightness = 0f
    private var scrubBasePositionMs = 0L
    private var speedBoostActive = false
    private var normalSpeed = 1.0f
    private var isPinching = false
    private var currentZoom = 1.0f

    // Distance (px) the finger must travel before we commit to a drag direction.
    private val dragSlop = 24f
    // Full screen-width horizontal swipe == this many ms of scrub range.
    private val scrubRangeMs = 60_000L
    private val minZoom = 1.0f
    private val maxZoom = 3.0f

    private val scaleGestureDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            currentZoom = (currentZoom * detector.scaleFactor).coerceIn(minZoom, maxZoom)
            // Scale only the video surface itself so the controller/top bar overlay stays
            // crisp and correctly positioned - PlayerView clips its children to its own
            // bounds, so this naturally gives a cropped "zoom" look at the edges.
            (activity.findViewById<View>(R.id.playerView) as? PlayerView)?.videoSurfaceView?.let { surface ->
                surface.scaleX = currentZoom
                surface.scaleY = currentZoom
            }
            callbacks.onZoomChanged((currentZoom * 100).toInt())
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {

        override fun onDown(e: MotionEvent): Boolean = true

        override fun onLongPress(e: MotionEvent) {
            val player = getPlayer() ?: return
            if (dragMode != DragMode.NONE) return // don't speed-boost mid-drag
            normalSpeed = player.playbackParameters.speed
            player.playbackParameters = PlaybackParameters(2.0f)
            speedBoostActive = true
            callbacks.onSpeedBoost(true)
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (speedBoostActive) return false // ignore drags while speed-boosting
            val start = e1 ?: return false

            if (dragMode == DragMode.NONE) {
                // Decide drag direction once, based on the larger initial delta.
                val totalDx = e2.x - downX
                val totalDy = e2.y - downY
                if (abs(totalDx) < dragSlop && abs(totalDy) < dragSlop) return true

                dragMode = if (abs(totalDx) > abs(totalDy)) {
                    scrubBasePositionMs = getPlayer()?.currentPosition ?: 0L
                    callbacks.onScrubStart()
                    DragMode.SCRUB
                } else if (start.x < activity.window.decorView.width / 2f) {
                    startBrightness = currentBrightness()
                    DragMode.BRIGHTNESS
                } else {
                    startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    DragMode.VOLUME
                }
            }

            when (dragMode) {
                DragMode.BRIGHTNESS -> {
                    val screenHeight = activity.window.decorView.height.toFloat()
                    val totalDy = downY - e2.y // up = positive = brighter
                    val delta = totalDy / screenHeight
                    val newBrightness = (startBrightness + delta).coerceIn(0.01f, 1.0f)
                    setBrightness(newBrightness)
                    callbacks.onBrightnessChanged((newBrightness * 100).toInt())
                }
                DragMode.VOLUME -> {
                    val screenHeight = activity.window.decorView.height.toFloat()
                    val totalDy = downY - e2.y
                    val deltaSteps = (totalDy / screenHeight) * maxVolume * 2.2f
                    val newVolume = (startVolume + deltaSteps.toInt()).coerceIn(0, maxVolume)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVolume, 0)
                    val percent = (newVolume * 100) / maxVolume
                    callbacks.onVolumeChanged(percent)
                }
                DragMode.SCRUB -> {
                    val player = getPlayer() ?: return true
                    val duration = player.duration.takeIf { it > 0 } ?: return true
                    val screenWidth = activity.window.decorView.width.toFloat()
                    val totalDx = e2.x - downX
                    val deltaMs = (totalDx / screenWidth) * scrubRangeMs
                    val newPos = (scrubBasePositionMs + deltaMs.toLong()).coerceIn(0, duration)
                    callbacks.onScrub(newPos, duration)
                }
                DragMode.NONE -> {}
            }
            return true
        }
    })

    init {
        gestureDetector.setOnDoubleTapListener(object : GestureDetector.OnDoubleTapListener {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                callbacks.onSingleTap()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val width = activity.window.decorView.width
                val isRightHalf = e.x > width / 2f
                val player = getPlayer() ?: return true
                val newPos = if (isRightHalf) {
                    (player.currentPosition + 10_000).coerceAtMost(player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
                } else {
                    (player.currentPosition - 10_000).coerceAtLeast(0)
                }
                player.seekTo(newPos)
                callbacks.onSeekBy(10, isForward = isRightHalf)
                return true
            }

            override fun onDoubleTapEvent(e: MotionEvent): Boolean = true
        })
    }

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        scaleGestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragMode = DragMode.NONE
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    isPinching = true
                    dragMode = DragMode.NONE
                    callbacks.onIndicatorsShouldHide()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Last finger about to lift keeps pointerCount at 2 during this callback;
                // once it drops to 1 remaining finger, pinching is effectively over.
                if (event.pointerCount - 1 <= 1) isPinching = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isPinching = false
                if (speedBoostActive) {
                    getPlayer()?.playbackParameters = PlaybackParameters(normalSpeed)
                    speedBoostActive = false
                    callbacks.onSpeedBoost(false)
                }
                if (dragMode == DragMode.SCRUB) {
                    val player = getPlayer()
                    val duration = player?.duration?.takeIf { it > 0 } ?: 0L
                    val screenWidth = activity.window.decorView.width.toFloat()
                    val totalDx = event.x - downX
                    val deltaMs = (totalDx / screenWidth) * scrubRangeMs
                    val finalPos = (scrubBasePositionMs + deltaMs.toLong()).coerceIn(0, duration)
                    player?.seekTo(finalPos)
                    callbacks.onScrubEnd(finalPos)
                } else if (dragMode == DragMode.BRIGHTNESS || dragMode == DragMode.VOLUME) {
                    callbacks.onIndicatorsShouldHide()
                }
                dragMode = DragMode.NONE
            }
        }

        if (!isPinching) gestureDetector.onTouchEvent(event)
        return true
    }

    private fun currentBrightness(): Float {
        val lp = activity.window.attributes
        return if (lp.screenBrightness in 0f..1f) lp.screenBrightness else 0.5f
    }

    private fun setBrightness(value: Float) {
        val lp = activity.window.attributes
        lp.screenBrightness = value
        activity.window.attributes = lp
    }
}
