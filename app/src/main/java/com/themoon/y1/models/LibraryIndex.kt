package com.themoon.y1.models

import java.util.Collections

/**
 * The music library, grouped one time for each library version ([LibraryIndexCache], on a background thread): the
 * albums, the name lists of the Music menu in screen order, all songs in title order, and the songs of each artist,
 * genre, mood, album title, year and composer. The Music lists and Cover Flow read small lists from it, so an opening
 * does not go through all songs (with 5,000 songs on a Y2: 0.2–0.8 s for each Music list). No Android types.
 */
class LibraryIndex private constructor(
    /** The song count that the index was made from. A library list of another size is not this library. */
    val size: Int,
    val albums: AlbumIndex,
    /** All songs in [TITLE_ORDER] (Music → Songs). */
    val byTitle: List<SongItem>,
    /** The songs of the compilation albums (Music → Compilations), in library order. */
    val compilations: List<SongItem>,
    private val names: Map<String, List<String>>,
    private val songsBy: Map<Field, Map<String, List<SongItem>>>,
) {
    /** A tag that the song lists look up a song by. */
    enum class Field { TRACK_ARTIST, ALBUM_ARTIST, GENRE, MOOD, ALBUM, YEAR, COMPOSER }

    /**
     * The rows of the Music list [type] (ARTIST, TRACK_ARTIST, GENRE, YEAR, COMPOSER or MOOD) of all songs, as
     * [names] gives them. With [hideCompilationTracks], TRACK_ARTIST leaves out the compilation tracks.
     */
    fun names(type: String, hideCompilationTracks: Boolean = false): List<String>? =
        names[nameKey(type, hideCompilationTracks && type == "TRACK_ARTIST")]

    /**
     * The songs, in library order, that can match [value] in [field]: each song that matches is in it. The test of each
     * song stays with the caller (SongItem.matchesArtist, matchesGenre, matchesMood, AlbumKey.matches, equal year or
     * composer); this only makes the list to test short.
     */
    fun songs(field: Field, value: String): List<SongItem> {
        val key = when (field) {
            Field.YEAR, Field.COMPOSER -> value
            Field.ALBUM -> fold(value.trim()) // AlbumKey.matches: a blank title matches the songs with a blank album
            else ->value.trim().takeIf { it.isNotEmpty() }?.let(::fold) ?: return emptyList()
        }
        return songsBy[field]?.get(key) ?: emptyList()
    }

    companion object {
        /** The order of the song lists that are not albums: title, ignoring case. */
        val TITLE_ORDER: Comparator<SongItem> = Comparator { a, b -> a.title.compareTo(b.title, ignoreCase = true) }

        private val NAME_TYPES = listOf("ARTIST", "TRACK_ARTIST", "GENRE", "YEAR", "COMPOSER", "MOOD")

        private fun nameKey(type: String, hideCompilationTracks: Boolean) = if (hideCompilationTracks) "$type-" else type

        /**
         * The rows of the Music list [type] for [songs]: each artist ("A;B" is A and B), genre, mood, year or composer
         * one time, artists and moods ignoring case. Artists and composers in iPod order (SortName: "The Beatles" under B);
         * genres, moods and years A–Z as written.
         */
        fun names(type: String, songs: Iterable<SongItem>): ArrayList<String> {
            val unique = HashSet<String>()
            val oneCase = ArrayList<String>()
            for (song in songs) {
                when (type) {
                    "GENRE" -> unique.addAll(song.getGenres())
                    "MOOD" -> oneCase.addAll(song.getMoods()) // matchesMood ignores case, as the artists do
                    "ARTIST" -> oneCase.addAll(song.getAlbumArtists())
                    "TRACK_ARTIST", "GENRE_ARTIST" -> oneCase.addAll(song.getArtists())
                    "YEAR" -> unique.add(song.year)
                    "COMPOSER" -> unique.add(song.composer)
                    else -> unique.add("Unknown")
                }
            }
            unique.addAll(ArtistNames.distinctIgnoringCase(oneCase))
            val names = ArrayList(unique)
            if (type == "ARTIST" || type == "TRACK_ARTIST" || type == "GENRE_ARTIST" || type == "COMPOSER") SortName.sort(names)
            else Collections.sort(names, java.lang.String.CASE_INSENSITIVE_ORDER)
            return names
        }

        /**
         * [s] with each character as `equals(ignoreCase = true)` compares it (upper case, then lower case): two names
         * are equal ignoring case exactly when their folds are equal.
         */
        internal fun fold(s: String): String {
            val chars = CharArray(s.length)
            for (i in s.indices) chars[i] = Character.toLowerCase(Character.toUpperCase(s[i]))
            return String(chars)
        }

        /** The index of [songs] (a copy that does not change), with the album keys of Group Albums [byArtist]. */
        fun of(songs: List<SongItem>, byArtist: Boolean): LibraryIndex {
            val names = HashMap<String, List<String>>()
            for (type in NAME_TYPES) names[nameKey(type, false)] = names(type, songs)
            names[nameKey("TRACK_ARTIST", true)] = names("TRACK_ARTIST", songs.filter { !it.isCompilation })

            val by = HashMap<Field, HashMap<String, MutableList<SongItem>>>()
            for (f in Field.values()) by[f] = HashMap()
            fun add(field: Field, key: String, song: SongItem) {
                val list = by.getValue(field).getOrPut(key) { ArrayList(4) }
                if (list.lastOrNull() !== song) list.add(song) // the tag "A" and its name "A" are one key: one entry
            }
            fun addNames(field: Field, raw: String, song: SongItem) {
                // ArtistNames.contains: the whole tag, or one of its names
                val whole = raw.trim()
                if (whole.isNotEmpty()) add(field, fold(whole), song)
                for (name in ArtistNames.split(raw)) {
                    add(field, fold(name), song)
                    add(field, fold(ArtistNames.main(name)), song) // "A feat. B" is also A
                }
            }
            for (song in songs) {
                addNames(Field.TRACK_ARTIST, song.artist, song)
                addNames(Field.ALBUM_ARTIST, song.albumArtist, song)
                for (g in song.getGenres()) add(Field.GENRE, fold(g), song)
                for (m in song.getMoods()) add(Field.MOOD, fold(m), song)
                add(Field.ALBUM, fold(song.album.trim()), song)
                add(Field.YEAR, song.year, song)
                add(Field.COMPOSER, song.composer, song)
            }

            val byTitle = ArrayList(songs)
            Collections.sort(byTitle, TITLE_ORDER)
            return LibraryIndex(
                songs.size, AlbumIndex.of(songs, byArtist), byTitle, songs.filter { it.isCompilation }, names, by,
            )
        }
    }
}
