package com.rustyfiles.android

import android.os.Environment
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.SortColumn
import java.io.File

private enum class Ask { NEW_FOLDER, RENAME, COMPRESS, DELETE_FOREVER }

@Composable
fun BrowserScreen(b: Browser, onLeave: () -> Unit) {
    var ask by remember { mutableStateOf<Ask?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val undo = stringResource(R.string.undo)
    BackHandler { if (!b.back()) onLeave() }

    // where each folder was scrolled to, for the way back
    val lists = remember { HashMap<Place, LazyListState>() }
    val grids = remember { HashMap<Place, LazyGridState>() }

    val note = b.note
    LaunchedEffect(note) {
        if (note == null) return@LaunchedEffect
        val answer = snackbar.showSnackbar(note.text, if (note.undo != null) undo else null, duration = SnackbarDuration.Long)
        if (b.note === note) b.note = null
        if (answer == SnackbarResult.ActionPerformed) note.undo?.invoke()
    }

    Scaffold(
        topBar = {
            Column {
                Bar(b) { ask = it }
                if (b.place is Place.Folder || b.place is Place.InArchive) Crumbs(b)
            }
        },
        bottomBar = { Bottom(b) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (b.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            val place = b.place
            when {
                b.error != null -> Message(b.error!!) { TextButton(b::refresh) { Text(stringResource(R.string.retry)) } }
                place == Place.Home -> Home(b)
                place == Place.Trash -> if (b.trash.isEmpty() && !b.loading) Message(stringResource(R.string.empty_trash_text)) else TrashList(b)
                b.items.isEmpty() -> if (!b.loading && (place !is Place.Search || place.query.isNotBlank())) {
                    Message(stringResource(if (place is Place.Search) R.string.no_hits else R.string.empty_folder))
                }
                b.grid -> Grid(b, grids.getOrPut(place) { LazyGridState() })
                else -> Rows(b, lists.getOrPut(place) { LazyListState() })
            }
        }
    }

    val close = { ask = null }
    when (ask) {
        Ask.NEW_FOLDER -> NameDialog(stringResource(R.string.new_folder), stringResource(R.string.new_folder), 100, close, b::makeFolder)
        Ask.RENAME -> b.selectedItems.singleOrNull()?.let { item ->
            val stem = if (item.isDir || item.ext.isEmpty()) item.name.length else item.name.length - item.ext.length - 1
            NameDialog(stringResource(R.string.rename), item.name, stem, close) { b.giveName(item, it) }
        }
        Ask.COMPRESS -> {
            val items = b.selectedItems
            val start = items.singleOrNull()?.name?.substringBeforeLast('.')?.ifEmpty { null }
                ?: (b.place as? Place.Folder)?.path?.substringAfterLast('/').orEmpty()
            CompressDialog(start, close, b::compress)
        }
        Ask.DELETE_FOREVER -> DeleteDialog(b.selection.size.takeIf { it > 0 } ?: b.trash.size, close, b::deleteForever)
        null -> {}
    }
    val locked by Jobs.locked.collectAsStateWithLifecycle()
    locked?.let { PasswordDialog(it) { Jobs.locked.value = null } }
    val failures by Jobs.failures.collectAsStateWithLifecycle()
    if (failures.isNotEmpty()) FailuresDialog(failures) { Jobs.failures.value = emptyList() }
}

// ---- the bars

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Bar(b: Browser, ask: (Ask) -> Unit) {
    val place = b.place
    if (b.selection.isNotEmpty()) {
        TopAppBar(
            title = { Text(pluralStringResource(R.plurals.selected, b.selection.size, b.selection.size), maxLines = 1) },
            navigationIcon = { Button(R.drawable.ic_x, R.string.clear_selection, b::clearSelection) },
            actions = { SelectionActions(b, ask) },
        )
        return
    }
    TopAppBar(
        title = {
            when (place) {
                is Place.Search -> SearchField(place, b)
                Place.Home -> Text(stringResource(R.string.app_name))
                Place.Trash -> Text(stringResource(R.string.trash))
                else -> Text(crumbs(place, b.names).last().name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        navigationIcon = { if (place != Place.Home) Button(R.drawable.ic_arrow_left, R.string.back) { b.back() } },
        actions = {
            when (place) {
                is Place.Folder -> {
                    Button(R.drawable.ic_search, R.string.search) { b.go(Place.Search(place.path, "")) }
                    Button(R.drawable.ic_folder_plus, R.string.new_folder) { ask(Ask.NEW_FOLDER) }
                    ViewMenu(b)
                }
                is Place.InArchive -> {
                    Button(R.drawable.ic_download, R.string.extract_here) { b.extractHere(place.file) }
                    ViewMenu(b)
                }
                Place.Home -> Button(R.drawable.ic_search, R.string.search) { b.go(Place.Search(Environment.getExternalStorageDirectory().path, "")) }
                Place.Trash -> if (b.trash.isNotEmpty()) TextButton({ ask(Ask.DELETE_FOREVER) }) { Text(stringResource(R.string.empty_trash)) }
                is Place.Search -> {}
            }
        },
    )
}

@Composable
private fun RowScope.SelectionActions(b: Browser, ask: (Ask) -> Unit) {
    val place = b.place
    if (place == Place.Trash) {
        Button(R.drawable.ic_undo_2, R.string.restore, b::restoreSelected)
        Button(R.drawable.ic_trash, R.string.delete_forever) { ask(Ask.DELETE_FOREVER) }
        Button(R.drawable.ic_copy_check, R.string.select_all, b::selectAll)
        return
    }
    if (place is Place.InArchive) {
        Button(R.drawable.ic_download, R.string.extract) { b.take(move = false) }
        Button(R.drawable.ic_copy_check, R.string.select_all, b::selectAll)
        return
    }
    val items = b.selectedItems
    Button(R.drawable.ic_copy, R.string.copy) { b.take(move = false) }
    Button(R.drawable.ic_scissors, R.string.move) { b.take(move = true) }
    Button(R.drawable.ic_trash, R.string.delete, b::delete)
    Menu { close ->
        @Composable
        fun entry(icon: Int, text: Int, onClick: () -> Unit) = MenuEntry(icon, text) { close(); onClick() }
        entry(R.drawable.ic_copy_check, R.string.select_all, b::selectAll)
        if (items.any { !it.isDir }) entry(R.drawable.ic_share_2, R.string.share, b::share)
        if (items.size == 1) entry(R.drawable.ic_pencil, R.string.rename) { ask(Ask.RENAME) }
        // (search results lie in many folders: there is no "here")
        if (place is Place.Folder) {
            entry(R.drawable.ic_archive, R.string.compress) { ask(Ask.COMPRESS) }
            val file = items.singleOrNull()
            if (file != null && !file.isDir && com.rustyfiles.core.isArchive(file.path)) {
                entry(R.drawable.ic_download, R.string.extract_here) { b.extractHere(file.path) }
            }
        }
    }
}

@Composable
private fun ViewMenu(b: Browser) = Menu { close ->
    if (b.grid) MenuEntry(R.drawable.ic_list, R.string.show_as_list) { close(); b.toggleGrid() }
    else MenuEntry(R.drawable.ic_layout_grid, R.string.show_as_grid) { close(); b.toggleGrid() }
    HorizontalDivider()
    Text(stringResource(R.string.sort_by), Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium)
    for ((column, text) in listOf(
        SortColumn.NAME to R.string.sort_name, SortColumn.MODIFIED to R.string.sort_modified,
        SortColumn.SIZE to R.string.sort_size, SortColumn.KIND to R.string.sort_kind,
    )) {
        val mark = if (b.options.column != column) "" else if (b.options.ascending) " ↑" else " ↓"
        DropdownMenuItem({ Text(stringResource(text) + mark) }, { close(); b.sort(column) })
    }
    HorizontalDivider()
    DropdownMenuItem({ Text(stringResource(R.string.show_hidden) + if (b.options.showHidden) " ✓" else "") }, { close(); b.toggleHidden() })
    DropdownMenuItem({ Text(stringResource(R.string.refresh)) }, { close(); b.refresh() })
}

@Composable
private fun Menu(content: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Button(R.drawable.ic_ellipsis, R.string.more) { open = true }
        DropdownMenu(open, { open = false }) { content { open = false } }
    }
}

@Composable
private fun MenuEntry(icon: Int, text: Int, onClick: () -> Unit) =
    DropdownMenuItem({ Text(stringResource(text)) }, onClick, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(20.dp)) })

@Composable
private fun Button(icon: Int, text: Int, onClick: () -> Unit) = IconButton(onClick) { Icon(painterResource(icon), stringResource(text)) }

@Composable
private fun SearchField(place: Place.Search, b: Browser) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (place.query.isEmpty()) focus.requestFocus() }
    // (kept here too: what is typed must not wait for the way through the browser and back)
    var text by remember { mutableStateOf(place.query) }
    TextField(
        text, { text = it; b.go(place.copy(query = it)) }, Modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text(stringResource(R.string.search_hint), maxLines = 1) }, singleLine = true,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}

