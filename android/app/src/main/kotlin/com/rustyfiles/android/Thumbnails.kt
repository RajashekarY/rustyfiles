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
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val images = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
private val videos = setOf("mp4", "m4v", "mkv", "webm", "3gp", "mov", "avi", "ts")
private val music = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "mid")
private val archives = setOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso")
private val texts = setOf("txt", "md", "log", "pdf", "doc", "docx", "odt", "rtf", "epub", "xls", "xlsx", "csv", "ppt", "pptx")
private val code = setOf("html", "css", "js", "ts", "json", "xml", "yaml", "yml", "toml", "rs", "kt", "java", "py", "c", "cpp", "h", "sh")

fun iconOf(name: String, isDir: Boolean): Int {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        isDir -> R.drawable.ic_folder
        ext in images -> R.drawable.ic_image
        ext in videos -> R.drawable.ic_video
        ext in music -> R.drawable.ic_music
        ext in archives -> R.drawable.ic_file_archive
        ext in texts -> R.drawable.ic_file_text
        ext in code -> R.drawable.ic_file_code
        ext == "apk" -> R.drawable.ic_package
        else -> R.drawable.ic_file
    }
}

private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

/** A few at a time: decoding every picture of a folder at once would run out of memory. */
private val decoding = Dispatchers.IO.limitedParallelism(4)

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
fun Preview(item: FileItem, onDisk: Boolean, icon: Dp, modifier: Modifier = Modifier) {
    val video = item.ext in videos
    val key = if (onDisk && !item.isDir && (video || item.ext in images)) "${item.path}|${item.modifiedMs}|${item.size}" else null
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
                painterResource(iconOf(item.name, item.isDir)), null, Modifier.size(icon),
                tint = if (item.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
