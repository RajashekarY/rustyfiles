package com.rustyfiles.android

import android.graphics.BitmapFactory
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.rustyfiles.core.ArchiveFormat
import com.rustyfiles.core.Contents
import com.rustyfiles.core.Failure
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.FileKind
import com.rustyfiles.core.measure
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asks for a name. [selected]: how much of [start] is selected (a file's name without its extension). [onName] gives the reason it cannot be, or null. */
@Composable
fun NameDialog(title: String, start: String, selected: Int, onDismiss: () -> Unit, onName: suspend (String) -> String?) {
    var text by remember { mutableStateOf(TextFieldValue(start, TextRange(0, selected))) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                text, { text = it; problem = null }, Modifier.focusRequester(focus).fillMaxWidth(),
                singleLine = true, isError = problem != null, supportingText = problem?.let { { Text(it) } },
            )
        },
        confirmButton = {
            TextButton({ scope.launch { problem = onName(text.text.trim()); if (problem == null) onDismiss() } }, enabled = text.text.isNotBlank()) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

@Composable
fun CompressDialog(start: String, onDismiss: () -> Unit, onCompress: (String, ArchiveFormat, String?) -> Unit) {
    var name by rememberSaveable { mutableStateOf(start) }
    var format by rememberSaveable { mutableStateOf(ArchiveFormat.ZIP) }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compress)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.name)) }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((f, label) in listOf(ArchiveFormat.ZIP to "ZIP", ArchiveFormat.SEVEN_Z to "7z", ArchiveFormat.TAR_GZ to "tar.gz")) {
                        FilterChip(format == f, { format = f }, { Text(label) })
                    }
                }
                // (a tar cannot be locked)
                if (format != ArchiveFormat.TAR_GZ) PasswordField(password, R.string.password_optional) { password = it }
            }
        },
        confirmButton = {
            TextButton({
                onCompress(name.trim(), format, password.takeIf { it.isNotEmpty() && format != ArchiveFormat.TAR_GZ })
                onDismiss()
            }, enabled = name.isNotBlank()) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

@Composable
fun PasswordDialog(locked: Locked, onDismiss: () -> Unit) {
    var password by remember(locked) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.password_for, locked.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (locked.wrong) Text(stringResource(R.string.password_wrong), color = MaterialTheme.colorScheme.error)
                PasswordField(password, R.string.password) { password = it }
            }
        },
        // (closed first: the archive may ask again at once)
        confirmButton = {
            TextButton({ onDismiss(); locked.retry(password) }, enabled = password.isNotEmpty()) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

@Composable
private fun PasswordField(value: String, label: Int, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(stringResource(label)) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        // (the keyboard does not learn it)
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
    )
}

/** What there is to know about [items]. */
@Composable
fun DetailsDialog(items: List<FileItem>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val one = items.singleOrNull()
    val contents by produceState<Contents?>(null, items) { value = withContext(Dispatchers.IO) { measure(items.map { it.path }) } }
    val pixels by produceState<String?>(null, one) {
        if (one?.kind == FileKind.IMAGE && !one.isDir) value = withContext(Dispatchers.IO) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(one.path, o)
            if (o.outWidth > 0) "${o.outWidth} × ${o.outHeight}" else null
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(one?.name ?: pluralStringResource(R.plurals.items, items.size, items.size)) },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Fact(R.string.detail_folder, items.map { it.path.substringBeforeLast('/') }.distinct().joinToString("\n"))
                    val c = contents
                    Fact(
                        R.string.detail_size,
                        if (c == null) stringResource(R.string.counting)
                        else stringResource(R.string.detail_exact, Formatter.formatFileSize(context, c.bytes.toLong()), NumberFormat.getInstance().format(c.bytes.toLong())),
                    )
                    // (the folder itself is not in it)
                    if (c != null && one?.isDir != false) {
                        val folders = c.folders.toInt() - if (one != null) 1 else 0
                        Fact(R.string.detail_contents, pluralStringResource(R.plurals.files, c.files.toInt(), c.files.toInt()) + ", " + pluralStringResource(R.plurals.folders, folders, folders))
                    }
                    if (one != null) {
                        if (!one.isDir) Fact(R.string.detail_type, Storage.mimeOf(one.name).takeIf { it != "*/*" } ?: one.ext.uppercase().ifEmpty { "–" })
                        pixels?.let { Fact(R.string.detail_pixels, it) }
                        if (one.modifiedMs > 0) Fact(
                            R.string.detail_changed,
                            DateUtils.formatDateTime(context, one.modifiedMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
private fun Fact(label: Int, value: String) = Column {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    Text(value, style = MaterialTheme.typography.bodyMedium)
}

@Composable
fun FailuresDialog(failures: List<Failure>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.failed, failures.size, failures.size)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(failures) {
                    Text(it.path.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium)
                    Text(it.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
fun DeleteDialog(count: Int, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_forever)) },
        text = { Text(pluralStringResource(R.plurals.items, count, count) + ". " + stringResource(R.string.delete_forever_text)) },
        confirmButton = {
            TextButton({ onDismiss(); onDelete() }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

@Composable
private fun CancelButton(onDismiss: () -> Unit) = TextButton(onDismiss) { Text(stringResource(R.string.cancel)) }
