package notesync.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import notesync.app.NotesApp
import notesync.app.R
import notesync.app.data.CHECKLIST
import notesync.app.data.COUNTER
import notesync.app.data.Notes
import notesync.app.data.Record
import notesync.app.data.TEXT
import notesync.app.data.linesWith
import notesync.app.data.marksIn
import notesync.app.data.searchWords

private const val PINNED_ROWS = 12
private const val MAX_REMINDERS = 3
private val PreviewHeight = 180.dp
private val LineStart = Regex("""^[#>\-*\s]+""")

@Composable
fun ListScreen(
    notes: Notes,
    listState: LazyListState,
    messages: Messages,
    files: BackupFiles,
    // Copied images, into a new note
    onPaste: () -> Unit,
    syncState: String?,
    onSync: () -> Unit,
    onAddShared: () -> Unit,
    // Null for everyone but the admin
    onPeople: (() -> Unit)?,
    startSearch: Boolean,
    onSearching: () -> Unit,
    now: Long,
    light: Boolean,
    onLight: (Boolean) -> Unit,
    onOpen: (id: String, isNew: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lock = (context.applicationContext as NotesApp).lock
    var inBin by rememberSaveable { mutableStateOf(false) }
    var words by rememberSaveable { mutableStateOf<String?>(null) }
    var chosenTag by rememberSaveable { mutableStateOf<String?>(null) }
    var toDelete by remember { mutableStateOf<List<String>>(emptyList()) }
    // The notes that are selected, or null while none can be
    var selected by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var askTags by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    val tags = notes.tags()
    val tag = tags.find { it.equals(chosenTag, ignoreCase = true) }?.takeIf { !inBin }
    LaunchedEffect(startSearch) {
        if (startSearch) {
            inBin = false
            selected = null
            askTags = false
            words = ""
            onSearching()
        }
    }
    val searched = remember(words) { searchWords(words.orEmpty()) }
    val shown = (if (inBin) notes.bin() else notes.list())
        .filter { (tag == null || notes.hasTag(it, tag)) && notes.matches(it, searched) }
        .associateBy { it.id }
    val reorder = rememberReorder(listState)
    val order = reorder.order?.filter { it in shown }.orEmpty()
    // While dragging only the group that is dragged is in the new order
    val ids = if (order.isEmpty()) shown.keys.toList() else shown.keys.filter { it !in order }.let { rest ->
        if (shown[order.first()]?.flag("pinned") == true) order + rest else rest + order
    }

    // Only those that a search or a tag doesn't hide, so nothing is changed unseen
    val chosen = selected?.filter { it in shown }

    BackHandler(inBin || words != null || selected != null) {
        if (selected != null) selected = null else if (words != null) words = null else inBin = false
    }

    Column(Modifier.fillMaxSize().statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopRow {
            val search = words
            if (chosen != null) {
                val pinned = chosen.isNotEmpty() && chosen.all { shown.getValue(it).flag("pinned") }
                IconAction(R.drawable.ic_close, stringResource(R.string.stop_selecting), { selected = null }, Modifier.padding(start = 6.dp))
                Caps(stringResource(R.string.selected_count, chosen.size), Modifier.weight(1f).padding(start = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }, MaterialTheme.typography.labelLarge)
                if (chosen.isNotEmpty()) {
                    val delete = {
                        notes.update(chosen, "trashed" to System.currentTimeMillis())
                        selected = null
                        messages.show(resources.getQuantityString(R.plurals.notes_to_bin, chosen.size, chosen.size)) { notes.update(chosen, "trashed" to 0) }
                    }
                    Box(Modifier.clickable(role = Role.Button, onClick = delete).heightIn(min = 48.dp).padding(horizontal = 12.dp), Alignment.Center) {
                        Caps(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                }
                MenuAction(R.drawable.ic_more, stringResource(R.string.menu)) {
                    listOfNotNull(
                        Choice(R.string.select_all) { selected = ids },
                        Choice(if (pinned) R.string.unpin else R.string.pin) {
                            notes.update(chosen, "pinned" to !pinned)
                            selected = null
                        }.takeIf { chosen.isNotEmpty() },
                        Choice(R.string.add_tags) { askTags = true }.takeIf { chosen.isNotEmpty() },
                    )
                }
            } else if (search != null) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                PlainField(
                    search, { words = it }, stringResource(R.string.search), Modifier.weight(1f).padding(start = SidePadding).focusRequester(focus),
                    stringResource(R.string.search), singleLine = true, keyboard = KeyboardOptions(imeAction = ImeAction.Search),
                )
                IconAction(R.drawable.ic_close, stringResource(R.string.close_search), { words = null })
            } else {
                if (inBin) {
                    IconAction(R.drawable.ic_back, stringResource(R.string.back), { inBin = false }, Modifier.padding(start = 6.dp))
                }
                Caps(
                    stringResource(if (inBin) R.string.bin else R.string.notes),
                    Modifier.padding(start = if (inBin) 6.dp else SidePadding, end = 12.dp).semantics { heading() },
                    MaterialTheme.typography.labelLarge,
                )
                Caps(syncState.orEmpty(), Modifier.weight(1f), MaterialTheme.typography.labelSmall, MaterialTheme.colorScheme.onSurfaceVariant)
                IconAction(R.drawable.ic_search, stringResource(R.string.search), { words = "" })
                if (!inBin) {
                    MenuAction(R.drawable.ic_add, stringResource(R.string.new_note)) {
                        listOf(R.string.text_note to TEXT, R.string.checklist to CHECKLIST, R.string.counter to COUNTER).map { (name, type) ->
                            Choice(name) { onOpen(notes.addNote(type, tag), true) }
                        } + listOfNotNull(Choice(R.string.paste_image, divider = true, action = onPaste).takeIf { context.hasCopiedImage() })
                    }
                }
                MenuAction(R.drawable.ic_more, stringResource(R.string.menu)) {
                    if (inBin) {
                        listOf(Choice(R.string.empty_bin) { toDelete = notes.bin().map { it.id } })
                    } else {
                        listOfNotNull(
                            Choice(R.string.bin) { inBin = true },
                            Choice(R.string.select_notes) { selected = emptyList() }.takeIf { ids.size > 1 },
                            Choice(R.string.sync, action = onSync),
                            Choice(R.string.add_shared, action = onAddShared),
                            onPeople?.let { Choice(R.string.people, action = it) },
                            Choice(R.string.import_short, divider = true, action = files.open),
                            Choice(R.string.save_backup, action = files.save),
                            Choice(R.string.export_markdown, action = files.export),
                            files.weekly?.let { Choice(R.string.weekly_backup, it, action = files.onWeekly) },
                            Choice(R.string.app_lock, lock.isOn) {
                                if (lock.isPossible) {
                                    lock.turn(!lock.isOn)
                                    messages.show(resources.getString(if (lock.isOn) R.string.lock_on else R.string.lock_off))
                                } else {
                                    messages.show(resources.getString(R.string.lock_impossible))
                                }
                            },
                            Choice(R.string.light_theme, light, divider = true) { onLight(!light) },
                            Choice(R.string.about) { showAbout = true },
                        )
                    }
                }
            }
        }
        if (tags.isNotEmpty() && !inBin) {
            Tags(tags, tag) { chosenTag = it }
        }
        if (!inBin) {
            // The others come up once these are done
            for (note in notes.list().filter { it.number("remind") in 1..now }.sortedBy { it.number("remind") }.take(MAX_REMINDERS)) {
                Reminder(notes, note, messages) { onOpen(note.id, false) }
            }
        }
        if (ids.isEmpty()) {
            val isStart = !inBin && words.isNullOrBlank()
            Empty(
                stringResource(if (isStart) R.string.no_notes else if (words.isNullOrBlank()) R.string.bin_empty else R.string.nothing_found),
                if (isStart) ({ onOpen(notes.addNote(CHECKLIST, null), true) }) else null,
                files.open,
            )
            return@Column
        }
        LazyColumn(
            Modifier.page().weight(1f),
            listState,
            contentPadding = PaddingValues(bottom = 32.dp + WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues().calculateBottomPadding()),
        ) {
            items(ids, { it }) { id ->
                val note = shown.getValue(id)
                val group = shown.values.filter { it.flag("pinned") == note.flag("pinned") }.map { it.id }
                val moved = Modifier.movedBy(reorder, id).background(MaterialTheme.colorScheme.background)
                Column((if (reorder.dragged == id) moved else moved.animateItem()).fillMaxWidth()) {
                    HorizontalDivider(Modifier.padding(horizontal = SidePadding), color = MaterialTheme.colorScheme.outlineVariant)
                    if (inBin) {
                        BinEntry(notes, note, searched, { notes.update(id, "trashed" to 0) }, { toDelete = listOf(id) })
                    } else {
                        // Moving among notes that a search or a tag hides would put it in unexpected places
                        val canMove = tag == null && words.isNullOrBlank() && chosen == null
                        Entry(notes, note, searched, reorder, group, canMove, chosen?.contains(id), messages) {
                            if (chosen == null) onOpen(id, false) else selected = if (id in chosen) chosen - id else chosen + id
                        }
                    }
                }
            }
        }
    }

    if (showAbout) {
        AboutBox(messages, { showAbout = false })
    }
    if (askTags && chosen != null) {
        TagsBox({ askTags = false }) {
            notes.addTags(chosen, it)
            askTags = false
            selected = null
            messages.show(resources.getString(R.string.tags_added))
        }
    }
    if (toDelete.isNotEmpty()) {
        val extra = if (toDelete.any(notes::isShared)) stringResource(R.string.shared_stays) else ""
        DeleteQuestion(R.plurals.delete_many, toDelete.size, { toDelete = emptyList() }, extra) {
            notes.delete(toDelete)
            // It may offer to undo what is gone now
            messages.clear()
            toDelete = emptyList()
        }
    }
}

@Composable
private fun Tags(tags: List<String>, chosen: String?, onChoose: (String?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.page().horizontalScroll(rememberScrollState()).padding(horizontal = SidePadding - 8.dp)) {
        for (tag in listOf(null) + tags) {
            Box(
                Modifier.selectable(tag == chosen, role = Role.Tab) { onChoose(tag) }.heightIn(min = 48.dp).padding(horizontal = 8.dp),
                Alignment.Center,
            ) {
                Caps(tag ?: stringResource(R.string.all), color = if (tag == chosen) colors.onSurface else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Empty(text: String, onNew: (() -> Unit)?, onImport: () -> Unit) {
    Column(
        Modifier.page().padding(SidePadding).padding(top = 140.dp),
        Arrangement.spacedBy(24.dp),
        Alignment.CenterHorizontally,
    ) {
        Caps(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onNew != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LineButton(stringResource(R.string.new_checklist), onNew, strong = true)
                LineButton(stringResource(R.string.import_short), onImport)
            }
        }
    }
}

// Without a title the first words of the note stand in
fun nameOf(notes: Notes, note: Record): String = note.text("title")
    .ifEmpty { note.text("body").trim().lineSequence().first().replace(LineStart, "").take(80) }
    .ifEmpty { notes.rows(note.id).firstOrNull()?.text("text").orEmpty() }

@Composable
private fun NameLine(notes: Notes, note: Record, searched: List<String>) {
    val name = nameOf(notes, note)
    val rows = notes.rows(note.id)
    val open = rows.count { !it.flag("done") }
    val images = notes.imagesOf(note.id).size
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        Text(
            if (name.isEmpty()) AnnotatedString(stringResource(if (images > 0) R.string.image else R.string.untitled)) else marked(name, searched),
            Modifier.weight(1f),
            if (name.isEmpty() && images == 0) muted else Color.Unspecified,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium,
        )
        val remind = note.number("remind").takeIf { it > System.currentTimeMillis() }?.let { formatTime(LocalContext.current, it) }
        val info = listOfNotNull(
            if (notes.isShared(note.id)) stringResource(R.string.shared) else null,
            remind,
            if (images > 0) pluralStringResource(R.plurals.images, images, images) else null,
            if (note.text("type") != CHECKLIST || rows.isEmpty()) null else if (open == 0) stringResource(R.string.done) else stringResource(R.string.open_count, open),
        )
        if (info.isNotEmpty()) {
            Caps(info.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = muted)
        }
    }
}

// The words of the search stand out
@Composable
private fun marked(text: String, searched: List<String>): AnnotatedString {
    val color = MaterialTheme.colorScheme.onSurface
    return remember(text, searched, color) {
        buildAnnotatedString {
            append(text)
            for ((start, end) in marksIn(text, searched)) {
                addStyle(SpanStyle(color = color, background = color.copy(alpha = 0.24f)), start, end)
            }
        }
    }
}

// Where the words of the search are in a note, besides its name
@Composable
private fun Hits(notes: Notes, note: Record, searched: List<String>) {
    val name = nameOf(notes, note)
    val rows = notes.rows(note.id)
    val found = remember(note, rows, searched) {
        linesWith(note.text("body").split('\n') + rows.map { it.text("text") } + note.list("tags").map { "#$it" }, searched).filter { it != name }
    }
    for (line in found) {
        Text(
            marked(line, searched), Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
        )
    }
}

// isSelected: null while notes can't be selected
@Composable
private fun Entry(notes: Notes, note: Record, searched: List<String>, reorder: Reorder, group: List<String>, canMove: Boolean, isSelected: Boolean?, messages: Messages, onOpen: () -> Unit) {
    val resources = LocalResources.current
    val id = note.id
    val moveToBin = {
        notes.update(id, "trashed" to System.currentTimeMillis())
        messages.show(resources.getString(R.string.moved_to_bin)) { notes.update(id, "trashed" to 0) }
    }
    val index = group.indexOf(id)
    fun swapped(with: Int) = group.toMutableList().apply { add(with, removeAt(index)) }
    // Dragging and swiping, for those who can't do either
    val actions = listOfNotNull(
        CustomAccessibilityAction(stringResource(R.string.delete)) { moveToBin(); true },
        if (canMove && index > 0) CustomAccessibilityAction(stringResource(R.string.move_up)) { notes.moveTo(id, swapped(index - 1)); true } else null,
        if (canMove && index < group.lastIndex) CustomAccessibilityAction(stringResource(R.string.move_down)) { notes.moveTo(id, swapped(index + 1)); true } else null,
    )
    val drag = if (canMove) Modifier.dragToMove(reorder, id, group, longPress = true) { notes.moveTo(id, it) } else Modifier
    val react = if (isSelected == null) Modifier.clickable(onClick = onOpen) else Modifier.toggleable(isSelected, role = Role.Checkbox) { onOpen() }
    Row(
        Modifier
            .swipeAway(reorder.dragged == null && isSelected == null, moveToBin)
            .then(react)
            .then(drag)
            .semantics { if (isSelected == null) customActions = actions }
            .fillMaxWidth()
            .padding(horizontal = SidePadding, vertical = 14.dp),
        Arrangement.spacedBy(14.dp),
    ) {
        if (isSelected != null) {
            Square(isSelected, Modifier.padding(top = 3.dp))
        }
        Column(Modifier.weight(1f)) {
            NameLine(notes, note, searched)
            if (searched.isNotEmpty()) {
                Hits(notes, note, searched)
            } else if (note.flag("pinned") && isSelected == null) {
                PinnedContent(notes, note)
            }
        }
    }
}

@Composable
private fun PinnedContent(notes: Notes, note: Record) {
    val editable = !note.flag("readOnly")
    if (note.text("type") == TEXT) {
        if (note.text("title").isNotEmpty() && note.text("body").isNotBlank()) {
            val background = MaterialTheme.colorScheme.background
            // Fades out when there is more
            val fade = Modifier.drawWithContent {
                drawContent()
                if (size.height >= PreviewHeight.toPx() - 1) {
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, background), size.height * 0.6f, size.height))
                }
            }
            MarkdownView(note.text("body").take(2000), Modifier.padding(top = 8.dp).then(fade).heightIn(max = PreviewHeight).clipToBounds(), MaterialTheme.typography.bodyMedium, notes.ticker(note).takeIf { editable })
        }
        return
    }
    val isCounter = note.text("type") == COUNTER
    for (row in notes.rows(note.id).filter { isCounter || !it.flag("done") }.take(PINNED_ROWS)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!isCounter) {
                CheckSquare(row, { notes.update(row.id, "done" to it) }, editable)
            }
            Text(row.text("text"), Modifier.weight(1f).padding(vertical = 6.dp), style = MaterialTheme.typography.bodyLarge)
            if (isCounter) {
                CounterButtons(row, { notes.update(row.id, "count" to it) }, editable)
            }
        }
    }
    if (editable) {
        AddField(notes, note.id, Modifier.fillMaxWidth())
    }
}

