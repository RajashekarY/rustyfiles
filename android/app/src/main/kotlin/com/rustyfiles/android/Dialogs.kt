package com.rustyfiles.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.rustyfiles.core.ArchiveFormat
import com.rustyfiles.core.Failure
import kotlinx.coroutines.launch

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
    OutlinedTextField(value, onChange, label = { Text(stringResource(label)) }, singleLine = true, visualTransformation = PasswordVisualTransformation())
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
