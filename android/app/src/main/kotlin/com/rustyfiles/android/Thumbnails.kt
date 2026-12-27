package com.rustyfiles.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.FileKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun iconOf(kind: FileKind, isDir: Boolean): Int = when {
    isDir -> R.drawable.ic_folder
    else -> when (kind) {
        FileKind.IMAGE -> R.drawable.ic_image
        FileKind.VIDEO -> R.drawable.ic_video
        FileKind.AUDIO -> R.drawable.ic_music
        FileKind.DOCUMENT -> R.drawable.ic_file_text
        FileKind.CODE -> R.drawable.ic_file_code
        FileKind.ARCHIVE -> R.drawable.ic_file_archive
        FileKind.APP -> R.drawable.ic_package
        FileKind.OTHER -> R.drawable.ic_file
    }
}

private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

/** A few at a time: decoding every picture of a folder at once would run out of memory. */
val decoding = Dispatchers.IO.limitedParallelism(4)

private const val SIDE = 256

private fun decode(path: String, video: Boolean): Bitmap? = runCatching {
    when {
        Build.VERSION.SDK_INT >= 29 && video -> ThumbnailUtils.createVideoThumbnail(File(path), Size(SIDE, SIDE), null)
        Build.VERSION.SDK_INT >= 29 -> ThumbnailUtils.createImageThumbnail(File(path), Size(SIDE, SIDE), null)
        video -> null
        else -> {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val shorter = minOf(bounds.outWidth, bounds.outHeight)
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = maxOf(1, shorter / SIDE) })
        }
    }
}.getOrNull()

/** The picture in the file, or the icon of its kind. [onDisk]: a member of an archive has only the icon. */
@Composable
fun Preview(item: FileItem, onDisk: Boolean, icon: Dp, modifier: Modifier = Modifier, selected: Boolean = false) {
    val video = item.kind == FileKind.VIDEO
    val key = if (onDisk && !item.isDir && (video || item.kind == FileKind.IMAGE)) "${item.path}|${item.modifiedMs}|${item.size}" else null
    val picture by produceState(key?.let(cache::get), key) {
        value = key?.let { k ->
            cache.get(k) ?: withContext(decoding) { decode(item.path, video) }?.also { cache.put(k, it) }
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val shown = picture
        if (shown != null) {
            Image(shown.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
        } else {
            Icon(
                painterResource(iconOf(item.kind, item.isDir)), null, Modifier.size(icon),
                tint = when {
                    selected -> MaterialTheme.colorScheme.onPrimaryContainer
                    item.isDir -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
