// Reminders, older versions of a note, and what another app shared
package notesync.app.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.launch
import notesync.app.Incoming
import notesync.app.R
import notesync.app.data.Notes
import notesync.app.data.PROJECT
import notesync.app.data.Record
import notesync.app.data.Version
import notesync.app.data.isNewer
import notesync.app.data.linkName
import notesync.app.data.newestVersion

private const val MORNING = 9
private const val EVENING = 18

fun formatTime(context: Context, time: Long): String =
    DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL)

private fun LocalDateTime.toMillis() = atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun at(days: Long, hour: Int) = LocalDateTime.now().toLocalDate().plusDays(days).atTime(LocalTime.of(hour, 0))

private val Repeats = listOf("" to R.string.once, "day" to R.string.every_day, "week" to R.string.every_week, "month" to R.string.every_month, "year" to R.string.every_year)

// The reminder shows while the app is open, not in the system
@Composable
fun RemindBox(notes: Notes, note: Record, messages: Messages, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val isLight = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val now = note.number("remind")
    var repeat by remember { mutableStateOf(note.text("repeat").substringBefore(':')) }
    val set = { time: Long ->
        val value = if (repeat == "month") "month:${Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).dayOfMonth}" else repeat
        notes.update(note.id, "remind" to time, "repeat" to if (time == 0L) "" else value)
        messages.show(if (time == 0L) resources.getString(R.string.reminder_removed) else resources.getString(R.string.reminder_set, formatTime(context, time)))
        onClose()
    }
    val pick = {
        val theme = if (isLight) android.R.style.Theme_DeviceDefault_Light_Dialog_Alert else android.R.style.Theme_DeviceDefault_Dialog_Alert
        val start = at(1, MORNING)
        DatePickerDialog(context, theme, { _, year, month, day ->
            TimePickerDialog(context, theme, { _, hour, minute -> set(LocalDateTime.of(year, month + 1, day, hour, minute).toMillis()) }, start.hour, 0, DateFormat.is24HourFormat(context)).show()
        }, start.year, start.monthValue - 1, start.dayOfMonth).show()
    }
    ActionBox(
        stringResource(R.string.remind_me),
        if (now > 0) stringResource(R.string.reminder_set, formatTime(context, now)) else stringResource(R.string.remind_text),
        onClose,
        listOfNotNull(
            Action(stringResource(R.string.cancel), onClick = onClose),
            Action(stringResource(R.string.remove)) { set(0) }.takeIf { now > 0 },
        ),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for ((value, name) in Repeats) {
                    Box(Modifier.selectable(value == repeat, role = Role.RadioButton) { repeat = value }.heightIn(min = 48.dp), Alignment.Center) {
                        Caps(stringResource(name), color = if (value == repeat) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            val evening = at(0, EVENING)
            if (evening > LocalDateTime.now()) {
                LineButton(stringResource(R.string.this_evening), { set(evening.toMillis()) }, Modifier.fillMaxWidth())
            }
            LineButton(stringResource(R.string.tomorrow_morning), { set(at(1, MORNING).toMillis()) }, Modifier.fillMaxWidth())
            LineButton(stringResource(R.string.in_a_week), { set(at(7, MORNING).toMillis()) }, Modifier.fillMaxWidth())
            LineButton(stringResource(R.string.pick_time), pick, Modifier.fillMaxWidth())
        }
    }
}

// One whose time has come. It stays on top of the list until it is done.
@Composable
fun Reminder(notes: Notes, note: Record, messages: Messages, onOpen: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val finish = {
        val next = notes.finishReminder(note.id)
        if (next > 0) {
            messages.show(resources.getString(R.string.again, formatTime(context, next)))
        }
    }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.page().padding(horizontal = SidePadding, vertical = 6.dp).border(1.dp, colors.outline).clickable(onClick = onOpen).padding(start = 14.dp),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Caps(stringResource(R.string.reminder_at, formatTime(LocalContext.current, note.number("remind"))), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Text(nameOf(notes, note).ifEmpty { stringResource(R.string.untitled) }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
        }
        LineButton(stringResource(R.string.done), finish, Modifier.padding(6.dp))
    }
}

@Composable
private fun <T> Choices(entries: List<T>, first: @Composable (T) -> Unit, second: ((T) -> String)?, onChoose: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    // The box around it scrolls as well, so this needs a limit
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
        items(entries) { entry ->
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { onChoose(entry) }.padding(vertical = 14.dp)) {
                first(entry)
                if (second != null) {
                    Text(second(entry), color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun Line(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)

@Composable
fun VersionsBox(notes: Notes, id: String, messages: Messages, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val versions = remember(id) { notes.versions(id) }
    var shown by remember { mutableStateOf<Version?>(null) }
    val version = shown
    if (version == null) {
        ActionBox(
            stringResource(R.string.older_versions), stringResource(if (versions.isEmpty()) R.string.versions_none else R.string.versions_text), onClose,
            listOf(Action(stringResource(R.string.close), strong = true, onClick = onClose)),
        ) {
            Choices(
                versions, { Line(stringResource(R.string.until, formatTime(context, it.until))) },
                { it.content.text.trim().lineSequence().first().ifEmpty { it.content.title } },
            ) { shown = it }
        }
        return
    }
    ActionBox(
        stringResource(R.string.until, formatTime(context, version.until)), version.content.title, { shown = null },
        listOf(
            Action(stringResource(R.string.back)) { shown = null },
            Action(stringResource(R.string.restore), strong = true) {
                notes.restore(id, version.content)
                messages.show(resources.getString(R.string.restored))
                onClose()
            },
        ),
    ) {
        SelectionContainer { Text(version.content.text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
    }
}

// onChoose gets the name for the link
@Composable
fun LinkBox(notes: Notes, id: String, onClose: () -> Unit, onChoose: (String) -> Unit) {
    val names = notes.list().filter { it.id != id }.map { linkName(it.text("title")) }.filter { it.isNotEmpty() }.distinct()
    ActionBox(
        stringResource(R.string.link_note), stringResource(if (names.isEmpty()) R.string.link_none else R.string.link_text), onClose,
        listOf(Action(stringResource(R.string.cancel), onClick = onClose)),
    ) {
        Choices(names, { Line(it) }, null, onChoose)
    }
}

// Rows that go to another list: first which ones, then where to. onMove(ids, null) = to a new list.
@Composable
fun MoveBox(notes: Notes, note: Record, onClose: () -> Unit, onMove: (rows: List<String>, target: Record?) -> Unit) {
    val rows = notes.rows(note.id)
    var chosen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var isChosen by rememberSaveable { mutableStateOf(false) }
    val cancel = Action(stringResource(R.string.cancel), onClick = onClose)
    if (isChosen) {
        ActionBox(stringResource(R.string.move_rows), stringResource(R.string.move_where), onClose, listOf(cancel)) {
            val lists = notes.list().filter { it.id != note.id && it.text("type") == note.text("type") && !it.flag("readOnly") }
            Choices(listOf(null) + lists, { Line(if (it == null) "+ ${stringResource(R.string.new_list)}" else nameOf(notes, it).ifEmpty { stringResource(R.string.untitled) }) }, null) {
                // In the order they are in now
                onMove(rows.map { row -> row.id }.filter { id -> id in chosen }, it)
            }
        }
        return
    }
    ActionBox(
        stringResource(R.string.move_rows), stringResource(R.string.move_which), onClose,
        listOfNotNull(cancel, Action(stringResource(R.string.next), strong = true) { isChosen = true }.takeIf { chosen.isNotEmpty() }),
    ) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
            items(rows, { it.id }) { row ->
                val checked = row.id in chosen
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { chosen = if (it) chosen + row.id else chosen - row.id }.heightIn(min = 48.dp),
                    Arrangement.spacedBy(14.dp),
                    Alignment.CenterVertically,
                ) {
                    Square(checked)
                    Line(row.text("text"))
                }
            }
        }
    }
}

@Composable
fun TagsBox(onClose: () -> Unit, onTags: (List<String>) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val finish = {
        val tags = tagsFrom(text)
        if (tags.isEmpty()) onClose() else onTags(tags)
    }
    Question(stringResource(R.string.add_tags), stringResource(R.string.add_tags_text), stringResource(R.string.add), onClose, finish) {
        PlainField(
            text, { text = it }, stringResource(R.string.tags), Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(14.dp),
            singleLine = true, keyboard = KeyboardOptions(imeAction = ImeAction.Done), actions = KeyboardActions { finish() },
        )
    }
}

fun tagsFrom(text: String): List<String> = text.split(',').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.distinct()

@Composable
fun AboutBox(messages: Messages, onClose: () -> Unit, newest: suspend () -> String? = ::newestVersion) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    var state by remember { mutableStateOf("") }
    var isAsking by remember { mutableStateOf(false) }
    var isOut by remember { mutableStateOf(false) }
    val open = { address: String ->
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, address.toUri()))
        } catch (_: ActivityNotFoundException) {
            messages.show(resources.getString(R.string.no_browser, address))
            onClose()
        }
    }
    val check = {
        if (!isAsking) {
            isAsking = true
            state = resources.getString(R.string.update_asking)
            scope.launch {
                val found = newest()
                isAsking = false
                isOut = found != null && isNewer(found, version)
                state = if (found == null) resources.getString(R.string.update_failed) else if (isOut) resources.getString(R.string.update_out, found) else resources.getString(R.string.update_none)
            }
        }
        Unit
    }
    ActionBox(
        "NoteSync $version", stringResource(R.string.about_text), onClose,
        listOf(
            Action(stringResource(R.string.source_code)) { open(PROJECT) },
            if (isOut) Action(stringResource(R.string.download), strong = true) { open("$PROJECT/releases/latest") } else Action(stringResource(R.string.check_updates), onClick = check),
            Action(stringResource(R.string.close), strong = !isOut, onClick = onClose),
        ),
    ) {
        if (state.isNotEmpty()) {
            Text(state, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

// Where to put what another app shared. onChoose(null) = into a new note.
@Composable
fun IncomingBox(notes: Notes, incoming: Incoming, onCancel: () -> Unit, onChoose: (String?) -> Unit) {
    val text = incoming.text.trim().let { if (it.length > 120) "${it.take(120)}…" else it }
    val count = incoming.images.size
    val preview = listOfNotNull(text.ifEmpty { null }, if (count > 0) pluralStringResource(R.plurals.images, count, count) else null).joinToString("\n")
    ActionBox(stringResource(R.string.add_to), preview, onCancel, listOf(Action(stringResource(R.string.cancel), onClick = onCancel))) {
        val list = listOf(null) + notes.list().filter { !it.flag("readOnly") }
        Choices(list, { note -> Line(if (note == null) "+ ${stringResource(R.string.new_note)}" else nameOf(notes, note).ifEmpty { stringResource(R.string.untitled) }) }, null) { onChoose(it?.id) }
    }
}
