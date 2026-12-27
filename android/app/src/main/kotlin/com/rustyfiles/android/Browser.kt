package com.rustyfiles.android

import android.app.Application
import android.content.Context
import android.media.MediaScannerConnection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rustyfiles.core.Archive
import com.rustyfiles.core.ArchiveException
import com.rustyfiles.core.ArchiveFormat
import com.rustyfiles.core.ConvertOptions
import com.rustyfiles.core.ConvertTarget
import com.rustyfiles.core.DuplicateGroup
import com.rustyfiles.core.Duplicates
import com.rustyfiles.core.Failure
import com.rustyfiles.core.FerryPeer
import com.rustyfiles.core.FileItem
import com.rustyfiles.core.FileKind
import com.rustyfiles.core.FsException
import com.rustyfiles.core.JobOutcome
import com.rustyfiles.core.JobProgress
import com.rustyfiles.core.KindTotal
import com.rustyfiles.core.ListOptions
import com.rustyfiles.core.NamePair
import com.rustyfiles.core.RenameRule
import com.rustyfiles.core.Renamed
import com.rustyfiles.core.Renaming
import com.rustyfiles.core.Scan
import com.rustyfiles.core.SearchJob
import com.rustyfiles.core.SortColumn
import com.rustyfiles.core.TrashItem
import com.rustyfiles.core.createFolder
import com.rustyfiles.core.isArchive
import com.rustyfiles.core.listFolder
import com.rustyfiles.core.rename
import com.rustyfiles.core.renameAll
import com.rustyfiles.core.startCompress
import com.rustyfiles.core.startConvert
import com.rustyfiles.core.startCopy
import com.rustyfiles.core.startExtract
import com.rustyfiles.core.startMove
import com.rustyfiles.core.startTrashDelete
import com.rustyfiles.core.trashItems
import com.rustyfiles.core.trashPut
import com.rustyfiles.core.trashRestore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** What is on its way to another folder, until it is pasted. */
sealed interface Clip {
    val paths: List<String>

    data class Files(override val paths: List<String>, val move: Boolean) : Clip

    data class Members(val archive: String, val password: String?, override val paths: List<String>) : Clip
}

/** An item in the trash and the storage it is in the trash of. */
data class Trashed(val root: String, val item: TrashItem)

/** What the viewer shows: [items] to go through, starting at [start]. [onDisk]: not taken out of an archive. */
class Viewing(val items: List<FileItem>, val start: Int, val onDisk: Boolean)

/** A way through the folders with its own way back. */
class Tab(vararg places: Place) {
    val stack = mutableStateListOf(*places)
}

/** A line at the bottom of the screen; [undo] is offered with it. */
class Note(val text: String, val undo: (() -> Unit)? = null)

class Browser(app: Application) : AndroidViewModel(app) {
    private val context: Context get() = getApplication()
    private val settings = app.getSharedPreferences("browser", Context.MODE_PRIVATE)

    val tabs = mutableStateListOf(Tab(Place.Home))
    var tab by mutableStateOf(tabs.first())
        private set
    private val stack get() = tab.stack
    val place get() = stack.last()

    var volumes by mutableStateOf(emptyList<Volume>())
        private set
    var items by mutableStateOf(emptyList<FileItem>())
        private set
    var trash by mutableStateOf(emptyList<Trashed>())
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Paths; in the trash, ids. */
    var selection by mutableStateOf(emptySet<String>())
        private set
    var clip by mutableStateOf<Clip?>(null)
        private set
    var note by mutableStateOf<Note?>(null)

    var options by mutableStateOf(
        ListOptions(
            column = SortColumn.entries.getOrElse(settings.getInt("sort", 0)) { SortColumn.NAME },
            ascending = settings.getBoolean("ascending", true),
            showHidden = settings.getBoolean("hidden", false),
        ),
    )
        private set
    var grid by mutableStateOf(settings.getBoolean("grid", false))
        private set

    var viewing by mutableStateOf<Viewing?>(null)

    /** Folders on the start screen, in the order they were added. */
    var favourites by mutableStateOf(JSONArray(settings.getString("favourites", "[]")).let { a -> List(a.length()) { a.getString(it) } })
        private set
    var kinds by mutableStateOf(emptyMap<FileKind, KindTotal>())
        private set

    var duplicates by mutableStateOf(emptyList<DuplicateGroup>())
        private set

    /** How far the files are compared, while they are. */
    var comparing by mutableStateOf<JobProgress?>(null)
        private set
    private var comparison: Duplicates? = null

    private val scan = MutableStateFlow<Scan?>(null)
    private var scanJob: Job? = null
    private var scannedAt = 0L

