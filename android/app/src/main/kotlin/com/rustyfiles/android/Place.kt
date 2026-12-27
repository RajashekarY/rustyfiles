package com.rustyfiles.android

import com.rustyfiles.core.FileKind

/** Where the browser is. */
sealed interface Place {
    data object Home : Place

    data class Folder(val path: String) : Place

    /** The folder [inner] ("" for the top) in the archive [file]. */
    data class InArchive(val file: String, val inner: String, val password: String?) : Place

    data class Search(val root: String, val query: String) : Place

    data object Trash : Place

    /** The devices nearby. */
    data object Ferry : Place

    data object Recent : Place

    data object Largest : Place

    /** Files with the same content. */
    data object Duplicates : Place

    data class Kind(val kind: FileKind) : Place

    /** The folder [path] by what takes the space in it. */
    data class Usage(val path: String) : Place

    /** Its files come from many folders. */
    val isGathered get() = this is Search || this is Kind || this == Recent || this == Largest || this == Duplicates

    /** What is shown comes from the scan of the storages. */
    val isScanned get() = this is Kind || this == Recent || this == Largest || this is Usage
}

data class Crumb(val name: String, val place: Place)

private fun String.last() = substringAfterLast('/')

/** The way to [place], from the storage down; [volumes] are the storages' paths and names. */
fun crumbs(place: Place, volumes: List<Pair<String, String>>): List<Crumb> = when (place) {
    is Place.Folder -> folders(place.path, volumes) { Place.Folder(it) }
    is Place.Usage -> folders(place.path, volumes) { Place.Usage(it) }
    is Place.InArchive -> crumbs(Place.Folder(place.file.substringBeforeLast('/')), volumes) +
        below(place.inner, Crumb(place.file.last(), place.copy(inner = ""))) { place.copy(inner = it) }
    is Place.Search -> crumbs(Place.Folder(place.root), volumes)
    Place.Home, Place.Trash, Place.Ferry, Place.Recent, Place.Largest, Place.Duplicates, is Place.Kind -> emptyList()
}

private fun folders(at: String, volumes: List<Pair<String, String>>, place: (String) -> Place): List<Crumb> {
    val (root, name) = volumes.filter { (path, _) -> at == path || at.startsWith("$path/") }.maxByOrNull { it.first.length }
        ?: return listOf(Crumb(at.last(), place(at)))
    return below(at.removePrefix(root), Crumb(name, place(root))) { place("$root/$it") }
}

private fun below(path: String, top: Crumb, place: (String) -> Place): List<Crumb> {
    val names = path.split('/').filter { it.isNotEmpty() }
    return listOf(top) + names.indices.map { Crumb(names[it], place(names.take(it + 1).joinToString("/"))) }
}