@Composable
private fun Crumbs(b: Browser) {
    val way = crumbs(b.place, b.names)
    val scroll = rememberScrollState()
    LaunchedEffect(way, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(
        Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        way.forEachIndexed { i, crumb ->
            if (i > 0) Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline)
            Text(
                crumb.name,
                Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = i < way.lastIndex) { b.go(crumb.place) }.padding(8.dp, 12.dp),
                style = MaterialTheme.typography.labelLarge,
                color = if (i == way.lastIndex) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The work that is going on, and what waits to be pasted. */
@Composable
private fun Bottom(b: Browser) {
    val running by Jobs.running.collectAsStateWithLifecycle()
    val clip = b.clip
    if (running.isEmpty() && clip == null) return
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).fillMaxWidth().padding(start = 16.dp, end = 8.dp)) {
            for (job in running) Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "${stringResource(job.title)}  ${job.progress.current.substringAfterLast('/')}",
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    )
                    val fraction = job.fraction
                    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth())
                }
                Button(R.drawable.ic_x, R.string.cancel, job.cancel)
            }
            if (clip != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(pluralStringResource(R.plurals.items, clip.paths.size, clip.paths.size), Modifier.weight(1f))
                TextButton(b::paste, enabled = b.place is Place.Folder) { Text(stringResource(R.string.paste_here)) }
                Button(R.drawable.ic_x, R.string.cancel, b::dropClip)
            }
        }
    }
}

