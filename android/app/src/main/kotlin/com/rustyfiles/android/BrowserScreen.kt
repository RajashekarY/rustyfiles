package com.rustyfiles.android

import android.os.Environment
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.InputChip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.FileKind
import com.rustyfiles.core.SortColumn
import com.rustyfiles.core.convertTargets
import java.io.File

private enum class Ask { NEW_FOLDER, RENAME, RENAME_ALL, CONVERT, COMPRESS, DETAILS, DELETE_FOREVER }

@Composable
fun BrowserScreen(b: Browser, onLeave: () -> Unit) {
    var ask by remember { mutableStateOf<Ask?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val undo = stringResource(R.string.undo)
    BackHandler { if (!b.back()) onLeave() }

    // where each folder was scrolled to, for the way back
    val lists = remember { HashMap<Pair<Tab, Place>, LazyListState>() }
    val grids = remember { HashMap<Pair<Tab, Place>, LazyGridState>() }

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
                if (b.tabs.size > 1) Tabs(b)
                if (b.place is Place.Folder || b.place is Place.InArchive || b.place is Place.Usage) Crumbs(b)
            }
        },
        bottomBar = { Bottom(b) { ask = it } },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (b.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            val place = b.place
            val at = b.tab to place
            when {
                b.error != null -> Message(b.error!!) { TextButton(b::refresh) { Text(stringResource(R.string.retry)) } }
                place == Place.Home -> Home(b)
                place == Place.Ferry -> FerryScreen(b)
                place == Place.Trash -> if (b.trash.isEmpty() && !b.loading) Message(stringResource(R.string.empty_trash_text)) else TrashList(b)
                place == Place.Duplicates -> DuplicateList(b, lists.getOrPut(at) { LazyListState() })
                b.items.isEmpty() -> if (!b.loading && (place !is Place.Search || place.query.isNotBlank())) {
                    Message(stringResource(if (place is Place.Search) R.string.no_hits else R.string.empty_folder))
                }
                place is Place.Usage -> UsageList(b, place, lists.getOrPut(at) { LazyListState() })
                b.grid && place != Place.Largest -> Grid(b, grids.getOrPut(at) { LazyGridState() })
                else -> Rows(b, lists.getOrPut(at) { LazyListState() })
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
        Ask.RENAME_ALL -> (b.place as? Place.Folder)?.let { RenameAllDialog(it.path, b.selectedItems, close, b::giveNames) }
        Ask.CONVERT -> b.selectedItems.takeIf { it.isNotEmpty() }?.let { ConvertDialog(it, close, b::convert) }
        Ask.COMPRESS -> {
            val items = b.selectedItems
            val start = items.singleOrNull()?.name?.substringBeforeLast('.')?.ifEmpty { null }
                ?: (b.place as? Place.Folder)?.path?.substringAfterLast('/').orEmpty()
            CompressDialog(start, close, b::compress)
        }
        Ask.DETAILS -> b.selectedItems.takeIf { it.isNotEmpty() }?.let { DetailsDialog(it, close) }
        Ask.DELETE_FOREVER -> DeleteDialog(b.selection.size.takeIf { it > 0 } ?: b.trash.size, close, b::deleteForever)
        null -> {}
    }
    FerryDialogs()
    val news by FerryHost.news.collectAsStateWithLifecycle()
    LaunchedEffect(news) {
        b.note = Note(news ?: return@LaunchedEffect)
        FerryHost.news.value = null
    }
    val done by Jobs.news.collectAsStateWithLifecycle()
    LaunchedEffect(done) {
        b.note = Note(done ?: return@LaunchedEffect)
        Jobs.news.value = null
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
            actions = {
                if (b.allSelected) TextButton(b::clearSelection) { Text(stringResource(R.string.deselect_all)) }
                else TextButton(b::selectAll) { Text(stringResource(if (place == Place.Duplicates) R.string.select_copies else R.string.select_all)) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        )
        return
    }
    TopAppBar(
        title = {
            // (each tab has a field of its own)
            if (place is Place.Search) key(b.tab) { SearchField(place, b) }
            else Text(titleOf(place, b), maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                Place.Home -> {
                    Button(R.drawable.ic_plus, R.string.new_tab) { b.openTab() }
                    Button(R.drawable.ic_search, R.string.search) { b.go(Place.Search(Environment.getExternalStorageDirectory().path, "")) }
                }
                Place.Duplicates -> {
                    if (b.items.isNotEmpty()) TextButton(b::selectAll) { Text(stringResource(R.string.select_copies)) }
                    if (b.comparing == null) Button(R.drawable.ic_refresh_cw, R.string.refresh, b::compareAgain)
                }
                Place.Trash -> if (b.trash.isNotEmpty()) TextButton({ ask(Ask.DELETE_FOREVER) }) { Text(stringResource(R.string.empty_trash)) }
                is Place.Kind -> ViewMenu(b)
                Place.Ferry -> Button(R.drawable.ic_refresh_cw, R.string.refresh, FerryHost::refresh)
                Place.Recent, Place.Largest -> if (b.items.isNotEmpty()) TextButton(b::selectAll) { Text(stringResource(R.string.select_all)) }
                is Place.Search, is Place.Usage -> {}
            }
        },
    )
}

@Composable
private fun titleOf(place: Place, b: Browser): String = when (place) {
    is Place.Search -> place.query.ifBlank { stringResource(R.string.search) }
    Place.Home -> stringResource(R.string.app_name)
    Place.Trash -> stringResource(R.string.trash)
    Place.Ferry -> stringResource(R.string.ferry)
    Place.Recent -> stringResource(R.string.recent)
    Place.Largest -> stringResource(R.string.largest)
    Place.Duplicates -> stringResource(R.string.duplicates)
    is Place.Kind -> stringResource(nameOf(place.kind))
    is Place.Usage -> stringResource(R.string.usage)
    is Place.Folder, is Place.InArchive -> crumbs(place, b.names).last().name
}

/** The open tabs, while there is more than one. */
@Composable
private fun Tabs(b: Browser) = LazyRow(
    Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).fillMaxWidth(),
    rememberLazyListState().also { state -> LaunchedEffect(b.tab) { state.animateScrollToItem(b.tabs.indexOf(b.tab).coerceAtLeast(0)) } },
    PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    items(b.tabs) { tab ->
        InputChip(
            tab === b.tab, { b.showTab(tab) }, { Text(titleOf(tab.stack.last(), b), Modifier.widthIn(max = 140.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = {
                Icon(painterResource(R.drawable.ic_x), stringResource(R.string.close_tab), Modifier.size(32.dp).clip(CircleShape).clickable(role = Role.Button) { b.closeTab(tab) }.padding(8.dp))
            },
        )
    }
    item { Button(R.drawable.ic_plus, R.string.new_tab) { b.openTab() } }
}

/** What can be done with the selected items: named, and at the bottom, where a thumb reaches. */
@Composable
private fun SelectionActions(b: Browser, ask: (Ask) -> Unit) = Row(Modifier.fillMaxWidth()) {
    val place = b.place
    if (place == Place.Trash) {
        Action(R.drawable.ic_undo_2, R.string.restore, onClick = b::restoreSelected)
        Action(R.drawable.ic_trash, R.string.delete_forever) { ask(Ask.DELETE_FOREVER) }
        return@Row
    }
    if (place is Place.InArchive) {
        Action(R.drawable.ic_download, R.string.extract) { b.take(move = false) }
        return@Row
    }
    val items = b.selectedItems
    Action(R.drawable.ic_copy, R.string.copy) { b.take(move = false) }
    Action(R.drawable.ic_scissors, R.string.move) { b.take(move = true) }
    Action(R.drawable.ic_trash, R.string.delete, onClick = b::delete)
    Action(R.drawable.ic_share_2, R.string.share, items.any { !it.isDir }, b::share)
    Menu(Modifier.weight(1f), { open -> Row { Action(R.drawable.ic_ellipsis, R.string.more, onClick = open) } }) { close ->
        @Composable
        fun entry(icon: Int, text: Int, onClick: () -> Unit) = MenuEntry(icon, text) { close(); onClick() }
        entry(R.drawable.ic_send, R.string.ferry_send_with, b::sendWithFerry)
        val one = items.singleOrNull()
        if (one != null && !one.isDir) entry(R.drawable.ic_external_link, R.string.open_with) { b.openWith(one.path); b.clearSelection() }
        if (one != null && place.isGathered) entry(R.drawable.ic_folder, R.string.show_in_folder) { b.showInFolder(one) }
        if (one != null && one.isDir) entry(R.drawable.ic_plus, R.string.open_in_tab) { b.openTab(Place.Home, Place.Folder(one.path)) }
        if (one != null && one.isDir) entry(R.drawable.ic_star, favouriteText(b, one.path)) { b.toggleFavourite(one.path); b.clearSelection() }
        if (one != null) entry(R.drawable.ic_pencil, R.string.rename) { ask(Ask.RENAME) }
        else if (place is Place.Folder) entry(R.drawable.ic_pencil, R.string.rename_all) { ask(Ask.RENAME_ALL) }
        if (items.none { it.isDir } && remember(items) { convertTargets(items.map { it.path }).isNotEmpty() }) entry(R.drawable.ic_repeat, R.string.convert) { ask(Ask.CONVERT) }
        // (search results lie in many folders: there is no "here")
        if (place is Place.Folder) {
            entry(R.drawable.ic_archive, R.string.compress) { ask(Ask.COMPRESS) }
            if (one != null && !one.isDir && com.rustyfiles.core.isArchive(one.path)) {
                entry(R.drawable.ic_download, R.string.extract_here) { b.extractHere(one.path) }
            }
        }
        entry(R.drawable.ic_info, R.string.details) { ask(Ask.DETAILS) }
    }
}

@Composable
private fun RowScope.Action(icon: Int, text: Int, enabled: Boolean = true, onClick: () -> Unit) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(enabled, role = Role.Button, onClick = onClick)
        .alpha(if (enabled) 1f else 0.38f).padding(vertical = 10.dp),
    Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally,
) {
    Icon(painterResource(icon), null)
    Text(stringResource(text), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private fun favouriteText(b: Browser, path: String) = if (path in b.favourites) R.string.favourite_remove else R.string.favourite_add

@Composable
private fun ViewMenu(b: Browser) = Menu { close ->
    if (b.items.isNotEmpty()) MenuEntry(R.drawable.ic_copy_check, R.string.select_all) { close(); b.selectAll() }
    MenuEntry(R.drawable.ic_plus, R.string.new_tab) { close(); b.openTab() }
    (b.place as? Place.Folder)?.path?.let { MenuEntry(R.drawable.ic_star, favouriteText(b, it)) { close(); b.toggleFavourite(it) } }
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
fun Menu(
    modifier: Modifier = Modifier,
    button: @Composable (open: () -> Unit) -> Unit = { Button(R.drawable.ic_ellipsis, R.string.more, it) },
    content: @Composable (close: () -> Unit) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        button { open = true }
        DropdownMenu(open, { open = false }) { content { open = false } }
    }
}

@Composable
fun MenuEntry(icon: Int, text: Int, onClick: () -> Unit) =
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

/** The work that is going on, what waits to be pasted, and what can be done with the selection. */
@Composable
private fun Bottom(b: Browser, ask: (Ask) -> Unit) {
    val running by Jobs.running.collectAsStateWithLifecycle()
    val clip = b.clip
    val selecting = b.selection.isNotEmpty()
    if (running.isEmpty() && clip == null && !selecting) return
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).fillMaxWidth().padding(start = if (selecting) 8.dp else 16.dp, end = 8.dp)) {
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
            if (selecting) SelectionActions(b, ask)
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
                trailingContent = { Button(R.drawable.ic_chart_pie, R.string.usage) { b.go(Place.Usage(v.path)) } },
                modifier = Modifier.clickable { b.go(Place.Folder(v.path)) },
            )
        }
        item { Kinds(b) }
        for ((place, icon, text) in listOf(
            Triple(Place.Recent, R.drawable.ic_clock, R.string.recent), Triple(Place.Largest, R.drawable.ic_chart_pie, R.string.largest),
            Triple(Place.Duplicates, R.drawable.ic_files, R.string.duplicates), Triple(Place.Ferry, R.drawable.ic_send, R.string.ferry),
        )) item {
            ListItem(headlineContent = { Text(stringResource(text)) }, leadingContent = { Lead(icon) }, modifier = Modifier.clickable { b.go(place) })
        }
        // (a folder on a card that is not in the phone just now comes back with it)
        val favourites = b.favourites.filter { File(it).isDirectory }
        if (favourites.isNotEmpty()) item { Heading(R.string.favourites) }
        items(favourites, { "f$it" }) { path ->
            ListItem(
                headlineContent = { Text(path.substringAfterLast('/')) },
                supportingContent = { Text(crumbs(Place.Folder(path), b.names).dropLast(1).joinToString(" / ") { it.name }, maxLines = 1, overflow = TextOverflow.StartEllipsis) },
                leadingContent = { Lead(R.drawable.ic_star) }, modifier = Modifier.clickable { b.go(Place.Folder(path)) },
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

private fun nameOf(kind: FileKind) = when (kind) {
    FileKind.IMAGE -> R.string.images
    FileKind.VIDEO -> R.string.videos
    FileKind.AUDIO -> R.string.audio
    FileKind.ARCHIVE -> R.string.archives
    FileKind.APP -> R.string.apps
    // (the start screen has none for the others)
    else -> R.string.documents
}

/** The files of the whole device by their kind. */
@Composable
private fun Kinds(b: Browser) {
    val context = LocalContext.current
    val kinds = listOf(FileKind.IMAGE, FileKind.VIDEO, FileKind.AUDIO, FileKind.DOCUMENT, FileKind.ARCHIVE, FileKind.APP)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in kinds.chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in row) Surface({ b.go(Place.Kind(kind)) }, Modifier.weight(1f), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Lead(iconOf(kind, false))
                    Text(stringResource(nameOf(kind)), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    val size = b.kinds[kind]?.let { Formatter.formatShortFileSize(context, it.bytes.toLong()) }
                    Text(size ?: if (b.kinds.isEmpty()) "…" else "–", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** A folder by what takes the space in it, each with its part of the whole. */
@Composable
private fun UsageList(b: Browser, place: Place.Usage, state: LazyListState) {
    val context = LocalContext.current
    val volume = b.volumes.find { it.path == place.path }
    val here = b.items.sumOf { it.size.toLong() }
    val whole = (volume?.let { it.total - it.free } ?: here).coerceAtLeast(1)
    @Composable
    fun row(name: String, size: Long, modifier: Modifier, key: String? = null, lead: @Composable () -> Unit) = ListItem(
        headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
        supportingContent = { LinearProgressIndicator({ (size.toFloat() / whole).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 6.dp), drawStopIndicator = {}) },
        leadingContent = lead,
        trailingContent = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(Formatter.formatShortFileSize(context, size))
                if (key != null) Mark(b, key)
            }
        },
        colors = rowColors(key in b.selection), modifier = modifier,
    )
    LazyColumn(Modifier.fillMaxSize(), state) {
        items(b.items, { it.path }) { item ->
            row(item.name, item.size.toLong(), Modifier.pick(b, item.path) { b.open(item) }, item.path) {
                Preview(item, true, 24.dp, Modifier.size(40.dp), item.path in b.selection)
            }
        }
        // what no app can look into: the system, the apps and their own folders
        if (volume != null && whole > here) item { row(stringResource(R.string.usage_rest), whole - here, Modifier) { Box(Modifier.size(40.dp), Alignment.Center) { Lead(R.drawable.ic_package) } } }
    }
}

/** Files with the same content, a heading over each group. */
@Composable
private fun DuplicateList(b: Browser, state: LazyListState) {
    val context = LocalContext.current
    val progress = b.comparing
    if (progress != null) {
        val (done, total) = progress.doneBytes.toLong() to progress.totalBytes.toLong()
        Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
            Text(stringResource(R.string.comparing), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            LinearProgressIndicator({ if (total == 0L) 0f else (done.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            Text(stringResource(R.string.of, Formatter.formatShortFileSize(context, done), Formatter.formatShortFileSize(context, total)), style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    if (b.duplicates.isEmpty()) return if (b.loading) Unit else Message(stringResource(R.string.no_duplicates))
    val wasted = remember(b.duplicates) { b.duplicates.sumOf { it.files[0].size.toLong() * (it.files.size - 1) } }
    LazyColumn(Modifier.fillMaxSize(), state) {
        item { Text(stringResource(R.string.duplicates_about, Formatter.formatShortFileSize(context, wasted)), Modifier.padding(16.dp, 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        for (group in b.duplicates) {
            val files = group.files
            item("group ${files[0].path}", "group") {
                val none = files.all { it.path in b.selection }
                Text(
                    if (none) stringResource(R.string.duplicates_all) else pluralStringResource(R.plurals.same_files, files.size, files.size, Formatter.formatShortFileSize(context, files[0].size.toLong())),
                    Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleSmall,
                    color = if (none) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            items(files, { it.path }, { "file" }) { item ->
                val folder = crumbs(Place.Folder(item.path.substringBeforeLast('/')), b.names).joinToString(" / ") { it.name }
                FileRow(b, item, if (item === files[0]) stringResource(R.string.oldest, folder) else folder)
            }
        }
    }
}

@Composable
fun Heading(text: Int) =
    Text(stringResource(text), Modifier.padding(16.dp, 16.dp, 16.dp, 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

@Composable
fun Lead(icon: Int) = Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary)

@Composable
private fun detail(item: FileItem, gathered: Boolean): String {
    val context = LocalContext.current
    val parts = ArrayList<String>()
    if (!item.isDir) parts += Formatter.formatShortFileSize(context, item.size.toLong())
    if (item.modifiedMs > 0) parts += DateUtils.formatDateTime(context, item.modifiedMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_ALL)
    if (gathered) parts += item.path.substringBeforeLast('/').substringAfterLast('/')
    return parts.joinToString("  ·  ")
}

/** A tap opens, or selects while something is selected; a long press selects. */
private fun Modifier.pick(b: Browser, key: String, onOpen: () -> Unit) = this
    .semantics { selected = key in b.selection }
    .combinedClickable(onLongClick = { b.toggle(key) }) { if (b.selection.isEmpty()) onOpen() else b.toggle(key) }

@Composable
private fun background(selected: Boolean) = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent

@Composable
private fun rowColors(selected: Boolean) = if (!selected) ListItemDefaults.colors(containerColor = Color.Transparent) else {
    val on = MaterialTheme.colorScheme.onPrimaryContainer
    ListItemDefaults.colors(containerColor = background(true), headlineColor = on, supportingColor = on, leadingIconColor = on, trailingIconColor = on)
}

/** The tick of a selected item, the empty circle of the others: the colour alone does not tell everyone. Only while selecting. */
@Composable
private fun Mark(b: Browser, key: String, modifier: Modifier = Modifier) {
    if (b.selection.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val on = key in b.selection
    Box(
        modifier.size(24.dp).clip(CircleShape).background(if (on) colors.primary else colors.surface.copy(alpha = 0.7f))
            .border(2.dp, if (on) colors.primary else colors.outline, CircleShape),
        Alignment.Center,
    ) { if (on) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp), tint = colors.onPrimary) }
}

@Composable
private fun Rows(b: Browser, state: LazyListState) {
    val place = b.place
    LazyColumn(Modifier.fillMaxSize(), state) {
        items(b.items, { it.path }) { item -> FileRow(b, item, detail(item, place.isGathered)) }
    }
}

@Composable
private fun FileRow(b: Browser, item: FileItem, detail: String) = ListItem(
    headlineContent = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    supportingContent = { Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    leadingContent = { Preview(item, b.place !is Place.InArchive, 24.dp, Modifier.size(40.dp), item.path in b.selection) },
    trailingContent = if (b.selection.isEmpty()) null else ({ Mark(b, item.path) }),
    colors = rowColors(item.path in b.selection),
    modifier = Modifier.pick(b, item.path) { b.open(item) },
)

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
                Box {
                    Preview(item, place !is Place.InArchive, 48.dp, Modifier.fillMaxWidth().aspectRatio(1f), item.path in b.selection)
                    Mark(b, item.path, Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
                Text(
                    item.name, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, minLines = 2, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                    color = if (item.path in b.selection) MaterialTheme.colorScheme.onPrimaryContainer else Color.Unspecified,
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
                leadingContent = { Icon(painterResource(iconOf(t.item.kind, t.item.isDir)), null) },
                trailingContent = if (b.selection.isEmpty()) null else ({ Mark(b, t.key) }),
                colors = rowColors(t.key in b.selection),
                // there is nothing to open in the trash: a tap selects
                modifier = Modifier.pick(b, t.key) { b.toggle(t.key) },
            )
        }
    }
}

private val Browser.names get() = volumes.map { it.path to it.name }
