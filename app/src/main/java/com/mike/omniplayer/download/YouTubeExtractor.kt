package com.mike.omniplayer.download

import com.mike.omniplayer.download.model.MediaInfo
import com.mike.omniplayer.download.model.StreamOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.StreamInfo

/**
 * YouTube regularly changes how it defends against exactly this kind of extraction. NewPipe
 * Extractor is the actively-maintained open-source library that tracks those changes;
 * hand-writing cipher-breaking logic here would be obsolete within weeks.
 *
 * Practical consequence: during periods when YouTube is ahead in that cat-and-mouse game,
 * [MediaInfo.streams] may only contain lower resolutions (sometimes just 360p) until the
 * library catches up, or extraction may fail outright. That's expected, not a bug in this code -
 * check for a newer NewPipeExtractor release if it happens (see README).
 *
 * Note: this reaches YouTube directly rather than through its official API, which is outside
 * YouTube's Terms of Service - the same territory NewPipe and yt-dlp operate in.
 */
object YouTubeExtractor {

    init {
        NewPipe.init(NewPipeDownloader.getInstance())
    }

    fun looksLikeYouTubeUrl(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()
        return host.contains("youtube.com") || host.contains("youtu.be")
    }

    suspend fun extract(url: String): MediaInfo = withContext(Dispatchers.IO) {
        val service = NewPipe.getServiceByUrl(url)
        val info = StreamInfo.getInfo(service, url)

        val streams = mutableListOf<StreamOption>()

        // Progressive: single file with video + audio together. Safest for a plain
        // DownloadManager download, but YouTube usually only offers these up to ~720p.
        // NOTE: YouTube Shorts in particular very often have NO progressive streams at all -
        // only video-only + audio-only DASH - so this list may legitimately come back empty
        // for a Short even though videoOnlyStreams/audioStreams are populated below.
        info.videoStreams.forEach { vs ->
            val streamUrl = vs.url ?: return@forEach
            val ext = vs.format?.suffix
            streams += StreamOption(
                label = "${vs.resolution ?: "Unknown quality"}${formatSuffixLabel(ext)}",
                url = streamUrl,
                hasVideo = true,
                hasAudio = true,
                approxSizeBytes = null,
                sortRank = combinedRank(resolutionRank(vs.resolution), ext),
                fileExtension = ext
            )
        }

        // Video-only DASH streams: usually the only way to reach 1080p+ (and, for Shorts,
        // often the ONLY video option at all since Shorts rarely expose progressive mp4).
        // Kept as an explicit "no sound" fallback, but see the muxed-combo loop below -
        // that's the option most people actually want when there's no progressive stream.
        info.videoOnlyStreams.forEach { vs ->
            val streamUrl = vs.url ?: return@forEach
            val ext = vs.format?.suffix
            streams += StreamOption(
                label = "${vs.resolution ?: "Unknown"}${formatSuffixLabel(ext)} (video only, no sound)",
                url = streamUrl,
                hasVideo = true,
                hasAudio = false,
                approxSizeBytes = null,
                sortRank = combinedRank(resolutionRank(vs.resolution), ext),
                fileExtension = ext
            )
        }

        // Audio-only, for "just the audio" downloads.
        info.audioStreams.forEach { aStream ->
            val streamUrl = aStream.url ?: return@forEach
            val ext = aStream.format?.suffix
            streams += StreamOption(
                label = "Audio only (${aStream.averageBitrate}kbps)${formatSuffixLabel(ext)}",
                url = streamUrl,
                hasVideo = false,
                hasAudio = true,
                approxSizeBytes = null,
                sortRank = aStream.averageBitrate,
                fileExtension = ext
            )
        }

        // KEY FIX for Shorts: they very commonly have ZERO progressive streams (the loop
        // above never adds anything), only a silent video-only stream + a separate audio-only
        // one - so without this, there was literally no way to download a Short with sound.
        // Synthesize a proper "video + audio" pick for every video-only stream by pairing it
        // with the best-matching audio-only stream. The pairing has to stay within the same
        // container family (webm video needs webm/opus audio; mp4 video needs m4a/aac audio) -
        // Android's MediaMuxer can't put a VP9 video track in an mp4 container or vice versa,
        // so mismatched pairs are skipped rather than producing a file that silently fails.
        info.videoOnlyStreams.forEach { vs ->
            val videoUrl = vs.url ?: return@forEach
            val videoExt = vs.format?.suffix ?: return@forEach
            val bestAudio = bestMatchingAudio(videoExt, info.audioStreams) ?: return@forEach
            val audioUrl = bestAudio.url ?: return@forEach
            val audioExt = bestAudio.format?.suffix ?: return@forEach
            streams += StreamOption(
                label = "${vs.resolution ?: "Unknown"}${formatSuffixLabel(videoExt)} (with sound)",
                url = videoUrl,
                hasVideo = true,
                hasAudio = true,
                approxSizeBytes = null,
                // Ranked above the silent video-only entry at the same resolution (+2 beats
                // the mp4-format-only +1 bonus). Adding the same format bonus as combinedRank
                // ensure mp4 muxed beats webm muxed at the same resolution.
                sortRank = resolutionRank(vs.resolution) * 10 + 2 + (if (videoExt.equals("mp4", ignoreCase = true)) 1 else 0),
                fileExtension = videoExt,
                audioUrlToMux = audioUrl,
                audioFileExtensionToMux = audioExt
            )
        }

        if (streams.isEmpty()) {
            throw IllegalStateException(
                "YouTube didn't return a directly downloadable stream for this video " +
                    "right now. Check for a newer NewPipeExtractor release - see README."
            )
        }

        // Highest quality first in the picker; same resolution favors mp4 over webm/3gp so the
        // default pick plays reliably everywhere (see combinedRank).
        streams.sortByDescending { it.sortRank }

        MediaInfo(
            sourceUrl = url,
            title = info.name ?: "YouTube video",
            thumbnailUrl = info.thumbnails.maxByOrNull { it.height }?.url,
            durationSeconds = info.duration,
            uploader = info.uploaderName,
            streams = streams
        )
    }

