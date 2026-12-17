package com.mike.omniplayer.download

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import com.mike.omniplayer.download.model.StreamOption

/**
 * Handles the actual file transfer once a [StreamOption] has been picked. Uses Android's
 * built-in DownloadManager rather than a hand-rolled OkHttp download: it shows its own progress
 * notification, survives the app being killed, retries on transient network drops, and (per
 * the system's own contract) writes into the public Downloads folder without needing any
 * runtime permission on Android 10+.
 */
object YouTubeDownloadHelper {

    fun enqueueDownload(context: Context, title: String, stream: StreamOption): Long {
        val extension = guessExtension(stream)
        val fileName = sanitizeFileName(title) + extension

        val request = DownloadManager.Request(Uri.parse(stream.url))
            .setTitle(title)
            .setDescription(stream.label)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
            // YouTube's CDN links are sensitive to a matching User-Agent between the
            // extraction request and the actual download - reuse the same one.
            .addRequestHeader("User-Agent", NewPipeDownloader.USER_AGENT)

        val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return downloadManager.enqueue(request)
    }

    /**
     * Uses the real container NewPipeExtractor reported for this specific stream. This matters
     * a lot for YouTube Shorts: they very often only offer webm/3gp video (no progressive mp4
     * at all), so hardcoding ".mp4" here silently produced a file with the wrong extension/
     * container - it would download but fail to play (or "download" but not actually be mp4).
     * Only fall back to a guess if NewPipe genuinely didn't tell us a format.
     */
    private fun guessExtension(stream: StreamOption): String {
        stream.fileExtension?.takeIf { it.isNotBlank() }?.let { return ".$it" }
        return if (stream.hasVideo) ".mp4" else ".m4a"
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifBlank { "youtube_video" }.take(100)
    }
}
