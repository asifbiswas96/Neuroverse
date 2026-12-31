package com.neuroverse.app.data.streaming

import com.neuroverse.app.domain.model.MediaIdentity
import com.neuroverse.app.domain.model.VideoServer

interface StreamProvider {
    val id: String
    val displayName: String
    val priority: Int
    val isEnabled: Boolean
    val isFallback: Boolean
        get() = false
    /** Longest this provider may take when the default 25 s is too short for its embeds; 0 = default. */
    val timeoutMs: Long
        get() = 0L

    suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>>
}
