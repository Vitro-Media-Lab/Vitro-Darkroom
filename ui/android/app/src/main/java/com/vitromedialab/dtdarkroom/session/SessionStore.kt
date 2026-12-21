package com.vitromedialab.dtdarkroom.session

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.vitromedialab.dtdarkroom.engine.DarkroomEngine
import org.json.JSONObject
import java.io.File

/**
 * The open image, saved when the app goes to the background (ON_STOP), so that a launch after
 * Android killed the process reopens it with its edits and view instead of starting over:
 * filesDir/session/session.json (uri, name, folder, zoom, center, module) and edit.xmp
 * (dte_save_xmp of the current history). Cleared by "close image".
 */
object SessionStore {
    data class Saved(
        val uri: Uri, val name: String, val folder: Uri?,
        val zoom: Float, val cx: Float, val cy: Float, val activeOp: String?,
    )

    private fun dir(ctx: Context) = File(ctx.filesDir, "session").apply { mkdirs() }
    fun xmp(ctx: Context) = File(dir(ctx), "edit.xmp")
    private fun json(ctx: Context) = File(dir(ctx), "session.json")

    /** Writes the XMP (engine thread, after the engine has the current state) and the json. */
    suspend fun save(ctx: Context, engine: DarkroomEngine, s: Saved) {
        val tmp = File(dir(ctx), "edit.xmp.part")
        engine.exportXmp(ParcelFileDescriptor.open(tmp,
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE))
        if (tmp.length() > 0) tmp.renameTo(xmp(ctx))
        val o = JSONObject().put("uri", s.uri.toString()).put("name", s.name)
            .put("zoom", s.zoom.toDouble()).put("cx", s.cx.toDouble()).put("cy", s.cy.toDouble())
        s.folder?.let { o.put("folder", it.toString()) }
        s.activeOp?.let { o.put("activeOp", it) }
        val jt = File(dir(ctx), "session.json.part")
        jt.writeText(o.toString())
        jt.renameTo(json(ctx))
    }

    fun load(ctx: Context): Saved? = runCatching {
        val f = json(ctx)
        if (!f.isFile) return null
        val o = JSONObject(f.readText())
        Saved(Uri.parse(o.getString("uri")), o.getString("name"),
            o.optString("folder").takeIf { it.isNotEmpty() }?.let(Uri::parse),
            o.optDouble("zoom", 1.0).toFloat(), o.optDouble("cx", 0.5).toFloat(), o.optDouble("cy", 0.5).toFloat(),
            o.optString("activeOp").takeIf { it.isNotEmpty() })
    }.getOrNull()

    fun clear(ctx: Context) { json(ctx).delete(); xmp(ctx).delete() }
}
