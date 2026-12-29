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

    suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>>
}
