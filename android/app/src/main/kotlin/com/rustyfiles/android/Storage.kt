package com.rustyfiles.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

/** A storage of the device: the internal one, an SD card, a USB stick. */
data class Volume(val path: String, val name: String, val removable: Boolean, val free: Long, val total: Long)

object Storage {
    val oldPermissions = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else oldPermissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** The system's page with the switch (Android 11 and later). */
    fun askForAccess(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val own = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null))
        try {
            context.startActivity(own)
        } catch (_: ActivityNotFoundException) {
            // some makers have only the page with the list of all apps
            context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    fun volumes(context: Context): List<Volume> {
        val manager = context.getSystemService(StorageManager::class.java)
        val internal = Environment.getExternalStorageDirectory()
        val folders =
            if (Build.VERSION.SDK_INT >= 30) manager.storageVolumes.mapNotNull { it.directory }
            // before Android 11 a storage does not tell its path, but the app's own folder on it does
            else context.getExternalFilesDirs(null).mapNotNull { it?.path?.substringBefore("/Android/")?.let(::File) }
        return folders.mapNotNull { folder ->
            // (a card can be pulled out at any moment)
            val space = runCatching { StatFs(folder.path) }.getOrNull() ?: return@mapNotNull null
            Volume(
                path = folder.path,
                name = if (folder == internal) context.getString(R.string.internal_storage)
                else manager.getStorageVolume(folder)?.getDescription(context) ?: folder.name,
                removable = folder != internal,
                free = space.availableBytes,
                total = space.totalBytes,
            )
        }
    }

    /** The most an extraction into [folder] may write: it leaves the phone some room, whatever the archive says it holds. */
    fun roomIn(folder: String): ULong = runCatching { StatFs(folder).availableBytes - 200_000_000 }.getOrDefault(0).coerceAtLeast(0).toULong()

    fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"

    private fun uri(context: Context, path: String) = FileProvider.getUriForFile(context, "${context.packageName}.files", File(path))

    /** Opens the file in the app the user has for it, to read and not to change it; false when there is none. */
    fun open(context: Context, path: String): Boolean {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri(context, path), mimeOf(path))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(context, view)
    }

    /** Lets the user choose the app, also where one is set for this kind of file. */
    fun openWith(context: Context, path: String): Boolean {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri(context, path), mimeOf(path))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(context, Intent.createChooser(view, null))
    }

    fun share(context: Context, paths: List<String>): Boolean {
        val uris = ArrayList(paths.map { uri(context, it) })
        val types = paths.map(::mimeOf).distinct()
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.type = types.singleOrNull() ?: "*/*"
        // (the right to read goes with the clip, not with the extras)
        send.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(context, Intent.createChooser(send, null))
    }

    private fun start(context: Context, intent: Intent): Boolean =
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
}
