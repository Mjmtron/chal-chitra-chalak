package com.mike.omniplayer.model

import android.net.Uri

/**
 * Represents a single playable video pulled from MediaStore.
 */
data class VideoItem(
    val id: Long,
    val uri: Uri,
    val title: String,
    val durationMs: Long,
    val sizeBytes: Long
)
