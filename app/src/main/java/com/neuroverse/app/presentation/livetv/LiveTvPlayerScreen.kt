package com.neuroverse.app.presentation.livetv

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.neuroverse.app.data.livetv.LiveTvStream
import com.neuroverse.app.data.streaming.BROWSER_USER_AGENT
import org.json.JSONArray
import org.json.JSONObject

@SuppressLint("UnsafeOptInUsageError")
@Composable
fun LiveTvPlayerScreen(
    onBack: () -> Unit,
    viewModel: LiveTvPlayerViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    val stream = state.activeStream
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(stream?.url) { localError = null }

    DisposableEffect(stream?.url, stream?.clearKeys, stream?.headers) {
        if (stream == null) {
            onDispose { }
        } else {
            val built = runCatching { createLivePlayer(context, stream) }
            val exo = built.getOrElse { error ->
                localError = error.localizedMessage ?: "Could not start this channel."
                null
            }
            player = exo
            val listener = object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    viewModel.onPlaybackError()
                }
            }
            exo?.addListener(listener)
            onDispose {
                exo?.removeListener(listener)
                exo?.release()
                if (player === exo) player = null
            }
        }
    }

    val errorText = localError ?: state.error
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    keepScreenOn = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            update = { view -> view.player = player },
            modifier = Modifier.fillMaxSize()
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(12.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(end = 16.dp)
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White
                )
            }
            Text(
                text = state.channel?.title ?: "Live TV",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (state.loading) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.align(Alignment.Center)
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text("Tuning in…", color = Color.White)
            }
        }

        if (errorText != null && !state.loading) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(20.dp)
            ) {
                Text(
                    text = errorText,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = {
                    localError = null
                    viewModel.retry()
                }) {
                    Text("Try again")
                }
            }
        }
    }
}

private fun createLivePlayer(context: Context, stream: LiveTvStream): ExoPlayer {
    val headers = stream.headers.filterKeys { !it.equals("user-agent", ignoreCase = true) }
    val userAgent = stream.headers.entries
        .firstOrNull { it.key.equals("user-agent", ignoreCase = true) }
        ?.value
        ?.takeIf { it.isNotBlank() }
        ?: BROWSER_USER_AGENT
    val http = DefaultHttpDataSource.Factory()
        .setUserAgent(userAgent)
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(15_000)
    if (headers.isNotEmpty()) http.setDefaultRequestProperties(headers)
    val dataSourceFactory = DefaultDataSource.Factory(context, http)
    val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
    if (stream.clearKeys.isNotEmpty()) {
        val drmManager = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .setMultiSession(true)
            .build(LocalMediaDrmCallback(clearKeyResponse(stream.clearKeys)))
        mediaSourceFactory.setDrmSessionManagerProvider { drmManager }
    }
    val url = stream.url
    val lowerPath = url.substringBefore('?').lowercase()
    val mime = when {
        stream.type.equals("m3u8", true) || stream.type.equals("hls", true) || lowerPath.endsWith(".m3u8") ->
            MimeTypes.APPLICATION_M3U8
        stream.type.equals("mpd", true) || stream.type.equals("dash", true) || lowerPath.endsWith(".mpd") ->
            MimeTypes.APPLICATION_MPD
        lowerPath.endsWith(".mp4") -> MimeTypes.VIDEO_MP4
        else -> null
    }
    val item = MediaItem.Builder()
        .setUri(url)
        .apply { if (mime != null) setMimeType(mime) }
        .build()
    return ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .build()
        .apply {
            setMediaItem(item)
            playWhenReady = true
            prepare()
        }
}

/** Media3's ClearKey license response: each key id and key as base64url in a JWK set. */
private fun clearKeyResponse(clearKeys: Map<String, String>): ByteArray {
    val keys = JSONArray()
    clearKeys.forEach { (kid, key) ->
        keys.put(
            JSONObject()
                .put("kty", "oct")
                .put("k", base64Url(hexToBytes(key)))
                .put("kid", base64Url(hexToBytes(kid)))
        )
    }
    return JSONObject()
        .put("keys", keys)
        .put("type", "temporary")
        .toString()
        .toByteArray(Charsets.UTF_8)
}

private fun base64Url(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

private fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim().removePrefix("0x").removePrefix("0X")
    if (clean.length % 2 != 0) return hex.trim().toByteArray(Charsets.UTF_8)
    return ByteArray(clean.length / 2) { index ->
        clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}
