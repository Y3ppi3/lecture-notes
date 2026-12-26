package ru.lecturenotes.app.ui.lecture

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import java.io.File

/** Полноэкранный просмотр фото с масштабированием двумя пальцами. */
@Composable
fun ImageViewerDialog(path: String, onDismiss: () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AsyncImage(
                model = File(path),
                contentDescription = "Фото слайда",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 6f)
                            offset = if (scale == 1f) Offset.Zero else offset + pan
                        }
                    }
                    .graphicsLayer(
                        scaleX = scale, scaleY = scale,
                        translationX = offset.x, translationY = offset.y,
                    ),
            )
            CloseButton(onDismiss)
        }
    }
}

/**
 * Встроенный плеер (Media3 ExoPlayer) для видео и записей лекции: несколько файлов играют подряд.
 * Если файл повреждён или формат не поддерживается, вместо чёрного экрана — понятное сообщение.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class) // настройки PlayerView
@Composable
fun VideoPlayerDialog(paths: List<String>, isAudio: Boolean = false, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    var index by remember { mutableIntStateOf(0) }
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            setMediaItems(paths.map { MediaItem.fromUri(Uri.fromFile(File(it))) })
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                index = player.currentMediaItemIndex
            }

            override fun onPlayerError(e: PlaybackException) {
                // Повреждённый фрагмент не должен обрывать прослушивание остальных.
                if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.prepare()
                    return
                }
                error = when (e.errorCode) {
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "Файл не найден на телефоне"
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    -> "Формат не поддерживается этим телефоном"
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    -> "Файл повреждён или его формат не поддерживается"
                    else -> "Не удалось воспроизвести " + if (isAudio) "запись" else "видео"
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        if (isAudio) {
                            // У записи нет картинки — управление не прячем.
                            controllerShowTimeoutMs = 0
                            controllerHideOnTouch = false
                            showController()
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (isAudio && error == null) {
                Text(
                    if (paths.size > 1) "Запись лекции · фрагмент ${index + 1} из ${paths.size}" else "Аудиозапись фрагмента",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.TopStart).padding(16.dp, 32.dp, 72.dp, 16.dp),
                )
            }
            error?.let {
                Text(
                    it,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
            }
            CloseButton(onDismiss)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.CloseButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)) {
        Icon(Icons.Filled.Close, "Закрыть", tint = Color.White)
    }
}
