package com.themoon.y1.sync.subsonic

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import android.widget.ImageView
import com.themoon.y1.R
import com.themoon.y1.managers.ArtDecode
import java.util.concurrent.Executors

/** The small covers of the server lists: from memory, else from [SubsonicArt] on two worker threads. */
class SubsonicCovers(context: Context) {

    private val app = context.applicationContext
    private val memory = LruCache<String, Bitmap>(MEMORY_COVERS)
    private val workers = Executors.newFixedThreadPool(2)

    init {
        workers.execute { SubsonicArt.trim(app) }
    }

    /** Shows the cover [id] in [image] now or when it comes. The tag of the image says which cover it waits for. */
    fun show(id: String, image: ImageView) {
        image.tag = id
        val known = memory.get(id)
        if (known != null) return image.setImageBitmap(known)
        image.setImageResource(R.drawable.default_album)
        if (SubsonicArt.isMissing(id)) return
        workers.execute {
            if (image.tag != id) return@execute // the row shows another item now (a fast wheel turn)
            val bitmap = memory.get(id) ?: load(id) ?: return@execute
            memory.put(id, bitmap)
            image.post { if (image.tag == id) image.setImageBitmap(bitmap) }
        }
    }

    private fun load(id: String): Bitmap? {
        val data = SubsonicArt.read(app, id, SIZE_PX) ?: return null
        val bitmap = try { ArtDecode.decodeToFit(data, SIZE_PX) } catch (_: OutOfMemoryError) { return null }
        if (bitmap == null) SubsonicArt.reject(app, id, SIZE_PX)
        return bitmap
    }

    private companion object {
        const val SIZE_PX = 160
        const val MEMORY_COVERS = 60
    }
}