    private fun resolutionRank(resolution: String?): Int {
        resolution ?: return 0
        return Regex("(\\d+)p").find(resolution)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun formatSuffixLabel(ext: String?): String =
        if (ext.isNullOrBlank()) "" else " (.${ext})"

    /**
     * Finds the best audio-only stream that can actually be muxed into the same container as
     * a video of [videoExt]. Android's MediaMuxer requires the audio codec to match the
     * container family it's being written into (AAC for mp4/m4a, Opus/Vorbis for webm) - an
     * AAC track can't be muxed into a webm container or vice versa, so cross-family pairs are
     * deliberately rejected rather than silently producing a broken file.
     */
    private fun bestMatchingAudio(
        videoExt: String,
        audioStreams: List<org.schabi.newpipe.extractor.stream.AudioStream>
    ): org.schabi.newpipe.extractor.stream.AudioStream? {
        val mp4Family = setOf("mp4", "m4a", "3gp")
        val webmFamily = setOf("webm", "weba")
        val acceptable = when {
            videoExt.lowercase() in mp4Family -> mp4Family
            videoExt.lowercase() in webmFamily -> webmFamily
            else -> return null
        }
        return audioStreams
            .filter { it.url != null && it.format?.suffix?.lowercase() in acceptable }
            .maxByOrNull { it.averageBitrate }
    }

    /**
     * Resolution dominates, but at equal resolution an mp4 stream should outrank a
     * webm/3gp one of the same size so it's the default pick - mp4/H.264 plays correctly
     * everywhere, whereas some players/devices mishandle webm/VP9. Multiplying the
     * resolution by 10 leaves headroom for a small per-format tiebreaker without ever
     * letting the tiebreaker outrank a genuinely higher resolution.
     */
    private fun combinedRank(resolution: Int, ext: String?): Int {
        val formatBonus = if (ext.equals("mp4", ignoreCase = true)) 1 else 0
        return resolution * 10 + formatBonus
    }
}
