package com.neuroverse.app.data.streaming.providers

import com.neuroverse.app.data.streaming.StreamProvider
import com.neuroverse.app.domain.model.MediaIdentity
import com.neuroverse.app.domain.model.VideoServer

class VidkingDirectProvider(
    private val api: VidkingDirectApi,
    private val spec: VidkingServerSpec
) : StreamProvider {
    override val id: String = "vidking-${spec.id}"
    override val displayName: String = "Vidking · ${spec.name}"
    override val priority: Int = spec.priority
    override val isEnabled: Boolean = true

    override suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>> =
        runCatching { api.resolve(spec, identity) }
}
