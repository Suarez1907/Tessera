@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.film

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

/** Plays one file. The surface can come and go, as when the film is shown full screen. */
internal class FilmPlayback(
    private val file: File,
    private val startMs: Int = 0,
) {
    var isPlaying by mutableStateOf(false)
        private set
    var positionMs by mutableIntStateOf(startMs)
        private set
    var durationMs by mutableIntStateOf(0)
        private set

    /** The phone cannot play it. */
    var hasFailed by mutableStateOf(false)
        private set
    private var player: MediaPlayer? = null

    fun start(surface: Surface) {
        player?.let { return it.setSurface(surface) }
        val next = MediaPlayer()
        player = next
        runCatching {
            next.setDataSource(file.path)
            next.setSurface(surface)
            next.setOnPreparedListener {
                durationMs = it.duration
                if (startMs > 0) it.seekTo(startMs)
                it.start()
                isPlaying = true
            }
            next.setOnCompletionListener {
                isPlaying = false
                positionMs = durationMs
            }
            next.setOnErrorListener { _, _, _ ->
                hasFailed = true
                isPlaying = false
                true
            }
            next.prepareAsync()
        }.onFailure { hasFailed = true }
    }

    fun toggle() {
        val p = player ?: return
        if (durationMs == 0) return
        if (p.isPlaying) p.pause() else p.start()
        isPlaying = p.isPlaying
    }

    fun pause() {
        if (durationMs > 0) player?.pause()
        isPlaying = false
    }

    fun seek(ms: Int) {
        if (durationMs == 0) return
        player?.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST)
        positionMs = ms
    }

    fun follow() {
        if (isPlaying) positionMs = player?.currentPosition ?: positionMs
    }

    fun release() {
        player?.release()
        player = null
        isPlaying = false
    }
}

/** A film with its controls: a tap shows or hides them. [onFull] opens it as large as the screen. */
@Composable
internal fun FilmPlayer(
    playback: FilmPlayback,
    modifier: Modifier = Modifier,
    onFull: (() -> Unit)? = null,
) {
    var areControlsShown by remember { mutableStateOf(true) }
    var dragged by remember { mutableFloatStateOf(-1f) }
    DisposableEffect(playback) { onDispose { playback.release() } }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { playback.pause() }
    LaunchedEffect(playback, playback.isPlaying) {
        while (playback.isPlaying) {
            playback.follow()
            delay(FOLLOW_MS)
        }
    }
    LaunchedEffect(areControlsShown, playback.isPlaying) {
        if (areControlsShown && playback.isPlaying) {
            delay(HIDE_MS)
            areControlsShown = false
        }
    }
    Box(modifier.background(Color.Black).testTag("film_player")) {
        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    surfaceTextureListener =
                        object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = playback.start(Surface(texture))

                            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

                            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true

                            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                        }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { areControlsShown = !areControlsShown } })
        if (playback.hasFailed) {
            Text("Bu telefon videoyu oynatamadı. Kaydedip başka bir uygulamayla açabilirsin.", color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.align(Alignment.Center).padding(24.dp))
        } else if (areControlsShown || !playback.isPlaying) {
            IconButton(onClick = { playback.toggle() }, modifier = Modifier.align(Alignment.Center).size(64.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape)) {
                Icon(if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playback.isPlaying) "Duraklat" else "Oynat", tint = Color.White, modifier = Modifier.size(36.dp))
            }
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f)))).padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val length = playback.durationMs.coerceAtLeast(1)
                Text(clock(playback.positionMs), color = Color.White, style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = if (dragged >= 0) dragged else (playback.positionMs.toFloat() / length).coerceIn(0f, 1f),
                    onValueChange = { dragged = it },
                    onValueChangeFinished = {
                        playback.seek((dragged * length).toInt())
                        dragged = -1f
                    },
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f)),
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Text(clock(playback.durationMs), color = Color.White, style = MaterialTheme.typography.labelMedium)
                if (onFull != null) IconButton(onClick = onFull) { Icon(Icons.Outlined.Fullscreen, "Tam ekran", tint = Color.White) }
            }
        }
    }
}

/** A film as large as the screen. A wide one lies on its side while the phone is held upright. */
@Composable
internal fun FullFilm(
    file: File,
    aspect: Float,
    startMs: Int,
    onClose: () -> Unit,
) {
    val playback = remember(file) { FilmPlayback(file, startMs) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val isTurned = aspect > 1f && maxHeight > maxWidth
            val room = if (isTurned) maxHeight to maxWidth else maxWidth to maxHeight
            val width = minOf(room.first, room.second * aspect)
            Box(Modifier.requiredSize(room.first, room.second).rotate(if (isTurned) QUARTER_TURN else 0f), contentAlignment = Alignment.Center) {
                FilmPlayer(playback, Modifier.requiredSize(width, width / aspect))
                IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)) { Icon(Icons.Outlined.Close, "Kapat", tint = Color.White) }
            }
        }
    }
}

internal fun clock(ms: Int): String = String.format(Locale.ROOT, "%d:%02d", ms / 60_000, ms / 1000 % 60)

private const val FOLLOW_MS = 100L
private const val HIDE_MS = 2_500L
private const val QUARTER_TURN = 90f
