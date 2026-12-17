package com.mike.omniplayer.download.model

/** Everything extracted from a YouTube URL: metadata plus every downloadable stream option. */
data class MediaInfo(
    val sourceUrl: String,
    val title: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long,
    val uploader: String?,
    val streams: List<StreamOption>
)
