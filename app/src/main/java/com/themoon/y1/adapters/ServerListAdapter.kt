package com.themoon.y1.adapters

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import com.themoon.y1.lists.ArtRow
import com.themoon.y1.lists.RowTexts
import com.themoon.y1.managers.Unplayable
import com.themoon.y1.sync.subsonic.ServerRow
import com.themoon.y1.sync.subsonic.SubsonicCovers
import com.themoon.y1.views.ClassyMetrics
import com.themoon.y1.views.ListItemViewFactory

/**
 * [isHere]: all of it is on the player (the green check). [text] comes before the second line ("3/12"). [selected]: the
 * row shows a box, with a check when true; null while the user selects nothing.
 */
class Mark(val isHere: Boolean, val text: String = "", val selected: Boolean? = null)

/** The rows of a server list: plain name rows (artists), or rows with a cover, a second line or a time. */
class ServerListAdapter(
    private val context: Context,
    private val rows: List<ServerRow>,
    private val covers: SubsonicCovers,
    private val clickFeedback: () -> Unit,
    private val onOpen: (position: Int, row: ServerRow) -> Unit,
    /** How much of the row is on the player. It can change while the list shows ([refreshMarks]). */
    private val mark: (row: ServerRow) -> Mark,
    /** The hold on a row; false when the row has no options. */
    private val onHold: (row: ServerRow) -> Boolean
) : BaseAdapter(), RowTexts {

    /** The rows that the views show now. */
    private val bound = HashMap<ArtRow, ServerRow>()

    /** Shows the marks again, only in the views: a new layout of the list would lose the selected row. */
    fun refreshMarks() {
        for ((art, row) in bound) bind(art, row)
    }

    private fun bind(art: ArtRow, row: ServerRow) {
        val mark = mark(row)
        art.bind(row.title, listOf(mark.text, row.line2).filter { it.isNotEmpty() }.joinToString(" • "), row.time)
        art.setHere(mark.isHere)
        art.setSelected(mark.selected)
        art.setGrey(row.song?.let(Unplayable::isMarked) == true)
    }

    override fun getCount(): Int = rows.size
    /** The text: Back finds the row again by it (ListRows). */
    override fun getItem(position: Int): Any = rows[position].title
    override fun getItemId(position: Int): Long = position.toLong()
    override fun rowText(position: Int): String? = rows[position].title

    override fun getViewTypeCount(): Int = 2
    override fun getItemViewType(position: Int): Int = if (isPlain(rows[position])) 0 else 1

    private fun isPlain(row: ServerRow) = row.cover == null && row.time == null && row.line2.isEmpty()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = rows[position]
        val view = if (isPlain(row)) plainRow(convertView, row) else artRow(convertView, row)
        view.setOnClickListener {
            clickFeedback()
            onOpen(position, row)
        }
        view.setOnLongClickListener {
            onHold(row).also { if (it) clickFeedback() }
        }
        return view
    }

    private fun artRow(convertView: View?, row: ServerRow): View {
        val art = ArtRow.of(convertView, context)
        bound[art] = row
        bind(art, row)
        val cover = row.cover
        if (cover == null) {
            art.image.tag = null // a cover that is still on its way does not go into this row
            art.image.visibility = View.GONE
        } else {
            art.image.visibility = View.VISIBLE
            covers.show(cover, art.image)
        }
        return art.view
    }

    private fun plainRow(convertView: View?, row: ServerRow): View {
        if (convertView != null && convertView.tag == PLAIN) {
            ((convertView as LinearLayout).getChildAt(1) as TextView).text = row.title
            return convertView
        }
        return ListItemViewFactory.createListButtonWithIcon(context, "", row.title).apply {
            tag = PLAIN
            val height = (ClassyMetrics.ROW_HEIGHT * resources.displayMetrics.density).toInt()
            layoutParams = AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, height)
        }
    }

    private companion object {
        const val PLAIN = "plain_row"
    }
}
