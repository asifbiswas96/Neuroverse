package com.neuroverse.app.presentation.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neuroverse.app.BuildConfig
import com.neuroverse.app.data.remote.GithubApi
import com.neuroverse.app.data.remote.GithubReleaseDto
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Checks once per launch whether GitHub publishes a release newer than the installed build, so the
 * app can offer it as soon as it opens. A failed check stays silent: the update screen remains the
 * place to look again by hand.
 */
@HiltViewModel
class StartupUpdateViewModel @Inject constructor(
    githubApi: GithubApi
) : ViewModel() {

    sealed interface State {
        data object Silent : State
        data class Available(val release: GithubReleaseDto) : State
    }

    private val _state = MutableStateFlow<State>(State.Silent)
    val state: StateFlow<State> = _state.asStateFlow()

    val currentVersion: String = BuildConfig.VERSION_NAME

    init {
        viewModelScope.launch {
            _state.value = runCatching { githubApi.getLatestRelease() }.fold(
                onSuccess = { release ->
                    if (isNewerVersion(release.tagName, currentVersion)) {
                        State.Available(release)
                    } else {
                        State.Silent
                    }
                },
                onFailure = { State.Silent }
            )
        }
    }

    fun dismiss() {
        _state.value = State.Silent
    }
}