package com.vitromedialab.dtdarkroom.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Lighttable order and the path / name helpers the library builds on. */
class LibraryOrderTest {
    private fun img(id: Int, name: String, version: Int = 0) =
        LibImage(id, "/storage/emulated/0/DCIM/$name", name, version, id, 0, false, false, 0, 0, 0, "", true, false)

    @Test fun duplicatesFollowTheirOriginal() {
        val sorted = LibraryOrder.sort(listOf(img(5, "DSC0002.ARW"), img(9, "DSC0001.ARW", 1), img(3, "dsc0001.jpg"),
            img(1, "DSC0001.ARW"), img(12, "DSC0001.ARW", 2)))
        assertEquals(listOf(1, 9, 12, 3, 5), sorted.map { it.id })
    }

    @Test fun displayNameCarriesTheVersion() {
        assertEquals("DSC0001.ARW", img(1, "DSC0001.ARW").displayName)
        assertEquals("DSC0001 (v2).ARW", img(1, "DSC0001.ARW", 2).displayName)
        assertEquals("README (v1)", img(1, "README", 1).displayName)
    }

    @Test fun documentIdsToPaths() {
        val ext = "com.android.externalstorage.documents"
        assertEquals("/storage/emulated/0/DCIM/Camera/a.dng", LibraryPaths.pathFromDocumentId(ext, "primary:DCIM/Camera/a.dng"))
        assertEquals("/storage/emulated/0/DCIM", LibraryPaths.pathFromDocumentId(ext, "primary:DCIM/"))
        assertEquals("/storage/emulated/0", LibraryPaths.pathFromDocumentId(ext, "primary:"))
        assertEquals("/storage/1A2B-3C4D/DCIM/x.ARW", LibraryPaths.pathFromDocumentId(ext, "1A2B-3C4D:DCIM/x.ARW"))
        assertNull(LibraryPaths.pathFromDocumentId(ext, "nocolon"))
        assertEquals("/storage/emulated/0/Download/a.nef",
            LibraryPaths.pathFromDocumentId("com.android.providers.downloads.documents", "raw:/storage/emulated/0/Download/a.nef"))
        assertNull(LibraryPaths.pathFromDocumentId("com.android.providers.downloads.documents", "msf:123"))
        assertNull(LibraryPaths.pathFromDocumentId("com.google.android.apps.docs.storage", "abc"))
    }
}
