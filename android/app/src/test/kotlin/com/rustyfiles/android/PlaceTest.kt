package com.rustyfiles.android

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaceTest {
    private val volumes = listOf("/storage/emulated/0" to "Internal", "/storage/1234-ABCD" to "Card")

    @Test
    fun `the way to a folder starts at its storage`() {
        val way = crumbs(Place.Folder("/storage/1234-ABCD/DCIM/Camera"), volumes)
        assertEquals(listOf("Card", "DCIM", "Camera"), way.map { it.name })
        assertEquals(Place.Folder("/storage/1234-ABCD/DCIM"), way[1].place)
        assertEquals(listOf(Crumb("Card", Place.Folder("/storage/1234-ABCD"))), crumbs(Place.Folder("/storage/1234-ABCD"), volumes))
    }

    @Test
    fun `the way into an archive leads through its folder`() {
        val way = crumbs(Place.InArchive("/storage/emulated/0/a.zip", "x/y", "pw"), volumes)
        assertEquals(listOf("Internal", "a.zip", "x", "y"), way.map { it.name })
        assertEquals(Place.InArchive("/storage/emulated/0/a.zip", "x", "pw"), way[2].place)
    }
}
