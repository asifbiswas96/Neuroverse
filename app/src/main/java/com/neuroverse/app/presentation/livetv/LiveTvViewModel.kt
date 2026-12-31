package com.neuroverse.app.presentation.livetv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neuroverse.app.data.livetv.LiveCategory
import com.neuroverse.app.data.livetv.LiveChannel
import com.neuroverse.app.data.livetv.LiveTvRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LiveTvUiState(
    val categories: List<LiveCategory> = emptyList(),
    val selectedFilter: String = LiveTvRepository.DEFAULT_FILTER,
    val channels: List<LiveChannel> = emptyList(),
    val page: Int = 1,
    val hasMore: Boolean = false,
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val query: String = ""
)

@HiltViewModel
class LiveTvViewModel @Inject constructor(
    private val repository: LiveTvRepository
) : ViewModel() {
    private val _state = MutableStateFlow(LiveTvUiState())
    val state: StateFlow<LiveTvUiState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var initialized = false

    init {
        loadCategories()
    }

    private fun loadCategories() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val categories = runCatching { repository.categories() }.getOrDefault(emptyList())
            val preferred = categories.firstOrNull { it.filter == LiveTvRepository.DEFAULT_FILTER }?.filter
                ?: categories.firstOrNull()?.filter
                ?: LiveTvRepository.DEFAULT_FILTER
            initialized = true
            _state.update { it.copy(categories = categories, selectedFilter = preferred) }
            load(reset = true)
        }
    }

    fun selectCategory(filter: String) {
        if (_state.value.selectedFilter == filter && _state.value.channels.isNotEmpty() && _state.value.query.isBlank()) return
        _state.update { it.copy(selectedFilter = filter, query = "") }
        searchJob?.cancel()
        load(reset = true)
    }

    fun onQueryChange(value: String) {
        _state.update { it.copy(query = value) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(350)
            if (initialized) load(reset = true)
        }
    }

    fun retry() {
        if (!initialized) loadCategories() else load(reset = true)
    }

    fun loadMore() {
        val current = _state.value
        if (current.loading || current.loadingMore || !current.hasMore) return
        load(reset = false)
    }

    private fun load(reset: Boolean) {
        loadJob?.cancel()
        val current = _state.value
        val page = if (reset) 1 else current.page + 1
        val query = current.query.trim()
        loadJob = viewModelScope.launch {
            _state.update {
                if (reset) it.copy(loading = true, error = null, channels = emptyList())
                else it.copy(loadingMore = true)
            }
            val result = runCatching {
                if (query.length >= 2) repository.search(query, page)
                else repository.channels(current.selectedFilter, page)
            }
            result.fold(
                onSuccess = { rows ->
                    _state.update { state ->
                        val merged = if (reset) rows else (state.channels + rows).distinctBy { it.link }
                        state.copy(
                            channels = merged,
                            page = page,
                            hasMore = rows.size >= PAGE_SIZE,
                            loading = false,
                            loadingMore = false,
                            error = null
                        )
                    }
                },
                onFailure = { error ->
                    _state.update {
                        it.copy(
                            loading = false,
                            loadingMore = false,
                            error = error.localizedMessage ?: "Could not load channels."
                        )
                    }
                }
            )
        }
    }

    private companion object {
        const val PAGE_SIZE = 40
    }
}
