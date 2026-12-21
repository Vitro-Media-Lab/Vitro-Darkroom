package com.vitromedialab.dtdarkroom.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MediaStore rows -> film roll candidates (one per folder), as "Add folder" lists them. */
class MediaFoldersTest {
    private var nextId = 1L
    private fun row(path: String?, name: String, modified: Long, image: Boolean = true, rel: String? = null, vol: String? = "external_primary") =
        MediaRow(nextId++, path?.let { "$it/$name" }, rel, vol, name, modified, image)

    @Test fun directoryFromDataOrRelativePath() {
        assertEquals("/storage/emulated/0/DCIM/Camera", MediaFolders.dirOf("/storage/emulated/0/DCIM/Camera/a.jpg", "DCIM/Camera/", "external_primary"))
        assertEquals("/storage/emulated/0/DCIM/Camera", MediaFolders.dirOf(null, "DCIM/Camera/", "external_primary"))
        assertEquals("/storage/emulated/0", MediaFolders.dirOf(null, "", null))
        // SD card volumes are lower case in MediaStore, upper case in the path
        assertEquals("/storage/1A2B-3C4D/DCIM/100MSDCF", MediaFolders.dirOf("", "DCIM/100MSDCF/", "1a2b-3c4d"))
        assertNull(MediaFolders.dirOf(null, null, "external_primary"))
        assertEquals("DCIM/Camera", MediaFolders.relativeOf("/storage/emulated/0/DCIM/Camera"))
        assertEquals("DCIM/100MSDCF", MediaFolders.relativeOf("/storage/1A2B-3C4D/DCIM/100MSDCF"))
        assertEquals("", MediaFolders.relativeOf("/storage/emulated/0"))
    }

    @Test fun groupsByFolderNewestFirst() {
        val cam = "/storage/emulated/0/DCIM/Camera"
        val shoot = "/storage/emulated/0/Pictures/Wedding"
        val rows = listOf(
            row(cam, "PXL_1.jpg", 100), row(cam, "PXL_2.jpg", 300),
            row(shoot, "DSC0001.ARW", 200), row(shoot, "DSC0002.ARW", 250), row(shoot, "DSC0002.JPG", 250),
            // a raw MediaStore does not class as an image: still counted, not the cover
            row(shoot, "IMG_9.3FR", 260, image = false),
            // not something darktable imports
            row(cam, "clip.gif", 999), row(cam, "notes.txt", 999, image = false),
        )
        val g = MediaFolders.group(rows)
        assertEquals(listOf(cam, shoot), g.map { it.path })
        val c = g[0]
        assertEquals("Camera", c.name); assertEquals("DCIM/Camera", c.relative)
        assertEquals(2, c.count); assertEquals(0, c.raws); assertEquals(300L, c.newest)
        val w = g[1]
        assertEquals(4, w.count); assertEquals(3, w.raws); assertEquals(260L, w.newest)
        assertTrue(w.coverIsImage)
        assertEquals(rows.first { it.name == "DSC0002.JPG" }.id, w.coverId)   // newest one MediaStore can thumbnail
    }

    @Test fun relativePathRowsGroupWithDataRows() {
        val g = MediaFolders.group(listOf(
            row("/storage/emulated/0/DCIM/Camera", "a.jpg", 1),
            row(null, "b.dng", 2, rel = "DCIM/Camera/"),
        ))
        assertEquals(1, g.size)
        assertEquals(2, g[0].count)
        assertEquals(1, g[0].raws)
    }

    @Test fun supportedFormatsAndQuery() {
        assertTrue(MediaFolders.isRaw("x.CR3")); assertTrue(MediaFolders.isRaw("x.iiq")); assertTrue(MediaFolders.isRaw("x.3fr"))
        assertTrue(MediaFolders.isSupported("x.JPEG")); assertTrue(MediaFolders.isSupported("x.tif"))
        assertFalse(MediaFolders.isSupported("x.mp4")); assertFalse(MediaFolders.isSupported("noext"))
        val (sql, args) = MediaFolders.selection(1)
        assertTrue(sql.startsWith("media_type = 1 OR ("))
        assertEquals(args.size, sql.count { it == '?' })
        assertTrue("%.arw" in args && "%.3fr" in args)
    }
}
