package com.themoon.y1.controllers.player

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.themoon.y1.MainActivity
import com.themoon.y1.R
import com.themoon.y1.ThemeManager
import com.themoon.y1.managers.AudioPlayerManager
import com.themoon.y1.managers.Id3
import com.themoon.y1.managers.M4bChapterParser
import com.themoon.y1.sync.subsonic.ServerLyrics
import com.themoon.y1.sync.subsonic.ServerStreams
import com.themoon.y1.sync.subsonic.SubsonicSyncProvider
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.ArrayList
import java.util.Collections
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.regex.Pattern
import com.themoon.y1.views.ClassyTextView

/** Line ends of a lyrics file: CRLF, LF and CR only (as readLine). */
private val LINE_END = Regex("\r\n|\r|\n")

/** A tag line of an .lrc file: "[ar:Name]". */
private val LRC_TAG = Regex("\\uFEFF?\\s*\\[[A-Za-z#]+:.*]\\s*")

/**
 * Controller and parser for synchronized LRC, embedded USLT ID3, and M4B chapter lyrics.
 * Manages the overlay ScrollView and synchronized highlight updates.
 *
 * The lyrics use the full width of Now Playing, as on the iPod Classic: [playerLayout] (a FrameLayout) gets the
 * lyrics view, [albumViews] (the art, the song text and the shuffle/repeat icons) hide while it shows, and [region]
 * gives its top and bottom (directly under the status bar, a small gap above the progress bar) in [playerLayout]
 * coordinates. The lines fade out at both edges ([LyricsScrollView]).
 */
