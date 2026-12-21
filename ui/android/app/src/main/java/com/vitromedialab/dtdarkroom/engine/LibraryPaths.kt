package com.vitromedialab.dtdarkroom.engine

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File

/**
 * Library images in the app's URI world: "dtlib://image/<imgid>". The darkroom opens, shows and
 * saves its session with these like any other image URI; RealEngine.open turns one into
 * dte_open_id, so duplicates (which share a file) open as the exact version.
 */
object LibraryUris {
    const val SCHEME = "dtlib"
    fun image(imgid: Int): Uri = Uri.parse("$SCHEME://image/$imgid")
    fun imageId(uri: Uri?): Int? =
        uri?.takeIf { it.scheme == SCHEME && it.host == "image" }?.lastPathSegment?.toIntOrNull()?.takeIf { it > 0 }
}

/**
 * Real file paths for darktable (it needs paths, not content URIs). Scoped storage lets the app
 * read media files it has READ_MEDIA_IMAGES (or READ_EXTERNAL_STORAGE) access to by their
 * /storage/... path.
 */
object LibraryPaths {
    private const val EXTERNAL_DOCS = "com.android.externalstorage.documents"
    private const val DOWNLOAD_DOCS = "com.android.providers.downloads.documents"
    private const val MEDIA_DOCS = "com.android.providers.media.documents"

    /** DocumentsProvider document id to a path, for the providers whose ids encode one. Pure. */
    fun pathFromDocumentId(authority: String?, docId: String): String? = when (authority) {
        EXTERNAL_DOCS -> {
            val vol = docId.substringBefore(':', "")
            val rel = docId.substringAfter(':', "").trim('/')
            when {
                vol.isEmpty() -> null
                vol == "primary" -> if (rel.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/$rel"
                vol == "home" -> if (rel.isEmpty()) "/storage/emulated/0/Documents" else "/storage/emulated/0/Documents/$rel"
                else -> if (rel.isEmpty()) "/storage/$vol" else "/storage/$vol/$rel"
            }
        }
        DOWNLOAD_DOCS -> docId.takeIf { it.startsWith("raw:/") }?.removePrefix("raw:")
        else -> null
    }

    /** File path behind [uri] (file, MediaStore, documents, document tree), or null. IO. */
    fun resolve(ctx: Context, uri: Uri): String? = runCatching {
        when (uri.scheme) {
            "file" -> uri.path
            "content" -> when {
                uri.authority == MediaStore.AUTHORITY -> dataPath(ctx, uri)
                DocumentsContract.isDocumentUri(ctx, uri) -> {
                    val id = DocumentsContract.getDocumentId(uri)
                    when (uri.authority) {
                        MEDIA_DOCS -> {
                            val (type, n) = id.substringBefore(':') to id.substringAfter(':').toLongOrNull()
                            if (type == "image" && n != null)
                                dataPath(ctx, ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, n))
                            else null
                        }
                        DOWNLOAD_DOCS -> pathFromDocumentId(uri.authority, id) ?: id.removePrefix("msf:").toLongOrNull()
                            ?.let { dataPath(ctx, ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), it)) }
                        else -> pathFromDocumentId(uri.authority, id)
                    }
                }
                DocumentsContract.isTreeUri(uri) -> pathFromDocumentId(uri.authority, DocumentsContract.getTreeDocumentId(uri))
                else -> null
            }
            else -> null
        }
    }.getOrNull()

    // "_data": MediaColumns.DATA is deprecated, but still the way to a readable path
    private fun dataPath(ctx: Context, uri: Uri): String? =
        ctx.contentResolver.query(uri, arrayOf("_data"), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    /** [uri] is a document or tree of Android's own storage provider (internal, SD card, USB drive) */
    fun isOnDeviceStorage(uri: Uri) = uri.authority == EXTERNAL_DOCS

    /**
     * [path] if the folder can be listed, else its /mnt/media_rw twin (USB drives and card readers
     * that Android does not mount under /storage for apps), else null. IO.
     */
    fun readableVariant(path: String): String? {
        fun ok(p: String) = File(p).let { it.isDirectory && it.canRead() && it.list() != null }
        if (ok(path)) return path
        val m = Regex("^/storage/([^/]+)(/.*)?$").find(path) ?: return null
        if (m.groupValues[1] == "emulated") return null
        val alt = "/mnt/media_rw/${m.groupValues[1]}${m.groupValues[2]}"
        return alt.takeIf { ok(it) }
    }

    /** "all files access" (Android 11+): what lets the app read USB drives and card readers by path */
    fun hasAllFilesAccess() = android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()

    /** [path] of a file, or its /mnt/media_rw twin on a USB drive, whichever can be read; else null */
    fun readableFile(path: String): String? {
        if (File(path).canRead()) return path
        val m = Regex("^/storage/([^/]+)(/.*)$").find(path) ?: return null
        if (m.groupValues[1] == "emulated") return null
        return "/mnt/media_rw/${m.groupValues[1]}${m.groupValues[2]}".takeIf { File(it).canRead() }
    }

    /** A path in shared storage that darktable can import (not in the app's private dirs). */
    fun isImportable(ctx: Context, path: String): Boolean {
        if (!path.startsWith("/storage/") && !path.startsWith("/sdcard/") && !path.startsWith("/mnt/media_rw/")) return false
        if (isPrivate(ctx, path)) return false
        return File(path).canRead()
    }

    /** the app's own dirs: film rolls there (the darkroom's private copies, the test image) are hidden */
    fun isPrivate(ctx: Context, path: String): Boolean {
        val own = listOf(ctx.cacheDir, ctx.filesDir, ctx.dataDir)
        return own.any { d -> path == d.absolutePath || path.startsWith(d.absolutePath + "/") } ||
            path.contains("/Android/data/${ctx.packageName}")
    }
}
