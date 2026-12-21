package com.vitromedialab.dtdarkroom.ui.library

import com.vitromedialab.dtdarkroom.engine.LibImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Thumbnail cache key: one file per (image version, history, size); a new history is a new file. */
class ThumbKeyTest {
    private fun img(id: Int, end: Int, hash: String? = null) = LibImage(id, "/storage/emulated/0/DCIM/a.ARW", "a.ARW", 0, id, 0,
        false, end > 0, end, 6000, 4000, "", true, false, hash)

    @Test fun fileNameRoundTrips() {
        val k = ThumbKey(42, 7, -0x1234_5678_9abcL, 400)
        assertEquals(k, ThumbKey.parse(k.fileName))
        assertTrue(k.fileName.startsWith(k.prefix))
        assertTrue(k.fileName.endsWith(k.suffix))
        assertNull(ThumbKey.parse("42_7_400.jpg"))
        assertNull(ThumbKey.parse("x_7_ff_400.jpg"))
        assertNull(ThumbKey.parse("42_7_ff_400.png"))
    }

    @Test fun historyDecidesTheFile() {
        val a = ThumbKey.of(img(5, 3), stamp = 111L, edge = 400)
        assertEquals(a, ThumbKey.of(img(5, 3), 111L, 400))
        // same history_end, other look (a slider drag merged into the top item): another stamp, another file
        assertNotEquals(a.fileName, ThumbKey.of(img(5, 3), 222L, 400).fileName)
        assertNotEquals(a.fileName, ThumbKey.of(img(5, 4), 111L, 400).fileName)
        // darktable's own history hash, when the engine reports it, also changes the key
        assertNotEquals(ThumbKey.of(img(5, 3, "aa"), 1L, 400), ThumbKey.of(img(5, 3, "bb"), 1L, 400))
        // duplicates share the file but not the key
        assertNotEquals(a.fileName, ThumbKey.of(img(6, 3), 111L, 400).fileName)
        // sizes are separate files
        assertNotEquals(a.fileName, ThumbKey.of(img(5, 3), 111L, 2048).fileName)
    }

    @Test fun olderVersionsOfTheSameImageAndSizeAreStale() {
        val now = ThumbKey(5, 3, 0xabcL, 400)
        assertTrue(now.isOlderVersion(ThumbKey(5, 2, 0x1L, 400).fileName))
        assertFalse(now.isOlderVersion(now.fileName))
        assertFalse(now.isOlderVersion(ThumbKey(5, 2, 0x1L, 2048).fileName))
        assertFalse(now.isOlderVersion(ThumbKey(55, 2, 0x1L, 400).fileName))   // 55_ also starts with "5"
        assertFalse(now.isOlderVersion("5_junk.jpg"))
    }

    @Test fun historyHashIsStableAndContentSensitive() {
        assertEquals(-0x340d631b7bdddcdbL, ThumbKey.fnv64(""))            // FNV-1a 64 offset basis
        assertEquals(0xaf63dc4c8601ec8cUL.toLong(), ThumbKey.fnv64("a"))   // reference value
        val items = listOf("exposure|true|{exposure=0.7}", "sigmoid|true|{contrast=1.5}")
        assertEquals(ThumbKey.historyHash(items, 2), ThumbKey.historyHash(items.toList(), 2))
        assertNotEquals(ThumbKey.historyHash(items, 2), ThumbKey.historyHash(items, 1))
        assertNotEquals(ThumbKey.historyHash(items, 2),
            ThumbKey.historyHash(listOf("exposure|true|{exposure=0.8}", "sigmoid|true|{contrast=1.5}"), 2))
        // items past history_end (the redo tail) do not count
        assertEquals(ThumbKey.historyHash(items, 1), ThumbKey.historyHash(items.take(1) + "other", 1))
    }

    @Test fun stampsSurviveARestart() {
        val f = File.createTempFile("stamps", ".txt").apply { delete() }
        try {
            val s = EditStamps(f)
            assertEquals(0L, s[9])
            s[9] = -5L
            s.bump(10, now = 77L)
            s.save()
            val again = EditStamps(f)
            assertEquals(-5L, again[9])
            assertEquals(s[10], again[10])
            assertNotEquals(0L, again[10])
            again.remove(9); again.save()
            assertEquals(0L, EditStamps(f)[9])
        } finally { f.delete() }
    }
}
