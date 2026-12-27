package com.rustyfiles.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rustyfiles.core.ConvertOptions
import com.rustyfiles.core.ConvertTarget
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.FsException
import com.rustyfiles.core.LetterCase
import com.rustyfiles.core.NewName
import com.rustyfiles.core.Quality
import com.rustyfiles.core.RenameRule
import com.rustyfiles.core.Renaming
import com.rustyfiles.core.convertTargets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A row of chips of which one is chosen. */
@Composable
private fun <T> Choice(options: List<Pair<T, String>>, chosen: T, onChoose: (T) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    for ((option, label) in options) FilterChip(option == chosen, { onChoose(option) }, { Text(label) })
}

@Composable
private fun Label(text: Int) = Text(stringResource(text), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Check(text: Int, on: Boolean, about: Int? = null, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox, onValueChange = onChange), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Checkbox(on, null)
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
        if (about != null) Text(stringResource(about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Field(value: String, label: Int, help: Int? = null, number: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), label = { Text(stringResource(label)) }, singleLine = true,
    supportingText = help?.let { { Text(stringResource(it)) } },
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (number) KeyboardType.Number else KeyboardType.Text),
)

private enum class Way(val text: Int) { COUNT(R.string.rename_count), REPLACE(R.string.rename_replace), ADD(R.string.rename_add), LETTERS(R.string.rename_letters) }

/** New names for many [items] of the folder [dir], shown before they are given. They are made in Rust (renaming.rs). */
@Composable
fun RenameAllDialog(dir: String, items: List<FileItem>, onDismiss: () -> Unit, onRename: (Renaming, RenameRule, Boolean) -> Unit) {
    var way by rememberSaveable { mutableStateOf(Way.COUNT) }
    var pattern by rememberSaveable { mutableStateOf("{name} {n:02}") }
    var start by rememberSaveable { mutableStateOf("1") }
    var find by rememberSaveable { mutableStateOf("") }
    var with by rememberSaveable { mutableStateOf("") }
    var matchCase by rememberSaveable { mutableStateOf(false) }
    var regex by rememberSaveable { mutableStateOf(false) }
    var before by rememberSaveable { mutableStateOf("") }
    var after by rememberSaveable { mutableStateOf("") }
    var case by rememberSaveable { mutableStateOf(LetterCase.LOWER) }
    var whole by rememberSaveable { mutableStateOf(false) }

    val rule = when (way) {
        Way.COUNT -> RenameRule.Pattern(pattern, start.toLongOrNull() ?: 1)
        Way.REPLACE -> RenameRule.Replace(find, with, matchCase, regex)
        Way.ADD -> RenameRule.Around(before, after)
        Way.LETTERS -> RenameRule.Letters(case)
    }
    val names by produceState<Renaming?>(null, dir) {
        // (a folder that is gone has no names to give)
        value = withContext(Dispatchers.IO) { try { Renaming.open(dir, items.map { it.name }) } catch (_: FsException) { null } }
    }
    // what is shown belongs to a rule: the button gives those names and no others
    val preview by produceState<Pair<RenameRule, List<NewName>>?>(null, names, rule, whole) {
        value = names?.let { n -> withContext(Dispatchers.Default) { rule to n.preview(rule, whole) } }
    }
    val new = preview?.second.orEmpty()
    val ready = preview?.first == rule && new.any { it.old != it.new } && new.none { it.problem != null }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_all)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(Way.entries.map { it to stringResource(it.text) }, way) { way = it }
                when (way) {
                    Way.COUNT -> {
                        Field(pattern, R.string.rename_pattern, R.string.rename_pattern_help) { pattern = it }
                        Field(start, R.string.rename_start, number = true) { start = it }
                    }
                    Way.REPLACE -> {
                        Field(find, R.string.rename_find) { find = it }
                        Field(with, R.string.rename_with) { with = it }
                        Check(R.string.rename_match_case, matchCase) { matchCase = it }
                        Check(R.string.rename_regex, regex) { regex = it }
                    }
                    Way.ADD -> {
                        Field(before, R.string.rename_before) { before = it }
                        Field(after, R.string.rename_after) { after = it }
                    }
                    Way.LETTERS -> Choice(
                        listOf(
                            LetterCase.LOWER to stringResource(R.string.rename_lower), LetterCase.UPPER to stringResource(R.string.rename_upper),
                            LetterCase.TITLE to stringResource(R.string.rename_title),
                        ),
                        case,
                    ) { case = it }
                }
                if (way != Way.COUNT) Check(R.string.rename_whole, whole) { whole = it }
                // the ones with a problem first: they are what keeps the button off
                for (n in remember(new) { new.sortedBy { it.problem == null }.take(SHOWN) }) Column {
                    Text(n.old, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text(
                        n.problem ?: n.new, style = MaterialTheme.typography.bodyMedium, maxLines = if (n.problem == null) 1 else 3, overflow = TextOverflow.MiddleEllipsis,
                        color = if (n.problem == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    )
                }
                if (new.size > SHOWN) Text("… ${new.size - SHOWN}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton({ names?.let { onRename(it, rule, whole && way != Way.COUNT) }; onDismiss() }, enabled = ready) { Text(stringResource(R.string.rename)) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

private const val SHOWN = 8

@Composable
fun ConvertDialog(items: List<FileItem>, onDismiss: () -> Unit, onConvert: (ConvertTarget, ConvertOptions) -> Unit) {
    val targets = remember(items) { convertTargets(items.map { it.path }) }
    var target by remember { mutableStateOf(targets.firstOrNull()) }
    var quality by rememberSaveable { mutableStateOf(Quality.HIGH) }
    var side by rememberSaveable { mutableStateOf<Int?>(null) }
    var details by rememberSaveable { mutableStateOf(true) }
    val to = target ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.convert_to)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(targets.map { it to it.label() }, to) { target = it }
                if (to.hasQuality()) {
                    Label(R.string.convert_quality)
                    Choice(
                        listOf(
                            Quality.HIGH to stringResource(R.string.quality_high), Quality.MEDIUM to stringResource(R.string.quality_medium),
                            Quality.SMALL to stringResource(R.string.quality_small),
                        ),
                        quality,
                    ) { quality = it }
                }
                if (to.hasSize()) {
                    Label(R.string.convert_size)
                    Choice(listOf(null to stringResource(R.string.size_original)) + listOf(3840, 1920, 1280).map { it to "$it" }, side) { side = it }
                }
                if (to.hasDetails()) Check(R.string.convert_details, details, R.string.convert_details_about) { details = it }
                Text(stringResource(R.string.convert_beside), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton({ onConvert(to, ConvertOptions(quality, side?.toUInt().takeIf { to.hasSize() }, details)); onDismiss() }) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}