    /** Something was changed since the scan: it may name files that are gone. */
    private var scanIsOld = false

    private var loadingJob: Job? = null

    /** The archive that is open, so that going through its folders does not read it again. */
    private var archive: Triple<String, String?, Archive>? = null

    init {
        viewModelScope.launch { Jobs.ended.drop(1).collect { changed() } }
    }

    // ---- going around

    fun go(to: Place) {
        // one step back leaves the search, however many letters were typed
        if (place is Place.Search && to is Place.Search) stack[stack.lastIndex] = to else stack += to
        show()
    }

    fun openTab(vararg places: Place = arrayOf(Place.Home)) {
        val new = Tab(*places)
        tabs.add(tabs.indexOf(tab) + 1, new)
        showTab(new)
    }

    fun showTab(to: Tab) {
        if (to === tab) return
        tab = to
        show()
    }

    fun closeTab(which: Tab) {
        if (tabs.size == 1) return
        val at = tabs.indexOf(which)
        tabs.removeAt(at)
        if (which === tab) showTab(tabs[(at - 1).coerceAtLeast(0)])
    }

    /** False at the start of the only tab: the app closes. */
    fun back(): Boolean {
        if (selection.isNotEmpty()) {
            selection = emptySet()
            return true
        }
        if (stack.size == 1) return (tabs.size > 1).also { if (it) closeTab(tab) }
        stack.removeAt(stack.lastIndex)
        show()
        return true
    }

    private fun show() {
        selection = emptySet()
        outgoing = emptyList()
        if (place !is Place.InArchive) viewModelScope.launch { forgetOpened() }
        items = emptyList()
        trash = emptyList()
        duplicates = emptyList()
        comparing = null
        refresh()
    }

    /** The app is on the screen again: other apps may have changed files meanwhile. */
    fun resume() {
        refresh()
        if (System.currentTimeMillis() - scannedAt > 60_000) rescan()
    }

    /** Files were changed here. */
    private fun changed() {
        scanIsOld = true
        refresh()
        rescan()
    }

