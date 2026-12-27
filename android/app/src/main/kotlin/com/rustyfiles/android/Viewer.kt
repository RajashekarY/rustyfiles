package com.rustyfiles.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.FileKind
import com.rustyfiles.core.TextDoc
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Pictures, video, music and text without another app. It lies over the browser, which stays as it is below. */
@Composable
fun Viewer(b: Browser, what: Viewing) {
    BackHandler { b.viewing = null }
    when (what.items[what.start].kind) {
        FileKind.IMAGE, FileKind.VIDEO -> OnBlack { Pictures(b, what) }
        FileKind.AUDIO -> OnBlack { Music(b, what) }
        else -> TextPage(b, what)
    }
}

/** A black screen, with the system's bars to match also in the light theme. */
@Composable
private fun OnBlack(content: @Composable () -> Unit) {
    val view = LocalView.current
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        val light = bars?.isAppearanceLightStatusBars == true
        bars?.isAppearanceLightStatusBars = false
        bars?.isAppearanceLightNavigationBars = false
        onDispose {
            bars?.isAppearanceLightStatusBars = light
            bars?.isAppearanceLightNavigationBars = light
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) { content() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Bar(b: Browser, item: FileItem, onDisk: Boolean, dark: Boolean) {
    TopAppBar(
        title = { Text(item.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium) },
        navigationIcon = { BarButton(R.drawable.ic_arrow_left, R.string.back) { b.viewing = null } },
        actions = {
            BarButton(R.drawable.ic_share_2, R.string.share) { b.share(listOf(item.path)) }
            BarButton(R.drawable.ic_external_link, R.string.open_with) { b.openWith(item.path) }
            if (onDisk) BarButton(R.drawable.ic_trash, R.string.delete) {
                b.viewing = null
                b.delete(listOf(item.path))
            }
        },
        colors = if (!dark) TopAppBarDefaults.topAppBarColors() else TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Black.copy(alpha = 0.6f), titleContentColor = Color.White,
            navigationIconContentColor = Color.White, actionIconContentColor = Color.White,
        ),
    )
}

@Composable
private fun BarButton(icon: Int, text: Int, onClick: () -> Unit) = IconButton(onClick) { Icon(painterResource(icon), stringResource(text)) }

@Composable
private fun CannotShow(b: Browser, item: FileItem, color: Color) =
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(stringResource(R.string.cannot_show), color = color, textAlign = TextAlign.Center)
        TextButton({ b.openWith(item.path) }) { Text(stringResource(R.string.open_with)) }
    }

// ---- pictures and video

@Composable
private fun Pictures(b: Browser, what: Viewing) {
    val pager = rememberPagerState(what.start) { what.items.size }
    var bar by remember { mutableStateOf(true) }
    // (each page starts with it, so that the way out is always seen)
    LaunchedEffect(pager.settledPage) { bar = true }
    Box(Modifier.fillMaxSize()) {
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { what.items[it].path }) { page ->
            val item = what.items[page]
            // (a video starts when its page has come to rest, and its player goes with the page)
            if (item.kind == FileKind.VIDEO) {
                if (pager.settledPage == page) Media(b, listOf(item), 0, onControls = { bar = it }) {} else Box(Modifier.fillMaxSize())
            } else {
                Picture(b, item, pager.settledPage == page) { bar = !bar }
            }
        }
        val item = what.items[pager.currentPage]
        if (bar) Bar(b, item, what.onDisk, dark = true)
    }
}

@Composable
private fun Picture(b: Browser, item: FileItem, isCurrent: Boolean, onTap: () -> Unit) {
    val picture by produceState<Result<Drawable>?>(null, item.path) { value = withContext(decoding) { runCatching { load(item.path) } } }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun move(by: Offset) {
        val (x, y) = size.width * (scale - 1) / 2 to size.height * (scale - 1) / 2
        offset = Offset((offset.x + by.x).coerceIn(-x, x), (offset.y + by.y).coerceIn(-y, y))
    }
    LaunchedEffect(isCurrent) {
        if (!isCurrent) {
            scale = 1f
            offset = Offset.Zero
        }
    }
    val zoom = rememberTransformableState { change, pan, _ ->
        scale = (scale * change).coerceIn(1f, 8f)
        move(pan)
    }
    Box(
        Modifier.fillMaxSize().onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        scale = if (scale > 1f) 1f else 3f
                        // to the place that was tapped
                        offset = Offset.Zero
                        if (scale > 1f) move((Offset(size.width / 2f, size.height / 2f) - it) * (scale - 1))
                    },
                )
            }
            // (not zoomed, a finger that moves turns the page)
            .transformable(zoom, canPan = { scale > 1f }),
        Alignment.Center,
    ) {
        val p = picture
        when {
            p == null -> CircularProgressIndicator(color = Color.White)
            p.isFailure -> CannotShow(b, item, Color.White)
            else -> AndroidView(
                { ImageView(it).apply { contentDescription = item.name } },
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            ) {
                val d = p.getOrThrow()
                if (it.drawable !== d) it.setImageDrawable(d)
                (d as? Animatable)?.start()
            }
        }
    }
}

