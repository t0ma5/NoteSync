// A note on the home screen: see-through, with rows that can be ticked there
package tomato.notes.sync.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.text.SpannableString
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.widget.RemoteViewsCompat
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tomato.notes.sync.MainActivity
import tomato.notes.sync.NotesApp
import tomato.notes.sync.OPEN_NOTE
import tomato.notes.sync.R
import tomato.notes.sync.data.Block
import tomato.notes.sync.data.CHECKLIST
import tomato.notes.sync.data.COUNTER
import tomato.notes.sync.data.Inline
import tomato.notes.sync.data.Notes
import tomato.notes.sync.data.Record
import tomato.notes.sync.data.TEXT
import tomato.notes.sync.data.parseMarkdown

private const val TICK = "tomato.notes.sync.TICK"
private const val ROW = "row"
private const val MAX_ROWS = 100
private const val MAX_CHARS = 4000
// Android stops a widget that works longer than about 10 seconds
private const val SYNC_TIME = 8_000L

// How much of the wallpaper shows through
enum class Look(@param:StringRes val label: Int, @param:DrawableRes val background: Int) {
    CLEAR(R.string.look_clear, R.drawable.widget_clear),
    GLASS(R.string.look_glass, R.drawable.widget_glass),
    DARK(R.string.look_dark, R.drawable.widget_dark),
}

// Which note each widget shows, and how
class WidgetSettings(context: Context) {
    private val stored = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    fun note(widget: Int): String? = stored.getString("note-$widget", null)
    fun look(widget: Int): Look = Look.entries.find { it.name == stored.getString("look-$widget", null) } ?: Look.GLASS
    fun save(widget: Int, note: String, look: Look) = stored.edit().putString("note-$widget", note).putString("look-$widget", look.name).apply()
    fun forget(widget: Int) = stored.edit().remove("note-$widget").remove("look-$widget").apply()
}

class NoteWidget : AppWidgetProvider() {
    // Also every 30 minutes, so changes from other devices arrive without opening the app
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = work(context) { app, notes ->
        showWidgets(context, notes)
        withTimeoutOrNull(SYNC_TIME) { app.syncNow().join() }
    }

    override fun onDeleted(context: Context, ids: IntArray) = ids.forEach(WidgetSettings(context)::forget)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TICK) {
            super.onReceive(context, intent)
            return
        }
        val row = intent.getStringExtra(ROW) ?: return
        work(context) { app, notes ->
            notes.get(row)?.let { notes.update(row, "done" to !it.flag("done")) }
            showWidgets(context, notes)
            withTimeoutOrNull(SYNC_TIME) { app.syncNow().join() }
        }
    }

    private fun work(context: Context, block: suspend (NotesApp, Notes) -> Unit) {
        val app = context.applicationContext as NotesApp
        val pending = goAsync()
        app.scope.launch {
            try {
                block(app, app.waitForNotes())
            } finally {
                // Null when it is called directly
                pending?.finish()
            }
        }
    }
}

fun showWidgets(context: Context, notes: Notes) {
    val manager = AppWidgetManager.getInstance(context) ?: return
    for (widget in manager.getAppWidgetIds(ComponentName(context, NoteWidget::class.java))) {
        manager.updateAppWidget(widget, buildWidget(context, notes, widget))
    }
}

