package notesync.app.ui

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import notesync.app.R
import notesync.app.data.CHECKLIST
import notesync.app.data.COUNTER
import notesync.app.data.Notes
import notesync.app.data.Record
import notesync.app.data.TEXT
import notesync.app.data.rowsIn

@Composable
fun NoteScreen(notes: Notes, note: Record, isNew: Boolean, scope: CoroutineScope, messages: Messages, finish: MutableState<() -> Unit>, onShare: () -> Unit, onOpen: (id: String) -> Unit, onClose: () -> Unit) {
    val id = note.id
    val type = note.text("type")
    val readOnly = note.flag("readOnly")
    val rows = notes.rows(id)
    val open = if (type == CHECKLIST) rows.filter { !it.flag("done") } else rows
    val done = if (type == CHECKLIST) rows.filter { it.flag("done") } else emptyList()
    var showDone by rememberSaveable { mutableStateOf(true) }
    var formatted by rememberSaveable(id) { mutableStateOf(!isNew && note.text("body").isNotEmpty()) }
    var newRow by rememberSaveable(id) { mutableStateOf("") }
    // Tags are read when the field is left, so a half-typed one doesn't become a tag
    var newTags by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var askDeleteDone by remember { mutableStateOf(false) }
    var askLink by rememberSaveable { mutableStateOf(false) }
    val firstTitle = rememberSaveable(id) { note.text("title") }
    // Links get a new title when the note is closed
    val linked = notes.linksTo(id, firstTitle.ifEmpty { note.text("title") })
    // Only the place of the cursor is kept when the phone is rotated: a long text would be too much
    var cursor by rememberSaveable(id) { mutableIntStateOf(0) }
    var typed by remember(id) { mutableStateOf(note.text("body").let { TextFieldValue(it, TextRange(cursor.coerceAtMost(it.length))) }) }
    // Changed elsewhere, for example by a sync: the cursor stays about where it was
    val body = note.text("body").let { if (it == typed.text) typed else TextFieldValue(it, TextRange(typed.selection.end.coerceAtMost(it.length))) }
    val putLink = { name: String ->
        val at = body.selection.end
        val isOpen = body.text.startsWith("[[", at - 2)
        val link = if (isOpen) "$name]]" else "[[$name]]"
        typed = TextFieldValue(body.text.replaceRange(at, at, link), TextRange(at + link.length))
        cursor = at + link.length
        notes.update(id, "body" to typed.text)
        askLink = false
    }
    var showRemind by rememberSaveable { mutableStateOf(false) }
    var showVersions by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val reorder = rememberReorder(listState)
    val titleFocus = remember { FocusRequester() }

    val saveTags = {
        newTags?.let { text ->
            notes.update(id, "tags" to tagsFrom(text))
            newTags = null
        }
    }
    val finishNow = {
        saveTags()
        // A row that was typed but not confirmed
        notes.addRows(id, newRow)
        newRow = ""
        notes.deleteIfEmpty(id)
        notes.renameLinks(firstTitle, notes.get(id)?.text("title").orEmpty())
    }
    val close = {
        finishNow()
        onClose()
    }
    DisposableEffect(id) {
        onDispose { finish.value = {} }
    }
    SideEffect { finish.value = finishNow }
    val resources = LocalResources.current
    val convert = {
        notes.addRows(id, newRow)
        newRow = ""
        val before = notes.convert(id)
        // A list becomes tasks, and those are for ticking
        formatted = before.body == null
        messages.show(resources.getString(if (before.body == null) R.string.now_note else R.string.now_checklist)) { notes.restore(id, before) }
    }
    val canConvert = type != COUNTER && !readOnly && (rows.isNotEmpty() || newRow.isNotBlank() || rowsIn(note.text("body"), isNote = true).isNotEmpty())
    var askMove by rememberSaveable { mutableStateOf(false) }
    val startMove = {
        notes.addRows(id, newRow)
        newRow = ""
        askMove = true
    }
    val canMove = type != TEXT && !readOnly && (rows.isNotEmpty() || newRow.isNotBlank())
    val nothingToShare = stringResource(R.string.nothing_to_share)
    val share = {
        saveTags()
        notes.addRows(id, newRow)
        newRow = ""
        if (notes.isEmpty(id)) messages.show(nothingToShare) else onShare()
    }
    BackHandler(onBack = close)
    val context = LocalContext.current
    val addImages = { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            scope.launch { context.addImages(notes, id, uris, messages) }
        }
    }
    val pickImages = rememberLauncherForActivityResult(PickMultipleVisualMedia()) { addImages(it) }
    var shownImage by rememberSaveable(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id) {
        if (isNew && note.text("title").isEmpty()) {
            titleFocus.requestFocus()
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopRow {
            IconAction(R.drawable.ic_back, stringResource(R.string.back), close, Modifier.padding(start = 6.dp))
            Spacer(Modifier.weight(1f))
            if (type == TEXT) {
                Box(Modifier.clickable(role = Role.Button) { formatted = !formatted }.heightIn(min = 48.dp).padding(horizontal = 12.dp), Alignment.Center) {
                    Caps(stringResource(if (formatted) R.string.edit else R.string.view), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val pinned = note.flag("pinned")
            IconAction(
                if (pinned) R.drawable.ic_pin_filled else R.drawable.ic_pin,
                stringResource(if (pinned) R.string.unpin else R.string.pin),
                { notes.update(id, "pinned" to !pinned) },
            )
            NoteMenu(notes, id, readOnly, done, messages, { askDeleteDone = true }, share, { showRemind = true }, { showVersions = true }, { pickImages.launch(PickVisualMediaRequest(ImageOnly)) }, { addImages(context.copiedImages()) }, { askLink = true }.takeIf { type == TEXT && !formatted }, convert.takeIf { canConvert }, startMove.takeIf { canMove }, close)
        }
        LazyColumn(
            Modifier.page().weight(1f),
            listState,
            contentPadding = PaddingValues(bottom = 32.dp + WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues().calculateBottomPadding()),
        ) {
            item("title") {
                val focus = LocalFocusManager.current
                PlainField(
                    note.text("title"),
                    {
                        // A new list begins with its title, so that is where a copied one is pasted
                        if (type != TEXT && note.text("title").isEmpty() && '\n' in it.trim()) {
                            notes.addRows(id, it)
                        } else {
                            notes.update(id, "title" to it.replace('\n', ' '))
                        }
                    },
                    stringResource(R.string.title),
                    Modifier.fillMaxWidth().padding(horizontal = SidePadding, vertical = 8.dp).focusRequester(titleFocus), stringResource(R.string.title),
                    MaterialTheme.typography.headlineSmall, readOnly = readOnly,
                    keyboard = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                    actions = KeyboardActions { focus.moveFocus(FocusDirection.Down) },
                )
            }
            val hints = listOfNotNull(
                R.string.conflict_note.takeIf { note.text("conflictOf").isNotEmpty() },
                R.string.read_only_note.takeIf { readOnly },
            )
            items(hints, { "hint-$it" }) {
                Text(stringResource(it), Modifier.padding(horizontal = SidePadding, vertical = 4.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            items(notes.imagesOf(id), { it.id }) { image ->
                NoteImage(notes, image) { shownImage = image.id }
            }
            if (type == TEXT) {
                item("body") {
                    val place = Modifier.fillMaxWidth().padding(horizontal = SidePadding, vertical = 8.dp).heightIn(min = 240.dp)
                    if (formatted) {
                        SelectionContainer { MarkdownView(body.text, place, onTask = notes.ticker(note).takeIf { !readOnly }) }
                    } else {
                        val change = { new: TextFieldValue ->
                            val at = new.selection.end
                            askLink = new.text.length == body.text.length + 1 && new.selection.collapsed && new.text.startsWith("[[", at - 2)
                            typed = new
                            cursor = at
                            if (new.text != body.text) {
                                notes.update(id, "body" to new.text)
                            }
                        }
                        BodyField(body, change, stringResource(R.string.text), stringResource(R.string.write), place, readOnly)
                    }
                }
            } else {
                val byId = open.associateBy { it.id }
                val openIds = byId.keys.toList()
                items(reorder.order?.filter { it in byId } ?: openIds, { it }) { rowId ->
                    val moved = Modifier.movedBy(reorder, rowId).background(MaterialTheme.colorScheme.background)
                    NoteRow(notes, byId.getValue(rowId), type, readOnly, reorder, openIds, messages, if (reorder.dragged == rowId) moved else moved.animateItem())
                }
                if (!readOnly) {
                    item("add") {
                        AddField(notes, id, Modifier.fillMaxWidth().padding(horizontal = SidePadding), newRow) { newRow = it }
                    }
                }
                if (done.isNotEmpty()) {
                    item("done") {
                        Box(Modifier.fillMaxWidth().clickable(role = Role.Button) { showDone = !showDone }.heightIn(min = 48.dp).padding(horizontal = SidePadding), Alignment.CenterStart) {
                            Caps(stringResource(R.string.done_count, done.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                items(if (showDone) done else emptyList(), { it.id }) { row ->
                    NoteRow(notes, row, type, readOnly, reorder, emptyList(), messages, Modifier.animateItem())
                }
            }
            item("tags") { TagsField(newTags ?: note.list("tags").joinToString(", "), readOnly, { newTags = it }, { saveTags() }) }
            if (linked.isNotEmpty()) {
                item("linked") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = SidePadding)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Caps(stringResource(R.string.linked_from), Modifier.padding(top = 16.dp, bottom = 4.dp), MaterialTheme.typography.labelSmall, MaterialTheme.colorScheme.onSurfaceVariant)
                        for (from in linked) {
                            Box(Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(from.id) }.heightIn(min = 48.dp), Alignment.CenterStart) {
                                Text(nameOf(notes, from).ifEmpty { stringResource(R.string.untitled) }, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }

    shownImage?.let(notes::get)?.let { image ->
        ImageBox(notes, image, readOnly, scope, messages) { shownImage = null }
    }
    if (askLink) {
        LinkBox(notes, id, { askLink = false }, putLink)
    }
    if (askMove && type != TEXT) {
        MoveBox(notes, note, { askMove = false }) { moved, target ->
            askMove = false
            val list = target?.id ?: notes.addNote(type, null).also { notes.addTags(listOf(it), note.list("tags")) }
            val back = notes.moveRows(moved.map { it to null }, list)
            val name = target?.text("title").orEmpty()
            val text = if (target == null) resources.getString(R.string.moved_new) else if (name.isEmpty()) resources.getString(R.string.moved) else resources.getString(R.string.moved_to, name)
            if (back.isEmpty()) {
                // A sync changed or removed them meanwhile
                if (target == null) {
                    notes.deleteIfEmpty(list)
                }
                messages.show(resources.getString(R.string.moved_nothing))
            } else {
                messages.show(text) {
                    // Without a title and without rows it went to the bin when it was closed, or away for good
                    notes.update(id, "trashed" to 0)
                    if (notes.moveRows(back, id).isEmpty()) {
                        messages.show(resources.getString(R.string.moved_stay))
                    } else if (target == null) {
                        notes.deleteIfEmpty(list)
                    }
                }
            }
        }
    }
    if (showRemind) {
        RemindBox(notes, note, messages) { showRemind = false }
    }
    if (showVersions) {
        VersionsBox(notes, id, messages) { showVersions = false }
    }
    if (askDeleteDone) {
        DeleteQuestion(R.plurals.delete_rows, done.size, { askDeleteDone = false }) {
            notes.update(done.map { it.id }, "gone" to true)
            askDeleteDone = false
        }
    }
}

@Composable
private fun NoteMenu(
    notes: Notes,
    id: String,
    readOnly: Boolean,
    done: List<Record>,
    messages: Messages,
    onDeleteDone: () -> Unit,
    onShare: () -> Unit,
    onRemind: () -> Unit,
    onVersions: () -> Unit,
    onAddImage: () -> Unit,
    onPasteImage: () -> Unit,
    // Null where there is no text to put it into
    onLink: (() -> Unit)?,
    // Null for what can't become a list or a text
    onConvert: (() -> Unit)?,
    // Null without rows
    onMove: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    MenuAction(R.drawable.ic_more, stringResource(R.string.menu)) {
        listOfNotNull(
            Choice(R.string.copy_text) {
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText(null, notes.plainText(id)).toClipEntry())
                    messages.show(resources.getString(R.string.copied))
                }
            },
            Choice(R.string.share, action = onShare),
            Choice(R.string.remind_me, true.takeIf { (notes.get(id)?.number("remind") ?: 0) > 0 }, action = onRemind),
            Choice(R.string.add_image, divider = true, action = onAddImage).takeIf { !readOnly },
            Choice(R.string.paste_image, action = onPasteImage).takeIf { !readOnly && context.hasCopiedImage() },
            onLink?.let { Choice(R.string.link_note, action = it) }.takeIf { !readOnly },
            onConvert?.let { Choice(if (notes.get(id)?.text("type") == TEXT) R.string.make_checklist else R.string.make_note, action = it) },
            onMove?.let { Choice(R.string.move_rows, action = it) },
            Choice(R.string.older_versions, action = onVersions).takeIf { !readOnly },
            Choice(R.string.read_only, readOnly, divider = readOnly) { notes.update(id, "readOnly" to !readOnly) },
            Choice(R.string.uncheck_all, divider = true) { notes.update(done.map { it.id }, "done" to false) }.takeIf { done.isNotEmpty() && !readOnly },
            Choice(R.string.delete_done, action = onDeleteDone).takeIf { done.isNotEmpty() && !readOnly },
            Choice(R.string.delete, divider = true) {
                onClose()
                if (notes.get(id) != null) {
                    notes.update(id, "trashed" to System.currentTimeMillis())
                    messages.show(resources.getString(R.string.moved_to_bin)) { notes.update(id, "trashed" to 0) }
                }
            },
        )
    }
}

@Composable
private fun NoteRow(notes: Notes, row: Record, type: String, readOnly: Boolean, reorder: Reorder, ids: List<String>, messages: Messages, modifier: Modifier) {
    val resources = LocalResources.current
    val id = row.id
    val delete = {
        val bringBack = notes.deleteRow(id)
        messages.show(resources.getString(R.string.row_deleted), bringBack)
    }
    val index = ids.indexOf(id)
    fun swapped(with: Int) = ids.toMutableList().apply { add(with, removeAt(index)) }
    val actions = if (readOnly) emptyList() else listOfNotNull(
        CustomAccessibilityAction(stringResource(R.string.delete)) { delete(); true },
        if (index > 0) CustomAccessibilityAction(stringResource(R.string.move_up)) { notes.moveTo(id, swapped(index - 1)); true } else null,
        if (index in 0..<ids.lastIndex) CustomAccessibilityAction(stringResource(R.string.move_down)) { notes.moveTo(id, swapped(index + 1)); true } else null,
    )
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val isDone = type == CHECKLIST && row.flag("done")
    val focus = LocalFocusManager.current
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.swipeAway(!readOnly && reorder.dragged == null, delete).fillMaxWidth().padding(start = SidePadding, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (type == CHECKLIST) {
                CheckSquare(row, { notes.update(id, "done" to it) }, !readOnly)
            }
            PlainField(
                row.text("text"), { notes.update(id, "text" to it.replace('\n', ' ')) }, stringResource(R.string.row),
                Modifier.weight(1f).padding(vertical = 12.dp).semantics { customActions = actions },
                style = MaterialTheme.typography.bodyLarge.copy(textDecoration = if (isDone) TextDecoration.LineThrough else null),
                color = if (isDone) muted else MaterialTheme.colorScheme.onSurface,
                readOnly = readOnly,
                keyboard = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                actions = KeyboardActions { focus.moveFocus(FocusDirection.Down) },
            )
            if (type == COUNTER) {
                CounterButtons(row, { notes.update(id, "count" to it) }, !readOnly)
            }
            if (!readOnly && ids.size > 1) {
                // The screen reader has "move up" and "move down" instead
                Box(Modifier.dragToMove(reorder, id, ids, longPress = false) { notes.moveTo(id, it) }.size(48.dp), Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_handle), null, Modifier.size(18.dp), muted)
                }
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = SidePadding), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun TagsField(value: String, readOnly: Boolean, onChange: (String) -> Unit, onLeave: () -> Unit) {
    val focus = LocalFocusManager.current
    PlainField(
        value,
        onChange,
        stringResource(R.string.tags),
        Modifier.fillMaxWidth().padding(horizontal = SidePadding, vertical = 20.dp).onFocusChanged {
            if (!it.isFocused) {
                onLeave()
            }
        },
        stringResource(R.string.tags),
        MaterialTheme.typography.bodySmall,
        MaterialTheme.colorScheme.onSurfaceVariant,
        singleLine = true,
        readOnly = readOnly,
        keyboard = KeyboardOptions(imeAction = ImeAction.Done),
        actions = KeyboardActions { focus.clearFocus() },
    )
}