// ---- what is in the middle

@Composable
private fun Message(text: String, below: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        below()
    }
}

@Composable
private fun Home(b: Browser) {
    val context = LocalContext.current
    val top = Environment.getExternalStorageDirectory()
    val places = remember(b.volumes) {
        listOf(
            Triple(R.string.downloads, R.drawable.ic_download, Environment.DIRECTORY_DOWNLOADS),
            Triple(R.string.camera, R.drawable.ic_camera, Environment.DIRECTORY_DCIM),
            Triple(R.string.pictures, R.drawable.ic_image, Environment.DIRECTORY_PICTURES),
            Triple(R.string.documents, R.drawable.ic_file_text, Environment.DIRECTORY_DOCUMENTS),
            Triple(R.string.music, R.drawable.ic_music, Environment.DIRECTORY_MUSIC),
            Triple(R.string.movies, R.drawable.ic_video, Environment.DIRECTORY_MOVIES),
        ).filter { File(top, it.third).isDirectory }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Heading(R.string.storages) }
        items(b.volumes, { it.path }) { v ->
            ListItem(
                headlineContent = { Text(v.name) },
                supportingContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.free_of, Formatter.formatShortFileSize(context, v.free), Formatter.formatShortFileSize(context, v.total)))
                        LinearProgressIndicator({ if (v.total == 0L) 0f else 1f - v.free.toFloat() / v.total }, Modifier.fillMaxWidth(), drawStopIndicator = {})
                    }
                },
                leadingContent = { Lead(if (v.removable) R.drawable.ic_usb else R.drawable.ic_hard_drive) },
                modifier = Modifier.clickable { b.go(Place.Folder(v.path)) },
            )
        }
        item { Heading(R.string.places) }
        items(places, { it.third }) { (text, icon, folder) ->
            ListItem(
                headlineContent = { Text(stringResource(text)) }, leadingContent = { Lead(icon) },
                modifier = Modifier.clickable { b.go(Place.Folder(File(top, folder).path)) },
            )
        }
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.trash)) }, leadingContent = { Lead(R.drawable.ic_trash) },
                modifier = Modifier.clickable { b.go(Place.Trash) },
            )
        }
    }
}