private fun buildWidget(context: Context, notes: Notes, widget: Int): RemoteViews {
    val settings = WidgetSettings(context)
    val views = RemoteViews(context.packageName, R.layout.widget)
    views.setInt(R.id.widget, "setBackgroundResource", settings.look(widget).background)
    val note = settings.note(widget)?.let(notes::current)?.let(notes::get)?.takeIf { it.number("trashed") == 0L }

    val title = note?.text("title").orEmpty()
    val isText = note?.text("type") == TEXT
    views.setTextViewText(R.id.widget_title, if (note == null) context.getString(R.string.choose_note) else title.ifEmpty { context.getString(R.string.untitled) })
    // A text without a title speaks for itself. A list needs something to tap that opens it.
    views.setViewVisibility(R.id.widget_title, if (isText && title.isEmpty()) View.GONE else View.VISIBLE)

    val open = if (note == null) {
        Intent(context, WidgetActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
    } else {
        Intent(context, MainActivity::class.java).putExtra(OPEN_NOTE, note.id)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    val flags = PendingIntent.FLAG_UPDATE_CURRENT
    val openIntent = PendingIntent.getActivity(context, widget, open, flags or PendingIntent.FLAG_IMMUTABLE)
    views.setOnClickPendingIntent(R.id.widget, openIntent)
    views.setOnClickPendingIntent(R.id.widget_title, openIntent)

    // The rows of a list all share one intent, which each of them completes. So it has to be changeable.
    val changeable = flags or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
    val canTick = note?.text("type") == CHECKLIST && !note.flag("readOnly")
    views.setPendingIntentTemplate(
        R.id.widget_rows,
        if (canTick) {
            PendingIntent.getBroadcast(context, widget, Intent(context, NoteWidget::class.java).setAction(TICK), changeable)
        } else {
            // Another request code, or it would replace the one above
            PendingIntent.getActivity(context, -widget, open, changeable)
        },
    )
    val items = RemoteViewsCompat.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1)
    note?.let { rowsOf(context, notes, it) }.orEmpty().forEachIndexed { i, row -> items.addItem(row.id?.hashCode()?.toLong() ?: i.toLong(), row.build(context)) }
    RemoteViewsCompat.setRemoteAdapter(context, views, widget, R.id.widget_rows, items.build())
    return views
}

// id: null = a line of a text. done: null = without a box.
class WidgetRow(val text: CharSequence, val id: String? = null, val done: Boolean? = null, val info: String = "") {
    fun build(context: Context) = RemoteViews(context.packageName, R.layout.widget_row).also { views ->
        views.setTextViewText(R.id.widget_row_text, text)
        views.setTextViewText(R.id.widget_row_info, info)
        views.setViewVisibility(R.id.widget_row_info, if (info.isEmpty()) View.GONE else View.VISIBLE)
        views.setViewVisibility(R.id.widget_row_box, if (done == null) View.GONE else View.VISIBLE)
        views.setImageViewResource(R.id.widget_row_box, if (done == true) R.drawable.widget_box_done else R.drawable.widget_box)
        views.setContentDescription(R.id.widget_row_box, if (done == true) context.getString(R.string.done) else null)
        views.setOnClickFillInIntent(R.id.widget_row, Intent().putExtra(ROW, id))
    }
}

fun rowsOf(context: Context, notes: Notes, note: Record): List<WidgetRow> {
    if (note.text("type") == TEXT) {
        return linesOf(parseMarkdown(note.text("body").take(MAX_CHARS))).take(MAX_ROWS)
    }
    val rows = notes.rows(note.id)
    if (note.text("type") == COUNTER) {
        return rows.take(MAX_ROWS).map { WidgetRow(it.text("text"), it.id, info = it.number("count").toString()) }
    }
    val (done, open) = rows.partition { it.flag("done") }
    return (open + done).take(MAX_ROWS).map { row ->
        val text = SpannableString(row.text("text"))
        if (row.flag("done")) {
            text.setSpan(StrikethroughSpan(), 0, text.length, 0)
        }
        WidgetRow(text, row.id, row.flag("done"))
    }.ifEmpty { listOf(WidgetRow(context.getString(R.string.empty_list))) }
}

private fun plain(content: List<Inline>): String = content.joinToString("") {
    when (it) {
        is Inline.Text -> it.text
        is Inline.Code -> it.text
        is Inline.Bold -> plain(it.content)
        is Inline.Italic -> plain(it.content)
        is Inline.Struck -> plain(it.content)
        is Inline.Link -> plain(it.content)
    }
}

private fun linesOf(blocks: List<Block>, indent: String = ""): List<WidgetRow> = blocks.flatMap { block ->
    when (block) {
        is Block.Paragraph -> listOf(WidgetRow(indent + plain(block.content)))
        is Block.Heading -> listOf(WidgetRow(SpannableString(plain(block.content)).apply { setSpan(StyleSpan(Typeface.BOLD), 0, length, 0) }))
        is Block.Code -> listOf(WidgetRow(block.text))
        is Block.Quote -> linesOf(block.content, "$indent  ")
        is Block.Rule -> listOf(WidgetRow("—"))
        is Block.Items -> block.items.flatMapIndexed { i, item ->
            val mark = when (item.done) {
                true -> "✓"
                false -> "○"
                null -> block.start?.let { "${it + i}." } ?: "•"
            }
            listOf(WidgetRow("$indent$mark ${plain(item.content)}")) + linesOf(item.nested, "$indent    ")
        }
    }
}
