package com.mike.omniplayer.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * Combines a separately-downloaded video-only stream and audio-only stream into a single
 * normal, playable file. This exists because YouTube Shorts (and plenty of regular videos)
 * frequently have NO progressive "audio+video together" stream at all - only a silent video
 * track and a separate audio track. Saving the video-only stream by itself, which is what the
 * app used to do, produces a file that "downloads" but has no sound and confuses stock
 * gallery/video-player apps that expect a normal file - i.e. exactly the "not downloaded
 * correctly, can't be played" symptom.
 */
object StreamMuxer {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun downloadAndMux(
        context: Context,
        title: String,
        videoUrl: String,
        videoExt: String,
        audioUrl: String,
        audioExt: String
    ): Uri = withContext(Dispatchers.IO) {
        val cacheDir = context.cacheDir
        val tempVideo = File.createTempFile("dl_video_", ".$videoExt", cacheDir)
        val tempAudio = File.createTempFile("dl_audio_", ".$audioExt", cacheDir)
        val tempOutput = File.createTempFile("dl_muxed_", ".$videoExt", cacheDir)

        try {
            downloadTo(videoUrl, tempVideo)
            downloadTo(audioUrl, tempAudio)
            mux(tempVideo, tempAudio, tempOutput, videoExt)
            saveToDownloads(context, title, tempOutput, videoExt)
        } finally {
            tempVideo.delete()
            tempAudio.delete()
            tempOutput.delete()
        }
    }

    private fun downloadTo(url: String, dest: File) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", NewPipeDownloader.USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw java.io.IOException("Download failed (${response.code}) for $url")
            }
            val body = response.body ?: throw java.io.IOException("Empty response body for $url")
            dest.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
    }

    /**
     * The muxer's container format has to match the video codec (mp4 for H.264/H.265,
     * webm for VP8/VP9) - the audio stream was already chosen upstream (see
     * YouTubeExtractor.bestMatchingAudio) to be codec-compatible with that same container.
     */
    private fun mux(videoFile: File, audioFile: File, outputFile: File, videoExt: String) {
        val outputFormat = if (videoExt.equals("webm", ignoreCase = true)) {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        } else {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }

        val videoExtractor = MediaExtractor().apply { setDataSource(videoFile.path) }
        val audioExtractor = MediaExtractor().apply { setDataSource(audioFile.path) }
        val muxer = MediaMuxer(outputFile.path, outputFormat)

        try {
            val videoTrack = findTrack(videoExtractor, "video/") ?: throw IllegalStateException("No video track found")
            val audioTrack = findTrack(audioExtractor, "audio/") ?: throw IllegalStateException("No audio track found")
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)

            // Re-base timestamps to start at 0. This is critical for YouTube DASH streams (like
            // Shorts), where tracks often have a large initial offset. Without this, the
            // muxer produces a file that's technically valid but unplayable in many apps
            // because it seems to have a massive gap at the start.
            val videoStart = videoExtractor.sampleTime
            val audioStart = audioExtractor.sampleTime
            val offset = minOf(
                if (videoStart >= 0) videoStart else Long.MAX_VALUE,
                if (audioStart >= 0) audioStart else Long.MAX_VALUE
            ).let { if (it == Long.MAX_VALUE) 0L else it }

            val muxerVideoTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val muxerAudioTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))

            // Copy orientation/rotation metadata to the container level. Some players only
            // look at the track-level rotation (which addTrack copies), but others require
            // it at the container level to display vertical videos (like Shorts) correctly.
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }

            muxer.start()

            copySamples(videoExtractor, muxer, muxerVideoTrack, offset)
            copySamples(audioExtractor, muxer, muxerAudioTrack, offset)

            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun copySamples(extractor: MediaExtractor, muxer: MediaMuxer, muxerTrackIndex: Int, offset: Long) {
        val bufferInfo = android.media.MediaCodec.BufferInfo()
        val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
        while (true) {
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break
            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = extractor.sampleTime - offset
            bufferInfo.flags = extractor.sampleFlags
            muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
            extractor.advance()
        }
    }

    private fun saveToDownloads(context: Context, title: String, source: File, ext: String): Uri {
        val fileName = sanitizeFileName(title) + ".$ext"
        val mimeType = if (ext.equals("webm", ignoreCase = true)) "video/webm" else "video/mp4"

        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw java.io.IOException("Couldn't create a Downloads entry")
            resolver.openOutputStream(itemUri)?.use { out -> source.inputStream().use { it.copyTo(out) } }
                ?: throw java.io.IOException("Couldn't open output stream for $itemUri")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(itemUri, values, null, null)
            return itemUri
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val destFile = File(downloadsDir, fileName)
            source.inputStream().use { input -> destFile.outputStream().use { output -> input.copyTo(output) } }
            return Uri.fromFile(destFile)
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifBlank { "youtube_video" }.take(100)
    }
}
