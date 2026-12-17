package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.decodeHref

/** [library] with only the complete albums in the album lists; [incomplete]: the keys of the albums that miss a track. */
class CompleteAlbums(private val library: ServerLibrary, private val incomplete: Set<String>) : ServerLibrary by library {

    override fun albums(): List<ServerAlbum> = library.albums().filter(::isComplete)

    override fun newestAlbums(): List<ServerAlbum> = library.newestAlbums().filter(::isComplete)

    /** The Subsonic id of an Aurral album is "album:" and its key, percent-encoded. */
    private fun isComplete(album: ServerAlbum): Boolean = decodeHref(album.id.removePrefix("album:")) !in incomplete
}
