package com.neuroverse.app.presentation.livetv

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neuroverse.app.data.livetv.LiveChannel
import com.neuroverse.app.data.livetv.LiveTvRepository
import com.neuroverse.app.data.livetv.LiveTvStream
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LiveTvPlayerState(
    val channel: LiveChannel? = null,
    val loading: Boolean = true,
    val streams: List<LiveTvStream> = emptyList(),
    val activeIndex: Int = 0,
    val error: String? = null
) {
    val activeStream: LiveTvStream? get() = streams.getOrNull(activeIndex)
}

@HiltViewModel
class LiveTvPlayerViewModel @Inject constructor(
    private val repository: LiveTvRepository,
    savedStateHandle: SavedStateHandle
) : ViewModel() {
    private val channel: LiveChannel? = savedStateHandle.get<String>("payload")
        ?.let(LiveTvRepository::decodeChannel)

    private val _state = MutableStateFlow(LiveTvPlayerState(channel = channel))
    val state: StateFlow<LiveTvPlayerState> = _state.asStateFlow()

    init {
        resolve()
    }

    fun retry() {
        resolve()
    }

    /** The current stream refused to play; try the next one the provider found, if any. */
    fun onPlaybackError() {
        val current = _state.value
        val nextIndex = current.activeIndex + 1
        if (nextIndex < current.streams.size) {
            _state.update { it.copy(activeIndex = nextIndex, error = null) }
        } else {
            _state.update { it.copy(error = "This channel is not responding right now.") }
        }
    }

    private fun resolve() {
        val channel = channel ?: run {
            _state.update { it.copy(loading = false, error = "Channel details are missing.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null, streams = emptyList(), activeIndex = 0) }
            runCatching { repository.streams(channel.link) }.fold(
                onSuccess = { streams ->
                    _state.update {
                        if (streams.isEmpty()) {
                            it.copy(loading = false, error = "No live stream found for this channel.")
                        } else {
                            it.copy(loading = false, streams = streams, activeIndex = 0, error = null)
                        }
                    }
                },
                onFailure = { error ->
                    _state.update {
                        it.copy(loading = false, error = error.localizedMessage ?: "Could not open this channel.")
                    }
                }
            )
        }
    }
}
