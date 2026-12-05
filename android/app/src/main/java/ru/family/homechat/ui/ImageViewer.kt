package ru.family.homechat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.launch
import ru.family.homechat.data.FileRef
import ru.family.homechat.data.Message
import ru.family.homechat.data.Repo

@Composable
fun ImageViewer(chatId: String, messageId: String, initialPhotos: List<Message>, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val photoUpdates = remember(chatId) { Repo.images(chatId) }
    val photos by photoUpdates.collectAsStateWithLifecycle(initialValue = initialPhotos)
    val loadedOriginals = remember(chatId) { mutableStateMapOf<String, String>() }
    BackHandler(onBack = onBack)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val current = if (photos.isNotEmpty()) {
            val pager = rememberPagerState(
                initialPage = photos.indexOfFirst { it.id == messageId }.coerceAtLeast(0),
                pageCount = { photos.size },
            )
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxSize(),
                key = { photos[it].id },
            ) { page ->
                val photo = photos[page]
                val file = photo.file
                if (file == null) {
                    UnavailablePhoto(null)
                } else {
                    val url = file.url
                    key(url) {
                        DisposableEffect(Unit) {
                            onDispose { loadedOriginals.remove(photo.id) }
                        }
                        ZoomablePhoto(file, url) { available ->
                            if (available) loadedOriginals[photo.id] = url
                            else loadedOriginals.remove(photo.id)
                        }
                    }
                }
            }
            photos.getOrNull(pager.currentPage)
        } else null

        Row(Modifier.fillMaxWidth().safeDrawingPadding().align(Alignment.TopStart)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад", tint = Color.White) }
            Box(Modifier.weight(1f))
            val file = current?.file
            if (current != null && file != null) {
                val available = loadedOriginals[current.id] == file.url
                val iconTint = if (available) Color.White else Color.White.copy(alpha = 0.38f)
                IconButton(
                    enabled = available,
                    onClick = { scope.launch { FileActions.share(ctx, current.copy(text = "")) } },
                ) {
                    Icon(Icons.Filled.Share, "Переслать", tint = iconTint)
                }
                IconButton(enabled = available, onClick = { FileActions.download(ctx, file) }) {
                    Icon(Icons.Filled.Download, "Сохранить", tint = iconTint)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZoomablePhoto(file: FileRef, url: String, onOriginalAvailable: (Boolean) -> Unit) {
    val context = LocalContext.current
    // Saving and sharing fetch the original from the server, so check that it still exists.
    val original = remember(context, url) {
        ImageRequest.Builder(context).data(url)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }
    var loading by remember { mutableStateOf(true) }
    var unavailable by remember { mutableStateOf(false) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    Box(Modifier.fillMaxSize().clipToBounds()) {
        if (unavailable) {
            UnavailablePhoto(file.thumbUrl)
        } else {
            AsyncImage(
                model = original, contentDescription = null, contentScale = ContentScale.Fit,
                onSuccess = {
                    loading = false
                    onOriginalAvailable(true)
                },
                onError = {
                    unavailable = true
                    onOriginalAvailable(false)
                },
                modifier = Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = {
                            scale = if (scale > 1f) 1f else 2.5f
                            offset = Offset.Zero
                        })
                    }
                    .transformable(state = transform, canPan = { scale > 1f })
                    .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
            )
            if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun UnavailablePhoto(thumbUrl: String?) {
    var previewLoaded by remember(thumbUrl) { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        if (thumbUrl != null) {
            AsyncImage(
                model = thumbUrl,
                contentDescription = "Предпросмотр фото",
                contentScale = ContentScale.Fit,
                onSuccess = { previewLoaded = true },
                onError = { previewLoaded = false },
                modifier = Modifier.fillMaxSize(),
            )
        }
        val alignment = if (previewLoaded) Alignment.BottomCenter else Alignment.Center
        Surface(
            modifier = Modifier.align(alignment).safeDrawingPadding().padding(24.dp),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Text("Фото недоступно", Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        }
    }
}
