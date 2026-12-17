package com.mike.omniplayer.download.model

/** A single quality/format choice the user can pick in the download dialog. */
data class StreamOption(
    val label: String,
    val url: String,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val approxSizeBytes: Long?,
    val sortRank: Int,
    /**
     * The real container extension NewPipeExtractor reported for this stream (e.g. "mp4",
     * "webm", "m4a", "3gp"), without the dot. Null only if NewPipe couldn't determine one -
     * callers should fall back to a video/audio guess in that case, but should NOT assume mp4.
     */
    val fileExtension: String? = null,
    /**
     * Set only for a synthesized "video + separately-sourced audio" pick. YouTube Shorts in
     * particular very often have NO single progressive (audio+video-together) stream at all -
     * only a silent video-only DASH stream plus a separate audio-only one. When this is
     * non-null, [url] is the video-only source, this is the matching audio-only source, and
     * the two must be downloaded and muxed into one real playable file - that's the only way
     * a Short (or any video like it) ends up as a normal file with both picture and sound.
     */
    val audioUrlToMux: String? = null,
    /** Container extension of [audioUrlToMux], needed to mux it correctly. */
    val audioFileExtensionToMux: String? = null
)