@Composable
private fun Heading(text: Int) =
    Text(stringResource(text), Modifier.padding(16.dp, 16.dp, 16.dp, 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Lead(icon: Int) = Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary)

@Composable
private fun detail(item: FileItem, inSearch: Boolean): String {
    val context = LocalContext.current
    val parts = ArrayList<String>()
    if (!item.isDir) parts += Formatter.formatShortFileSize(context, item.size.toLong())
    if (item.modifiedMs > 0) parts += DateUtils.formatDateTime(context, item.modifiedMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_ALL)
    if (inSearch) parts += item.path.substringBeforeLast('/').substringAfterLast('/')
    return parts.joinToString("  ·  ")
}

/** A tap opens, or selects while something is selected; a long press selects. */
private fun Modifier.pick(b: Browser, key: String, onOpen: () -> Unit) = this
    .semantics { selected = key in b.selection }
    .combinedClickable(onLongClick = { b.toggle(key) }) { if (b.selection.isEmpty()) onOpen() else b.toggle(key) }

@Composable
private fun background(selected: Boolean) = if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent

@Composable
private fun Rows(b: Browser, state: LazyListState) {
    val place = b.place
    LazyColumn(Modifier.fillMaxSize(), state) {
        items(b.items, { it.path }) { item ->
            ListItem(
                headlineContent = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(detail(item, place is Place.Search), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingContent = { Preview(item, place !is Place.InArchive, 24.dp, Modifier.size(40.dp)) },
                colors = ListItemDefaults.colors(containerColor = background(item.path in b.selection)),
                modifier = Modifier.pick(b, item.path) { b.open(item) },
            )
        }
    }
}

@Composable
private fun Grid(b: Browser, state: LazyGridState) {
    val place = b.place
    LazyVerticalGrid(
        GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), state, PaddingValues(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(b.items, { it.path }) { item ->
            Column(
                Modifier.clip(RoundedCornerShape(12.dp)).background(background(item.path in b.selection))
                    .pick(b, item.path) { b.open(item) }.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Preview(item, place !is Place.InArchive, 48.dp, Modifier.fillMaxWidth().aspectRatio(1f))
                Text(
                    item.name, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, minLines = 2, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun TrashList(b: Browser) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(b.trash, { it.key }) { t ->
            ListItem(
                headlineContent = { Text(t.item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    val from = t.item.originalPath.substringBeforeLast('/').removePrefix(t.root).ifEmpty { "/" }
                    val deleted = if (t.item.deletedMs > 0) DateUtils.getRelativeTimeSpanString(t.item.deletedMs).toString() + "  ·  " else ""
                    Text(deleted + from, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                leadingContent = { Icon(painterResource(iconOf(t.item.name, t.item.isDir)), null) },
                colors = ListItemDefaults.colors(containerColor = background(t.key in b.selection)),
                // there is nothing to open in the trash: a tap selects
                modifier = Modifier.pick(b, t.key) { b.toggle(t.key) },
            )
        }
    }
}

private val Browser.names get() = volumes.map { it.path to it.name }