    private fun rescan() {
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            // (many small changes one after the other are one scan)
            if (scan.value != null) delay(500)
            val roots = withContext(Dispatchers.IO) { Storage.volumes(context) }.map { it.path }
            val new = Scan.start(roots)
            try {
                while (!new.isDone()) delay(100)
            } catch (e: CancellationException) {
                new.cancel()
                throw e
            }
            kinds = withContext(Dispatchers.Default) { new.kinds() }.associateBy { it.kind }
            scan.value = new
            scannedAt = System.currentTimeMillis()
            scanIsOld = false
            if (place.isScanned) refresh()
        }
    }

    private suspend fun gathered(kind: FileKind?, order: ListOptions, limit: UInt): List<FileItem> {
        val scan = scan.filterNotNull().first()
        return withContext(Dispatchers.IO) { scan.files(kind, order, limit).let { all -> if (scanIsOld) all.filter { File(it.path).exists() } else all } }
    }

    fun refresh() {
        loadingJob?.cancel()
        val here = place
        loadingJob = viewModelScope.launch {
            error = null
            // (a quick folder does not flash a spinner)
            val spinner = launch {
                delay(200)
                loading = true
            }
            try {
                volumes = withContext(Dispatchers.IO) { Storage.volumes(context) }
                when (here) {
                    Place.Home, Place.Ferry -> {}
                    is Place.Folder -> items = withContext(Dispatchers.IO) { listFolder(here.path, options) }
                    is Place.InArchive -> items = withContext(Dispatchers.IO) { opened(here).folder(here.inner, options) }
                    is Place.Search -> search(here)
                    Place.Recent -> items = gathered(null, ListOptions(SortColumn.MODIFIED, false, false), 300u)
                    Place.Largest -> items = gathered(null, ListOptions(SortColumn.SIZE, false, false), 200u)
                    is Place.Kind -> items = gathered(here.kind, options, 20_000u)
                    Place.Duplicates -> {
                        val compared = compared()
                        duplicates = withContext(Dispatchers.IO) { compared.groups() }
                        items = duplicates.flatMap { it.files }
                    }
                    is Place.Usage -> {
                        val scan = scan.filterNotNull().first()
                        items = withContext(Dispatchers.IO) { scan.usage(here.path) }
                    }
                    Place.Trash -> trash = withContext(Dispatchers.IO) {
                        volumes.flatMap { v -> trashItems(v.path).map { Trashed(v.path, it) } }.sortedByDescending { it.item.deletedMs }
                    }
                }
                val there = if (here == Place.Trash) trash.map { it.key } else items.map { it.path }
                if (selection.isNotEmpty()) selection = selection intersect there.toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ArchiveException.PasswordNeeded) {
                here as Place.InArchive
                Jobs.locked.value = Locked(File(here.file).name, wrong = here.password != null) { password ->
                    if (place == here) {
                        stack[stack.lastIndex] = here.copy(password = password)
                        refresh()
                    }
                }
            } catch (e: Exception) {
                items = emptyList()
                error = textOf(e)
            } finally {
                spinner.cancel()
                loading = false
            }
        }
    }

    /** The comparison reads a lot: it goes on when the user leaves the page, and is there when they come back. */
    private suspend fun compared(): Duplicates {
        val it = comparison ?: Duplicates.start(scan.filterNotNull().first()).also { new -> comparison = new }
        while (!it.isDone()) {
            comparing = it.progress()
            delay(150)
        }
        comparing = null
        return it
    }

    /** Also what has come since the last time. */
    fun compareAgain() {
        comparison?.cancel()
        comparison = null
        scan.value = null
        rescan()
        show()
    }

    override fun onCleared() {
        comparison?.cancel()
    }

    private fun opened(at: Place.InArchive): Archive {
        archive?.let { (file, password, open) -> if (file == at.file && password == at.password) return open }
        return Archive.open(at.file, at.password).also { archive = Triple(at.file, at.password, it) }
    }

    private suspend fun search(at: Place.Search) {
        // (while the text is still being typed, no walk of the whole storage for each letter)
        delay(250)
        val job = SearchJob.start(at.root, at.query, options.showHidden)
        try {
            do {
                val done = job.isDone()
                items = withContext(Dispatchers.Default) { job.hits().sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() })) }
                if (!done) delay(300)
            } while (!done)
        } finally {
            job.cancel()
        }
    }

    fun sort(column: SortColumn) {
        // the first tap on a column: names from A, the newest and the biggest first
        val ascending = if (column == options.column) !options.ascending else column == SortColumn.NAME || column == SortColumn.KIND
        set(options.copy(column = column, ascending = ascending))
    }

    fun toggleHidden() = set(options.copy(showHidden = !options.showHidden))

    private fun set(new: ListOptions) {
        options = new
        settings.edit {
            putInt("sort", new.column.ordinal)
            putBoolean("ascending", new.ascending)
            putBoolean("hidden", new.showHidden)
        }
        refresh()
    }

    fun toggleGrid() {
        grid = !grid
        settings.edit { putBoolean("grid", grid) }
    }

    // ---- Ferry

    /** What was chosen to be sent, until a device is. */
    var outgoing by mutableStateOf(emptyList<String>())
        private set

    fun sendWithFerry() {
        val paths = selection.toList()
        go(Place.Ferry)
        outgoing = paths
    }

    fun sendTo(peer: FerryPeer) {
        FerryHost.send(peer, outgoing)
        outgoing = emptyList()
    }

    // ---- the items

    fun open(item: FileItem) {
        val here = place
        when {
            here is Place.InArchive && item.isDir -> go(here.copy(inner = item.path))
            here is Place.InArchive -> openMember(here, item)
            item.isDir && here is Place.Usage -> go(if (item.name == TRASH) Place.Trash else Place.Usage(item.path))
            item.isDir -> go(Place.Folder(item.path))
            isArchive(item.path) -> go(Place.InArchive(item.path, "", null))
            else -> show(item, items, onDisk = true)
        }
    }

    /** Shows the file in the app if it can, else opens it in another one. */
    private fun show(item: FileItem, among: List<FileItem>, onDisk: Boolean) {
        val with = when (item.kind) {
            FileKind.IMAGE, FileKind.VIDEO -> among.filter { !it.isDir && (it.kind == FileKind.IMAGE || it.kind == FileKind.VIDEO) }
            FileKind.AUDIO -> among.filter { !it.isDir && it.kind == FileKind.AUDIO }
            else -> if (isText(item)) listOf(item) else return told(Storage.open(context, item.path))
        }
        viewing = Viewing(with, with.indexOfFirst { it.path == item.path }.coerceAtLeast(0), onDisk)
    }

    private fun told(opened: Boolean) {
        if (!opened) note = Note(context.getString(R.string.error_no_app))
    }

    fun openWith(path: String) = told(Storage.openWith(context, path))

    fun showInFolder(item: FileItem) = go(Place.Folder(item.path.substringBeforeLast('/')))

    fun toggleFavourite(path: String) = keep(if (path in favourites) favourites - path else favourites + path)

    private fun keep(new: List<String>) {
        favourites = new
        settings.edit { putString("favourites", JSONArray(new).toString()) }
    }

    /** What was taken out of an archive to be looked at does not stay on the disk: the archive may be locked for a reason. */
    private suspend fun forgetOpened() = withContext(Dispatchers.IO) { File(context.cacheDir, App.OPENED).deleteRecursively() }

    /** Another app can only open a file: the member is written into the cache first. */
    private fun openMember(at: Place.InArchive, item: FileItem) {
        viewModelScope.launch {
            forgetOpened()
            val dir = File(context.cacheDir, "${App.OPENED}/${UUID.randomUUID()}")
            // the limit the desktop app has for what it unpacks by itself
            val job = startExtract(at.file, at.password, listOf(item.path), dir.path, (1uL shl 30))
            loading = true
            try {
                while (job.outcome() == null) delay(50)
            } finally {
                job.cancel()
                loading = false
            }
            when (val outcome = job.outcome()) {
                is JobOutcome.Finished -> when {
                    outcome.failures.isNotEmpty() -> Jobs.failures.update { it + outcome.failures }
                    // (only this one: an archive can have others written beside it, whose names differ in case alone)
                    else -> File(dir, item.path).let {
                        val written = item.copy(path = it.path)
                        if (it.isFile) show(written, listOf(written), onDisk = false) else note = Note(context.getString(R.string.cannot_show))
                    }
                }
                is JobOutcome.PasswordNeeded -> Jobs.locked.value = Locked(File(at.file).name, wrong = at.password != null) { password ->
                    // the folder was listed without it; from here on it is known
                    val unlocked = at.copy(password = password)
                    if (place == at) stack[stack.lastIndex] = unlocked
                    openMember(unlocked, item)
                }
                else -> {}
            }
        }
    }

    fun toggle(key: String) {
        selection = if (key in selection) selection - key else selection + key
    }

    /** What "select all" takes. Of files that are the same one always stays. */
    private val keys get() = when (place) {
        Place.Trash -> trash.map { it.key }
        Place.Duplicates -> duplicates.flatMap { it.files.drop(1) }.map { it.path }
        else -> items.map { it.path }
    }

    val allSelected get() = selection.size == keys.size

    fun selectAll() {
        selection = keys.toSet()
    }

    fun clearSelection() {
        selection = emptySet()
    }

    val selectedItems get() = items.filter { it.path in selection }

    fun take(move: Boolean) {
        val here = place
        val paths = selection.toList()
        clip = if (here is Place.InArchive) Clip.Members(here.file, here.password, paths) else Clip.Files(paths, move)
        selection = emptySet()
    }

    fun dropClip() {
        clip = null
    }

    fun paste() {
        val dest = (place as? Place.Folder)?.path ?: return
        when (val c = clip ?: return) {
            is Clip.Files ->
                if (c.move) Jobs.start(context, R.string.job_move) { startMove(c.paths, dest) }
                else Jobs.start(context, R.string.job_copy) { startCopy(c.paths, dest) }
            is Clip.Members ->
                Jobs.start(context, R.string.job_extract, File(c.archive).name, c.password) { startExtract(c.archive, it, c.paths, dest, Storage.roomIn(dest)) }
        }
        clip = null
    }

    fun extractHere(file: String) {
        selection = emptySet()
        Jobs.start(context, R.string.job_extract, File(file).name, null) {
            val dest = file.substringBeforeLast('/')
            startExtract(file, it, emptyList(), dest, Storage.roomIn(dest))
        }
    }

    fun compress(name: String, format: ArchiveFormat, password: String?) {
        val paths = selection.toList()
        val dest = (place as? Place.Folder)?.path ?: return
        selection = emptySet()
        Jobs.start(context, R.string.job_compress) { startCompress(paths, dest, name, format, password) }
    }

    fun convert(target: ConvertTarget, options: ConvertOptions) {
        val paths = selection.toList()
        selection = emptySet()
        Jobs.start(context, R.string.job_convert) { startConvert(paths, target, options) }
    }

    fun share() {
        share(selectedItems.filter { !it.isDir }.map { it.path })
        selection = emptySet()
    }

    fun share(files: List<String>) {
        if (files.isNotEmpty()) told(Storage.share(context, files))
    }

    /** Null when it is done, or what to tell the user in the dialog, which stays open. */
    suspend fun makeFolder(name: String): String? = attempt { createFolder((place as Place.Folder).path, name) }

    suspend fun giveName(item: FileItem, name: String): String? =
        attempt {
            val new = rename(item.path, name)
            tellSystem(listOf(item.path, new))
            follow(item.path, new)
        }.also { if (it == null) selection = emptySet() }

    /** A favourite stays one under its new name. */
    private fun follow(old: String, new: String) {
        if (favourites.any { it == old || it.startsWith("$old/") }) keep(favourites.map { if (it == old || it.startsWith("$old/")) new + it.removePrefix(old) else it })
    }

    fun giveNames(names: Renaming, rule: RenameRule, whole: Boolean) {
        val dir = (place as Place.Folder).path
        selection = emptySet()
        renamed(dir, undo = true) { names.apply(rule, whole) }
    }

    private fun renamed(dir: String, undo: Boolean, work: () -> Renamed) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { work() }
            for (it in result.done) follow("$dir/${it.from}", "$dir/${it.to}")
            tellSystem(result.done.flatMap { listOf("$dir/${it.from}", "$dir/${it.to}") })
            Jobs.failures.update { it + result.failures }
            val count = result.done.size
            val back = result.done.map { NamePair(it.to, it.from) }
            if (count > 0) note = Note(context.resources.getQuantityString(R.plurals.renamed, count, count), if (undo) ({ renamed(dir, undo = false) { renameAll(dir, back) } }) else null)
            changed()
        }
    }

    private suspend fun attempt(work: () -> Unit): String? =
        try {
            withContext(Dispatchers.IO) { work() }
            changed()
            null
        } catch (e: FsException) {
            textOf(e)
        }

    /** For the gallery and the like, which look into a list of the system's and not at the disk. */
    private fun tellSystem(paths: List<String>) = MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)

    // ---- the trash

    fun delete() {
        val paths = selection.toList()
        selection = emptySet()
        delete(paths)
    }

    fun delete(paths: List<String>) {
        viewModelScope.launch {
            // search results can lie on any storage
            val byRoot = paths.groupBy { p -> volumes.map { it.path }.filter { p.startsWith("$it/") }.maxByOrNull { it.length } }
            val done = ArrayList<Pair<String, List<String>>>()
            val failed = ArrayList<Failure>()
            withContext(Dispatchers.IO) {
                for ((root, items) in byRoot) {
                    try {
                        val result = trashPut(root ?: throw FsException.Other("", context.getString(R.string.error_storage)), items)
                        done += root to result.done
                        failed += result.failures
                    } catch (_: FsException) {
                        failed += items.map { Failure(it, context.getString(R.string.error_storage)) }
                    }
                }
                tellSystem(paths)
            }
            Jobs.failures.update { it + failed }
            val count = done.sumOf { it.second.size }
            if (count > 0) note = Note(context.resources.getQuantityString(R.plurals.trashed, count, count)) { restore(done) }
            changed()
        }
    }

    fun restoreSelected() {
        val chosen = trash.filter { it.key in selection }.groupBy({ it.root }, { it.item.id }).toList()
        selection = emptySet()
        restore(chosen)
    }

    private fun restore(ids: List<Pair<String, List<String>>>) {
        viewModelScope.launch {
            val results = withContext(Dispatchers.IO) { ids.map { (root, list) -> trashRestore(root, list) } }
            val done = results.flatMap { it.done }
            tellSystem(done)
            Jobs.failures.update { it + results.flatMap { r -> r.failures } }
            if (done.isNotEmpty()) note = Note(context.resources.getQuantityString(R.plurals.restored, done.size, done.size))
            changed()
        }
    }

    /** What is selected in the trash, or all of it. */
    fun deleteForever() {
        val chosen = trash.filter { selection.isEmpty() || it.key in selection }.groupBy({ it.root }, { it.item.id })
        selection = emptySet()
        for ((root, ids) in chosen) Jobs.start(context, R.string.job_delete) { startTrashDelete(root, ids) }
    }

    private fun textOf(e: Exception): String = when (e) {
        is FsException.NotFound -> context.getString(R.string.error_not_found)
        is FsException.PermissionDenied -> context.getString(R.string.error_permission)
        is FsException.Exists -> context.getString(R.string.error_exists)
        is FsException.InvalidName -> e.detail
        is FsException.Other -> e.detail
        is ArchiveException.Failed -> e.detail
        else -> e.message ?: e.toString()
    }
}

/** The trash's folder at the top of a storage (rf-mobile's trash.rs). */
private const val TRASH = ".rustyfiles-trash"

private fun isText(item: FileItem) = item.kind == FileKind.CODE || item.ext in setOf("txt", "md", "log", "csv")

/** Two storages can have used the same id. */
val Trashed.key get() = "$root|${item.id}"
