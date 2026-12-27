package com.rustyfiles.android

/** Where the browser is. */
sealed interface Place {
    data object Home : Place

    data class Folder(val path: String) : Place

    /** The folder [inner] ("" for the top) in the archive [file]. */
    data class InArchive(val file: String, val inner: String, val password: String?) : Place

    data class Search(val root: String, val query: String) : Place

    data object Trash : Place
}

data class Crumb(val name: String, val place: Place)

private fun String.last() = substringAfterLast('/')

/** The way to [place], from the storage down; [volumes] are the storages' paths and names. */
fun crumbs(place: Place, volumes: List<Pair<String, String>>): List<Crumb> = when (place) {
    is Place.Folder -> {
        val root = volumes.filter { (path, _) -> place.path == path || place.path.startsWith("$path/") }.maxByOrNull { it.first.length }
        if (root == null) listOf(Crumb(place.path.last(), place))
        else below(place.path.removePrefix(root.first), Crumb(root.second, Place.Folder(root.first))) { Place.Folder(root.first + "/" + it) }
    }
    is Place.InArchive -> crumbs(Place.Folder(place.file.substringBeforeLast('/')), volumes) +
        below(place.inner, Crumb(place.file.last(), place.copy(inner = ""))) { place.copy(inner = it) }
    is Place.Search -> crumbs(Place.Folder(place.root), volumes)
    Place.Home, Place.Trash -> emptyList()
}

private fun below(path: String, top: Crumb, place: (String) -> Place): List<Crumb> {
    val names = path.split('/').filter { it.isNotEmpty() }
    return listOf(top) + names.indices.map { Crumb(names[it], place(names.take(it + 1).joinToString("/"))) }
}
