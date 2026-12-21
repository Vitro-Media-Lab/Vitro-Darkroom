package com.vitromedialab.dtdarkroom.ui.library

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Size

/** What the app may read from shared storage. */
enum class MediaAccess {
    /** every photo (READ_MEDIA_IMAGES, or READ_EXTERNAL_STORAGE up to Android 12) */
    FULL,
    /** Android 14+ "Select photos": only the photos the user picked */
    PARTIAL,
    NONE,
}

/**
 * MediaStore side of "Add folder": permissions and the folder query. darktable imports by path,
 * which scoped storage allows for media the app can read.
 */
object MediaScan {
    private const val TAG = "dt-media"

    fun access(ctx: Context): MediaAccess {
        fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 && granted(Manifest.permission.READ_MEDIA_IMAGES) -> MediaAccess.FULL
            Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> MediaAccess.PARTIAL
            Build.VERSION.SDK_INT < 33 && granted(Manifest.permission.READ_EXTERNAL_STORAGE) -> MediaAccess.FULL
            else -> MediaAccess.NONE
        }
    }

    /** what to ask for; on Android 14+ asking again also shows the "select more photos" picker */
    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** the app's system settings page (permissions there: "Allow all") */
    fun settingsIntent(ctx: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", ctx.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** every image MediaStore shows this app, plus raw files it does not class as images. IO. */
    fun query(ctx: Context): List<MediaRow> {
        val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val cols = arrayOf(MediaStore.Files.FileColumns._ID, "_data", MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.Files.FileColumns.MEDIA_TYPE)
        val (sel, args) = MediaFolders.selection(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
        val out = ArrayList<MediaRow>()
        runCatching {
            ctx.contentResolver.query(uri, cols, sel, args, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(4) ?: continue
                    out += MediaRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), name, c.getLong(5),
                        c.getInt(6) == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
                }
            }
        }.onFailure { Log.w(TAG, "MediaStore query: ${it.message}") }
        return out
    }

    fun folders(ctx: Context): List<MediaFolder> = MediaFolders.group(query(ctx))

    /** MediaStore thumbnail of a folder's cover image, or null. IO. */
    fun cover(ctx: Context, f: MediaFolder, px: Int): Bitmap? = runCatching {
        val vol = f.coverVolume ?: MediaStore.VOLUME_EXTERNAL
        val uri = if (f.coverIsImage) ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(vol), f.coverId)
            else ContentUris.withAppendedId(MediaStore.Files.getContentUri(vol), f.coverId)
        ctx.contentResolver.loadThumbnail(uri, Size(px, px), null)
    }.getOrNull()

    /** MediaStore thumbnail of a file by path (fallback when the engine has no dte_lib_thumbnail). IO. */
    fun thumbnailByPath(ctx: Context, path: String, px: Int): Bitmap? = runCatching {
        val uri = uriFor(ctx, path) ?: return@runCatching null
        ctx.contentResolver.loadThumbnail(uri, Size(px, px), null)
    }.getOrNull()

    /** content uri of every file in a folder, from one MediaStore query (the grid asks per tile) */
    private val folderUris = object : android.util.LruCache<String, Map<String, Uri>>(8) {}

    @Synchronized
    private fun folderMap(ctx: Context, dir: String): Map<String, Uri> {
        folderUris.get(dir)?.let { return it }
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val m = HashMap<String, Uri>()
        ctx.contentResolver.query(files, arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.Files.FileColumns.MEDIA_TYPE, "_data"),
            "_data LIKE ? AND _data NOT LIKE ?", arrayOf("$dir/%", "$dir/%/%"), null)?.use { c ->
            while (c.moveToNext()) {
                val vol = c.getString(1) ?: MediaStore.VOLUME_EXTERNAL
                val base = if (c.getInt(2) == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
                    MediaStore.Images.Media.getContentUri(vol) else MediaStore.Files.getContentUri(vol)
                m[c.getString(3) ?: continue] = ContentUris.withAppendedId(base, c.getLong(0))
            }
        }
        folderUris.put(dir, m)
        return m
    }

    fun uriFor(ctx: Context, path: String): Uri? {
        val dir = path.substringBeforeLast('/')
        return folderMap(ctx, dir)[path] ?: run { folderUris.remove(dir); folderMap(ctx, dir)[path] }
    }
}