/** The longer side a picture is decoded to: sharp when zoomed, and small enough for a few of them in memory. */
private const val LONGEST = 3072

private fun load(path: String): Drawable {
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeDrawable(ImageDecoder.createSource(File(path))) { decoder, info, _ ->
            decoder.setTargetSampleSize(sample(info.size.width, info.size.height))
        }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val bitmap = requireNotNull(BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample(bounds.outWidth, bounds.outHeight) }))
    // before Android 9 a camera's picture has to be turned by hand
    val turn = when (runCatching { ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }.getOrDefault(1)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    val upright = if (turn == 0f) bitmap else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(turn) }, true)
    @Suppress("DEPRECATION")
    return BitmapDrawable(upright)
}

private fun sample(width: Int, height: Int) = maxOf(1, (maxOf(width, height) + LONGEST - 1) / LONGEST)

// ---- what is played

private fun player(context: Context, items: List<FileItem>, start: Int): ExoPlayer {
    val video = items[start].kind == FileKind.VIDEO
    val sound = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
        .setContentType(if (video) C.AUDIO_CONTENT_TYPE_MOVIE else C.AUDIO_CONTENT_TYPE_MUSIC).build()
    return ExoPlayer.Builder(context).build().apply {
        // it stops for a call and when the headphones are pulled out
        setAudioAttributes(sound, true)
        setHandleAudioBecomingNoisy(true)
        setMediaItems(items.map { MediaItem.fromUri(Uri.fromFile(File(it.path))) }, start, 0)
        prepare()
        play()
    }
}

/** Plays [items] one after the other. [onItem] is told which one it is at, [onControls] when the controls come and go. */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun Media(b: Browser, items: List<FileItem>, start: Int, onControls: (Boolean) -> Unit = {}, onItem: (Int) -> Unit) {
    val context = LocalContext.current
    val player = remember { player(context, items, start) }
    var broken by remember { mutableStateOf(false) }
    DisposableEffect(player) {
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = onItem(player.currentMediaItemIndex)

            override fun onPlayerError(error: PlaybackException) {
                broken = true
            }
        })
        onDispose { player.release() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }
    if (broken) CannotShow(b, items[player.currentMediaItemIndex], Color.White)
    else AndroidView(
        {
            PlayerView(it).apply {
                this.player = player
                val video = items[start].kind == FileKind.VIDEO
                keepScreenOn = video
                // music has nothing else to look at: its controls stay
                if (!video) controllerShowTimeoutMs = 0
                controllerHideOnTouch = video
                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { onControls(it == View.VISIBLE) })
                showController()
            }
        },
        Modifier.fillMaxSize().navigationBarsPadding(), onRelease = { it.player = null },
    )
}

@Composable
private fun Music(b: Browser, what: Viewing) {
    var at by remember { mutableIntStateOf(what.start) }
    Box(Modifier.fillMaxSize()) {
        Media(b, what.items, what.start) { at = it }
        Icon(painterResource(R.drawable.ic_music), null, Modifier.align(BiasAlignment(0f, -0.45f)).size(96.dp), tint = Color.Gray)
        Bar(b, what.items[at], what.onDisk, dark = true)
    }
}

// ---- text

@Composable
private fun TextPage(b: Browser, what: Viewing) {
    val item = what.items[what.start]
    val doc by produceState<Result<TextDoc>?>(null, item.path) { value = withContext(Dispatchers.IO) { runCatching { TextDoc.open(item.path) } } }
    Scaffold(topBar = { Bar(b, item, what.onDisk, dark = false) }) { padding ->
        val d = doc
        when {
            d == null -> LinearProgressIndicator(Modifier.padding(padding).fillMaxWidth())
            d.isFailure -> CannotShow(b, item, MaterialTheme.colorScheme.onSurface)
            else -> {
                val text = d.getOrThrow()
                val lines = remember(text) { text.lineCount().toInt() }
                SelectionContainer {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                        items(lines) {
                            Text(text.line(it.toUInt()), Modifier.padding(horizontal = 16.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