class LyricsOverlayController(
    private val context: Context,
    private val playerLayout: ViewGroup,
    private val albumViews: List<View> = emptyList(),
    private val region: () -> Pair<Int, Int>? = { null }
) {

    // Space above the first line and below the last line, so both can scroll clear of the edge fades
    private val edgePadding = LyricsScrollView.edgePadding(context)

    val lyricScrollView: ScrollView = LyricsScrollView(context).apply {
        visibility = View.GONE
        isScrollbarFadingEnabled = true
    }

    val tvLyrics: TextView = ClassyTextView(context).apply {
        setTextColor(0xFFFFFFFF.toInt())
        textSize = TEXT_SIZE_SP
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
        setLineSpacing(4f, 1.1f)
        setPadding(SIDE_PADDING, edgePadding, SIDE_PADDING, edgePadding)
        typeface = ThemeManager.getCustomFontBold()
    }

    private val currentLyrics = TreeMap<Int, String>()
    // Romanised lines (pinyin, romaji) from <track>.romanised.lrc: by timestamp, or in order for plain lyrics
    private val romanisedLyrics = TreeMap<Int, String>()
    private var romanisedPlain: String? = null
    private var lyricTimestamps = ArrayList<Int>()
    private var plainLyrics: String? = null
    private var lastLyricIndex = -1
    private var lineStarts = IntArray(0)
    private var lineEnds = IntArray(0)
    private var activeSpan: ForegroundColorSpan? = null
    private var plainColor = 0xFFFFFFFF.toInt()
    private var activeLineColor = 0xFF2588DC.toInt()
    private var otherLineColor = 0x8CFFFFFF.toInt()

    // Playback position from the last progress tick; frames extrapolate from it while playing
    private var progressPos = 0
    private var progressDuration = 0
    private var progressTime = 0L
    private var progressPlaying = false

    // Scroll position drawn on the last frame (-1 = jump to the target), and the wheel target (-1 = follow playback)
    private var scrollPos = -1f
    private var manualScrollY = -1f
    private var manualLyricIndex = -1
    private var frameScheduled = false
    private val frameTask = Runnable { onFrame() }
    private val followPlayback = Runnable {
        manualLyricIndex = -1
        manualScrollY = -1f
        scheduleFrame()
    }

    // Settings → Lyrics Keep Screen On: held while the lyrics show and music plays (renewed at each progress tick)
    private val screenHold = LyricsScreenHold(context)

    private fun keepScreenOnSetting(): Boolean = context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        .getBoolean(LyricsKeepScreenOn.PREF, LyricsKeepScreenOn.DEFAULT)

    val hasLyrics: Boolean
        get() = currentLyrics.isNotEmpty() || plainLyrics != null

    /** Synced LRC lyrics and M4B chapters follow playback; plain lyrics do not. */
    val isSynced: Boolean
        get() = currentLyrics.isNotEmpty()

    /** The map holds the chapters of an M4B book: a list to look at, not lines that are sung. */
    private var hasChapters = false

    /** Synced lyrics show only the line of now. Plain lyrics and chapters show all lines, to scroll. */
    private val isOneLine: Boolean
        get() = isSynced && !hasChapters

    init {
        lyricScrollView.addView(
            tvLyrics,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        playerLayout.addView(
            lyricScrollView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    /** Puts the lyrics view between the status bar and the progress bar, over the full width. */
    private fun placeInRegion() {
        val lp = lyricScrollView.layoutParams as? FrameLayout.LayoutParams ?: return
        val (top, bottom) = region() ?: return
        if (bottom - top < 40) return
        if (lp.topMargin == top && lp.height == bottom - top) return
        lp.gravity = Gravity.TOP
        lp.topMargin = top
        lp.height = bottom - top
        lyricScrollView.layoutParams = lp
    }

    fun show() {
        if (!hasLyrics) return
        applyThemeColors()
        placeInRegion()
        albumViews.forEach { it.visibility = View.INVISIBLE }
        lyricScrollView.visibility = View.VISIBLE
        manualLyricIndex = -1
        manualScrollY = -1f
        scrollPos = -1f
        lyricScrollView.removeCallbacks(followPlayback)
        setOneLineLook(isOneLine)
        if (isSynced) {
            buildSyncedText()
        } else {
            tvLyrics.setTextColor(plainColor)
            tvLyrics.setPadding(SIDE_PADDING, edgePadding, SIDE_PADDING, edgePadding)
            applyPlainText()
        }
        scheduleFrame()
    }

    /** One line: large and in the middle of the view. All lines: from the top. */
    private fun setOneLineLook(oneLine: Boolean) {
        lyricScrollView.isFillViewport = oneLine
        tvLyrics.gravity = Gravity.CENTER_HORIZONTAL or if (oneLine) Gravity.CENTER_VERTICAL else Gravity.TOP
        tvLyrics.textSize = if (oneLine) ONE_LINE_SIZE_SP else TEXT_SIZE_SP
    }

    private fun scriptMode(): Int = LyricsScript.normalize(
        context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE).getInt(LyricsScript.PREF, LyricsScript.ORIGINAL)
    )

    /** Plain lyrics in the form of the Lyrics Script setting; the romanised lines are smaller. */
    private fun applyPlainText() {
        val original = plainLyrics ?: return
        val lines = LyricsScript.plainLines(original, romanisedPlain, scriptMode())
        if (lines == null) {
            tvLyrics.text = original
            return
        }
        val sb = SpannableStringBuilder()
        for ((i, line) in lines.withIndex()) {
            if (i > 0) sb.append("\n")
            val start = sb.length
            sb.append(line.first)
            if (line.second >= 0) {
                sb.setSpan(RelativeSizeSpan(ROMANISED_SIZE), start + line.second, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        tvLyrics.text = sb
    }

    /** Lyrics thread: <track>.romanised.lrc: timestamped lines for synced lyrics, all other lines (in order) for plain lyrics. */
    private fun readRomanised(audioFile: File, data: LyricsData) {
        val path = LyricsScript.sidecarPath(audioFile.absolutePath) ?: return
        val file = File(path)
        if (!file.exists()) return
        try {
            val pattern = Pattern.compile("\\[(\\d{2}):(\\d{2})\\.(\\d{2,3})\\](.*)")
            val plain = ArrayList<String>()
            // split, not readLine: a blank last line ("yī\n" for two lines) stays a line for the pairing.
            // CRLF, LF and CR-only line ends, as readLine.
            for (raw in file.readText(Charsets.UTF_8).split(LINE_END)) {
                val l = raw.removePrefix("\uFEFF")
                val m = pattern.matcher(l)
                if (m.find()) {
                    val msStr = m.group(3) ?: "0"
                    var ms = msStr.toInt()
                    if (msStr.length == 2) ms *= 10
                    val totalMs = (m.group(1)!!.toInt() * 60 + m.group(2)!!.toInt()) * 1000 + ms
                    val text = m.group(4)?.trim() ?: ""
                    if (text.isNotEmpty()) data.romanised[totalMs] = text
                } else {
                    plain.add(l)
                }
            }
            if (data.romanised.isEmpty() && data.plain != null) data.romanisedPlain = plain.joinToString("\n")
        } catch (ignored: Exception) {
            data.romanised.clear()
        }
    }

    fun hide() {
        lyricScrollView.visibility = View.GONE
        screenHold.update(false)
        lyricScrollView.removeCallbacks(followPlayback)
        lyricScrollView.removeCallbacks(frameTask)
        frameScheduled = false
        albumViews.forEach { it.visibility = View.VISIBLE }
    }

    /** Same text colours as Now Playing; the line being sung uses the focus colour of list rows. */
    private fun applyThemeColors() {
        // The iPod colours on the white Classic Light screen; the theme colours on a dark Now Playing screen
        val classic = !isPlayerBackgroundDark()
        setColors(
            if (classic) 0xFF000000.toInt() else ThemeManager.getTextColorPrimary(),
            if (classic) 0xFF3C3C43.toInt() else ThemeManager.getTextColorSecondary(),
            if (classic) 0xFF2588DC.toInt() else ThemeManager.getListButtonFocusedBg()
        )
    }

    /** The theme changed while the app runs: take its font and colours, also in the text that shows now. */
    fun onThemeChanged() {
        tvLyrics.typeface = ThemeManager.getCustomFontBold()
        applyThemeColors()
        if (!isShowing()) return
        if (isSynced) {
            // The spans hold the old highlight colour; the next frame marks the sung line again
            buildSyncedText()
            scheduleFrame()
        } else {
            tvLyrics.setTextColor(plainColor)
        }
    }

    private fun isPlayerBackgroundDark(): Boolean {
        val bg = MainActivity.instance?.findViewById<View>(R.id.layout_player_mode)?.background as? ColorDrawable
            ?: return false
        val c = bg.color
        return 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF) < 128
    }

    private fun setColors(primary: Int, secondary: Int, highlight: Int) {
        plainColor = primary
        activeLineColor = highlight or 0xFF000000.toInt()
        otherLineColor = (secondary and 0x00FFFFFF) or 0x8C000000.toInt()
    }

    /**
     * Wheel scrolling. Synced lyrics move by whole lines and follow playback again after
     * 3 s without input; plain lyrics stop the autoscroll until the overlay shows again.
     */
    fun scrollLines(lines: Int) {
        if (!isShowing() || tvLyrics.layout == null) return
        if (isSynced) {
            val from = if (manualLyricIndex != -1) manualLyricIndex else lastLyricIndex
            manualLyricIndex = Math.max(0, Math.min(lyricTimestamps.size - 1, from + lines))
            manualScrollY = if (isOneLine) 0f else clampScroll(lineY(manualLyricIndex) - lyricScrollView.height / 3f)
            lyricScrollView.removeCallbacks(followPlayback)
            lyricScrollView.postDelayed(followPlayback, 3000)
        } else {
            val from = if (manualScrollY >= 0f) manualScrollY else lyricScrollView.scrollY.toFloat()
            manualScrollY = clampScroll(from + lines * tvLyrics.lineHeight)
        }
        scheduleFrame()
    }

    fun isShowing(): Boolean = lyricScrollView.visibility == View.VISIBLE

    /** The lyrics of one track, read on the lyrics thread: synced lines by time (LRC, M4B chapters), or plain text. */
    private class LyricsData {
        val synced = TreeMap<Int, String>()
        var isChapters = false
        var timestamps: List<Int> = emptyList()
        var plain: String? = null
        // From <track>.romanised.lrc
        val romanised = TreeMap<Int, String>()
        var romanisedPlain: String? = null
    }

    // Each track change gets a number, so lyrics that the lyrics thread reads late for an older track do not show
    @Volatile
    private var loadSeq = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Clears the lyrics at once, reads those of [audioFile] on the lyrics thread (a file read and parse that took
     * the main thread on each track change), and calls [onLoaded] on the main thread when they are in place.
     * A newer call drops the result of an older one.
     */
    fun loadLyrics(audioFile: File?, onLoaded: () -> Unit = {}) {
        val seq = ++loadSeq
        clearLyrics()
        lyricsThread.execute {
            if (seq != loadSeq) return@execute
            val data = try {
                readLyrics(audioFile).also {
                    val found = it.synced.isNotEmpty() || it.plain != null
                    if (audioFile != null && found && !audioFile.path.endsWith(".m4b", ignoreCase = true)) readRomanised(audioFile, it)
                }
            } catch (ignored: Throwable) {
                LyricsData()
            }
            mainHandler.post {
                if (seq != loadSeq) return@post
                currentLyrics.putAll(data.synced)
                hasChapters = data.isChapters
                lyricTimestamps = ArrayList(data.timestamps)
                plainLyrics = data.plain
                romanisedLyrics.putAll(data.romanised)
                romanisedPlain = data.romanisedPlain
                data.plain?.let { tvLyrics.text = it }
                onLoaded()
            }
        }
    }

    private fun clearLyrics() {
        romanisedLyrics.clear()
        romanisedPlain = null
        currentLyrics.clear()
        lyricTimestamps.clear()
        lastLyricIndex = -1
        lineStarts = IntArray(0)
        manualLyricIndex = -1
        plainLyrics = null
        tvLyrics.text = ""
    }

    /** Lyrics thread: the lyrics of [audioFile] (M4B chapters, a .lrc file, or the embedded tag). */
    private fun readLyrics(audioFile: File?): LyricsData {
        val data = LyricsData()
        // A song of the server has no file here: the server gives its lyrics
        ServerStreams.songAt(audioFile?.path)?.let { song ->
            readText(ServerLyrics.read(SubsonicSyncProvider.getInstance(context).client(), song.id), data)
            return data
        }
        if (audioFile == null || !audioFile.exists()) return data
        val path = audioFile.absolutePath

        // 1. M4B audiobooks: extract chapter timestamps
        if (path.endsWith(".m4b", ignoreCase = true)) {
            val chResult = M4bChapterParser.extractChapters(audioFile)
            if (chResult.chaptersMap.isNotEmpty()) {
                data.synced.putAll(chResult.chaptersMap)
                data.isChapters = true
                data.timestamps = ArrayList(chResult.timestamps)
                return data
            }
        }

        // 2. External .lrc file in same directory
        val dotIdx = path.lastIndexOf(".")
        if (dotIdx > 0) {
            val lrcFile = File(path.substring(0, dotIdx) + ".lrc")
            if (lrcFile.exists()) {
                try {
                    val br = BufferedReader(InputStreamReader(FileInputStream(lrcFile), "UTF-8"))
                    val pattern = Pattern.compile("\\[(\\d{2}):(\\d{2})\\.(\\d{2,3})\\](.*)")
                    var line: String?

                    while (br.readLine().also { line = it } != null) {
                        val m = pattern.matcher(line ?: "")
                        if (m.find()) {
                            val min = m.group(1)?.toInt() ?: 0
                            val sec = m.group(2)?.toInt() ?: 0
                            val msStr = m.group(3) ?: "0"
                            var ms = msStr.toInt()
                            if (msStr.length == 2) ms *= 10
                            val totalMs = (min * 60 * 1000) + (sec * 1000) + ms
                            val text = m.group(4)?.trim() ?: ""
                            if (LyricsText.isVisible(text)) {
                                data.synced[totalMs] = text
                            }
                        }
                    }
                    br.close()
                    if (data.synced.isNotEmpty()) {
                        data.timestamps = ArrayList(data.synced.keys)
                        return data
                    }
                    // No times: the lines are plain lyrics, without the tags of the file ("[ar:Name]")
                    readText(lrcFile.readLines().filterNot { LRC_TAG.matches(it) }.joinToString("\n"), data)
                    if (data.plain != null) return data
                } catch (ignored: Exception) {}
            }
        }

        // 3. Embedded tags: ALAC / FLAC / MP3 ID3 USLT (without the cover, which the lyrics do not need)
        var plain: String? = null
        val lower = path.lowercase()
        if (lower.endsWith(".m4a") || lower.endsWith(".alac")) {
            val alacTags = AudioPlayerManager.getInstance().extractAlacMetadata(audioFile, false)
            if (alacTags.size > 7 && alacTags[7] != null) {
                plain = alacTags[7] as? String
            }
        } else if (lower.endsWith(".flac")) {
            val flacTags = AudioPlayerManager.getInstance().extractFlacMetadata(audioFile, false)
            if (flacTags.size > 7 && flacTags[7] != null) {
                plain = flacTags[7] as? String
            }
        } else {
            plain = Id3.lyrics(audioFile)
        }

        readText(plain, data)
        return data
    }

    /** Lyrics thread: puts the lyrics [text] in [data], as synced lines when it has LRC timestamps, else as plain text. */
    private fun readText(text: String?, data: LyricsData) {
        // A tag with no visible text (an empty ID3 USLT frame has only a NUL) is no lyrics: no blank lyrics view
        val plain = LyricsText.plain(text)

        if (!plain.isNullOrEmpty()) {
            val pattern = Pattern.compile("\\[(\\d{2}):(\\d{2})\\.(\\d{2,3})\\](.*)")
            var isSyncedLrc = false
            val lines = plain.split("\\r?\\n".toRegex())

            for (l in lines) {
                val m = pattern.matcher(l)
                if (m.find()) {
                    isSyncedLrc = true
                    val min = m.group(1)?.toInt() ?: 0
                    val sec = m.group(2)?.toInt() ?: 0
                    val msStr = m.group(3) ?: "0"
                    var ms = msStr.toInt()
                    if (msStr.length == 2) ms *= 10
                    val totalMs = (min * 60 * 1000) + (sec * 1000) + ms
                    val words = m.group(4)?.trim() ?: ""
                    if (LyricsText.isVisible(words)) {
                        data.synced[totalMs] = words
                    }
                }
            }

            if (isSyncedLrc) {
                data.timestamps = ArrayList(data.synced.keys)
                return
            }

            data.plain = plain
        }
    }

    fun updateProgress(currentPos: Int, duration: Int, playing: Boolean) {
        progressPos = currentPos
        progressDuration = duration
        progressTime = SystemClock.uptimeMillis()
        progressPlaying = playing
        if (isShowing()) scheduleFrame()
        screenHold.update(LyricsKeepScreenOn.shouldHold(keepScreenOnSetting(), isShowing(), playing))
    }

    /** All synced lines in one text, so the view can glide between them. */
    private fun buildSyncedText() {
        lyricTimestamps = ArrayList(currentLyrics.keys)
        if (isOneLine) {
            lineStarts = IntArray(lyricTimestamps.size)
            tvLyrics.setTextColor(plainColor)
            tvLyrics.setPadding(SIDE_PADDING, edgePadding, SIDE_PADDING, edgePadding)
            tvLyrics.text = ""
            activeSpan = null
            lastLyricIndex = -1
            return
        }
        val sb = SpannableStringBuilder()
        lineStarts = IntArray(lyricTimestamps.size)
        lineEnds = IntArray(lyricTimestamps.size)
        val mode = scriptMode()
        for (i in lyricTimestamps.indices) {
            if (i > 0) sb.append("\n\n")
            lineStarts[i] = sb.length
            // Original + Romanized: the romanised line under the original, smaller; the highlight covers the pair
            val (text, romanisedStart) = LyricsScript.line(currentLyrics[lyricTimestamps[i]] ?: "", romanisedLyrics[lyricTimestamps[i]], mode)
            sb.append(text)
            lineEnds[i] = sb.length
            if (romanisedStart >= 0) {
                sb.setSpan(RelativeSizeSpan(ROMANISED_SIZE), lineStarts[i] + romanisedStart, lineEnds[i], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        tvLyrics.setTextColor(otherLineColor)
        tvLyrics.setPadding(SIDE_PADDING, edgePadding, SIDE_PADDING, edgePadding)
        tvLyrics.setText(sb, TextView.BufferType.SPANNABLE)
        activeSpan = null
        lastLyricIndex = -1
    }

    private fun scheduleFrame() {
        if (frameScheduled) return
        frameScheduled = true
        lyricScrollView.postOnAnimation(frameTask)
    }

    /** Moves the scroll position a step towards the target; runs every frame only while playing or moving. */
    private fun onFrame() {
        frameScheduled = false
        // isShown is false when a parent is hidden too; the next progress tick starts the frames again
        if (!lyricScrollView.isShown || MainActivity.instance?.isScreenSleeping == true) return
        if (isSynced && lineStarts.isEmpty()) buildSyncedText()
        if (tvLyrics.layout == null || tvLyrics.isLayoutRequested || lyricScrollView.isLayoutRequested) {
            scheduleFrame()
            return
        }

        // Stop after 1.5 s without a progress tick, so a stopped progress loop also stops the frames
        val now = SystemClock.uptimeMillis()
        val live = progressPlaying && now - progressTime < 1500
        val pos = if (live) progressPos + ((now - progressTime) * AudioPlayerManager.getInstance().getCurrentSpeed()).toInt() else progressPos

        if (isOneLine) {
            showOneLine(if (manualLyricIndex >= 0) manualLyricIndex else lineIndexAt(pos))
            // The next line comes to within a tenth of a second: no need to look at each frame
            if (live && !frameScheduled) {
                frameScheduled = true
                lyricScrollView.postDelayed(frameTask, ONE_LINE_CHECK_MS)
            }
            return
        }
        if (isSynced) setActiveLine(lineIndexAt(pos))
        val target = clampScroll(
            when {
                manualScrollY >= 0f -> manualScrollY
                isSynced -> syncedScrollY(pos)
                else -> plainScrollY(pos)
            }
        )
        val diff = target - scrollPos
        scrollPos = if (scrollPos < 0f || Math.abs(diff) < 1f) target else scrollPos + diff * 0.2f
        lyricScrollView.scrollTo(0, Math.round(scrollPos))
        if (live || scrollPos != target) scheduleFrame()
    }

    /** Puts the line being sung at a third of the height, and glides to the next line until its time. */
    private fun syncedScrollY(pos: Int): Float {
        val i = lineIndexAt(pos)
        if (i < 0) return 0f
        var y = lineY(i)
        if (i + 1 < lyricTimestamps.size) {
            val start = lyricTimestamps[i]
            val end = lyricTimestamps[i + 1]
            val fraction = Math.max(0f, Math.min(1f, (pos - start).toFloat() / Math.max(1, end - start)))
            y += (lineY(i + 1) - y) * fraction
        }
        // The glide stops where the sung line would go into a fade: it stays fully visible until the next line
        val clearTop = lineY(i) - edgePadding
        val clearBottom = lineBottom(i) + edgePadding - lyricScrollView.height
        return Math.min(clearTop, Math.max(clearBottom, y - lyricScrollView.height / 3f))
    }

    /** Plain lyrics scroll in proportion to the playback position. */
    private fun plainScrollY(pos: Int): Float {
        if (progressDuration <= 0) return 0f
        val ratio = (pos.toFloat() / progressDuration - 0.15f) / 0.70f
        return maxScroll() * Math.max(0f, Math.min(1f, ratio))
    }

    /** Shows line [index] alone; nothing before the first line. */
    private fun showOneLine(index: Int) {
        if (index == lastLyricIndex) return
        lastLyricIndex = index
        scrollPos = 0f
        lyricScrollView.scrollTo(0, 0)
        val time = lyricTimestamps.getOrNull(index)
        if (time == null) {
            tvLyrics.text = ""
            return
        }
        val (text, romanisedStart) = LyricsScript.line(currentLyrics[time] ?: "", romanisedLyrics[time], scriptMode())
        val line = SpannableStringBuilder(text)
        if (romanisedStart >= 0) line.setSpan(RelativeSizeSpan(ROMANISED_SIZE), romanisedStart, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tvLyrics.text = line
    }

    private fun setActiveLine(index: Int) {
        if (index == lastLyricIndex) return
        lastLyricIndex = index
        val text = tvLyrics.text as? Spannable ?: return
        activeSpan?.let { text.removeSpan(it) }
        activeSpan = null
        if (index >= 0) {
            val span = ForegroundColorSpan(activeLineColor)
            text.setSpan(span, lineStarts[index], lineEnds[index], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            activeSpan = span
        }
    }

    /** Index of the line being sung at [pos], or -1 before the first line. */
    private fun lineIndexAt(pos: Int): Int {
        val i = Collections.binarySearch(lyricTimestamps, pos)
        return if (i >= 0) i else -i - 2
    }

    private fun lineY(index: Int): Float {
        val layout = tvLyrics.layout ?: return 0f
        return (layout.getLineTop(layout.getLineForOffset(lineStarts[index])) + tvLyrics.totalPaddingTop).toFloat()
    }

    private fun lineBottom(index: Int): Float {
        val layout = tvLyrics.layout ?: return 0f
        val last = Math.max(lineStarts[index], lineEnds[index] - 1)
        return (layout.getLineBottom(layout.getLineForOffset(last)) + tvLyrics.totalPaddingTop).toFloat()
    }

    private fun maxScroll(): Int = Math.max(0, tvLyrics.height - lyricScrollView.height)

    private fun clampScroll(y: Float): Float = Math.max(0f, Math.min(maxScroll().toFloat(), y))

    private companion object {
        /** Reads the lyrics of a new track, one track at a time. */
        private val lyricsThread = Executors.newSingleThreadExecutor { r -> Thread(r, "y1-lyrics") }

        /** Full-width lyrics: about the size of the iPod list text, so a line reads from arm's length. */
        const val TEXT_SIZE_SP = 22f

        /** Synced lyrics: one line has the screen for itself. */
        const val ONE_LINE_SIZE_SP = 30f
        const val ONE_LINE_CHECK_MS = 100L
        const val SIDE_PADDING = 24
        /** Text size of a romanised line under its original line (setting Original + Romanized). */
        const val ROMANISED_SIZE = 0.8f
    }
}
