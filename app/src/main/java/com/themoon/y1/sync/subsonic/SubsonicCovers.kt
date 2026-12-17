package com.themoon.y1.sync.subsonic

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import android.widget.ImageView
import com.themoon.y1.R
import com.themoon.y1.managers.ArtDecode
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/**
 * The small covers of the server lists: from memory, else from the cache folder of the app, else from the server.
 * shortcut: a cover that the server only has on another host (a redirect) shows the default picture.
 */
class SubsonicCovers(context: Context) {

    private val app = context.applicationContext
    private val dir = File(app.cacheDir, "subsonic_covers")
    private val memory = LruCache<String, Bitmap>(MEMORY_COVERS)
    /** The covers that the server does not have: not asked again until the app starts again. */
    private val missing: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val workers = Executors.newFixedThreadPool(2)

    init {
        workers.execute { trim() }
    }

    /** Shows the cover [id] in [image] now or when it comes. The tag of the image says which cover it waits for. */
    fun show(id: String, image: ImageView) {
        image.tag = id
        val known = memory.get(id)
        if (known != null) return image.setImageBitmap(known)
        image.setImageResource(R.drawable.default_album)
        if (id.isEmpty() || id in missing) return
        workers.execute {
            if (image.tag != id) return@execute // the row shows another item now (a fast wheel turn)
            val bitmap = memory.get(id) ?: load(id) ?: return@execute
            memory.put(id, bitmap)
            image.post { if (image.tag == id) image.setImageBitmap(bitmap) }
        }
    }

    private fun load(id: String): Bitmap? = try {
        val file = File(dir, md5Hex(id))
        val data = if (file.isFile) file.readBytes() else SubsonicSyncProvider.getInstance(app).client()
            .bytes("getCoverArt", MAX_BYTES, "id" to id, "size" to SIZE_PX.toString()).also { save(file, it) }
        ArtDecode.decodeToFit(data, SIZE_PX) ?: run {
            file.delete() // not a picture
            missing.add(id)
            null
        }
    } catch (e: Exception) {
        // The server answered and has no cover. With no connection, the next time may work
        if (e is SubsonicHttpException || e is SubsonicException || e is SubsonicRedirect || e is NotSubsonic) missing.add(id)
        null
    }

    private fun save(file: File, data: ByteArray) {
        try {
            dir.mkdirs()
            val part = File.createTempFile("cover", ".part", dir)
            part.writeBytes(data)
            if (!part.renameTo(file)) part.delete()
        } catch (_: java.io.IOException) {
            // a full storage: the cover shows without the cache
        }
    }

    /** Deletes the oldest files when there are more than [MAX_FILES]. */
    private fun trim() {
        val files = dir.listFiles() ?: return
        if (files.size <= MAX_FILES) return
        files.map { it.lastModified() to it }.sortedBy { it.first }.take(files.size - MAX_FILES / 2).forEach { it.second.delete() }
    }

    private companion object {
        const val SIZE_PX = 160
        const val MEMORY_COVERS = 60
        const val MAX_FILES = 1000
        const val MAX_BYTES = 2 * 1024 * 1024
    }
}