// Every line becomes a row, and the keyboard stays for the next one
@Composable
fun AddField(notes: Notes, noteId: String, modifier: Modifier = Modifier, text: String? = null, onText: ((String) -> Unit)? = null) {
    val drafts = LocalDrafts.current
    val value = text ?: drafts[noteId].orEmpty()
    val change = onText ?: { if (it.isEmpty()) drafts.remove(noteId) else drafts[noteId] = it }
    PlainField(
        value,
        {
            if ('\n' in it) {
                notes.addRows(noteId, it)
                change("")
            } else {
                change(it)
            }
        },
        stringResource(R.string.add_row),
        modifier.padding(vertical = 12.dp),
        stringResource(R.string.add),
        keyboard = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
        actions = KeyboardActions {
            notes.addRows(noteId, value)
            change("")
        },
    )
}

@Composable
private fun BinEntry(notes: Notes, note: Record, searched: List<String>, onRestore: () -> Unit, onDelete: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = SidePadding, vertical = 14.dp)) {
        NameLine(notes, note, searched)
        if (searched.isNotEmpty()) {
            Hits(notes, note, searched)
        }
        Row(Modifier.padding(top = 12.dp), Arrangement.spacedBy(8.dp)) {
            LineButton(stringResource(R.string.restore), onRestore)
            LineButton(stringResource(R.string.delete), onDelete, danger = true)
            Spacer(Modifier)
        }
    }
}
