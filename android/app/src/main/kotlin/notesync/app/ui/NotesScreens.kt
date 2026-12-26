package notesync.app.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.annotation.PluralsRes
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import notesync.app.BACKUP_TYPE
import notesync.app.Incoming
import notesync.app.NotesApp
import notesync.app.R
import notesync.app.SEARCH
import notesync.app.canSaveToDownloads
import notesync.app.data.Backup
import notesync.app.data.CHECKLIST
import notesync.app.data.Imported
import notesync.app.data.Keys
import notesync.app.data.MarkdownExport
import notesync.app.data.Notes
import notesync.app.data.NotesFile
import notesync.app.data.Sync
import notesync.app.data.TEXT
import notesync.app.data.importBackup
import notesync.app.data.importMarkdown
import notesync.app.data.importTomatoBackup
import notesync.app.data.isMarkdown
import notesync.app.data.openTomatoBackup

// Rows that are typed in a list on the first screen and not added yet: id of the note -> text
val LocalDrafts = staticCompositionLocalOf<SnapshotStateMap<String, String>> { mutableStateMapOf() }

private val DraftsSaver = Saver<SnapshotStateMap<String, String>, HashMap<String, String>>(
    save = { HashMap(it) },
    restore = { saved -> mutableStateMapOf<String, String>().apply { putAll(saved) } },
)

// Long enough to read and tap, short enough not to be in the way
private const val UNDO_TIME = 5_000L

// Short messages at the bottom; a new one replaces the one before
class Messages(private val scope: CoroutineScope, private val host: SnackbarHostState, private val undoLabel: String, private val accessibility: AccessibilityManager? = null) {
    private var job: Job? = null

    fun clear() {
        job?.cancel()
    }

    fun show(text: String, undo: (() -> Unit)? = null) {
        job?.cancel()
        job = scope.launch {
            if (undo == null) {
                host.showSnackbar(text)
                return@launch
            }
            // Android gives more time to those who asked for it in its settings
            val time = accessibility?.calculateRecommendedTimeoutMillis(UNDO_TIME, containsText = true, containsControls = true) ?: UNDO_TIME
            val result = withTimeoutOrNull(time) { host.showSnackbar(text, undoLabel, duration = SnackbarDuration.Indefinite) }
            if (result == SnackbarResult.ActionPerformed) {
                undo()
            }
        }
    }
}

@Composable
fun NotesScreens(
    notes: Notes?,
    sync: Sync?,
    toOpen: String?,
    onOpened: () -> Unit,
    light: Boolean,
    now: Long = System.currentTimeMillis(),
    incoming: Incoming? = null,
    onIncoming: () -> Unit = {},
    // From a shortcut: the type of a new note, or SEARCH
    start: String? = null,
    onStarted: () -> Unit = {},
    onLight: (Boolean) -> Unit,
) {
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var isNew by rememberSaveable { mutableStateOf(false) }
    var showSync by rememberSaveable { mutableStateOf(false) }
    var showPeople by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    // The notes whose links led to the open one
    var cameFrom by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    // Saves what is typed in the open note but not added yet
    val finishNote = remember { mutableStateOf({}) }
    var addShared by rememberSaveable { mutableStateOf(false) }
    var shareId by rememberSaveable { mutableStateOf<String?>(null) }
    var startSearch by rememberSaveable { mutableStateOf(false) }
    // Work that goes on when the app is left, rotated or locked in the middle of it
    val scope = (LocalContext.current.applicationContext as NotesApp).scope
    val screen = rememberCoroutineScope()
    val drafts = rememberSaveable(saver = DraftsSaver) { mutableStateMapOf() }
    val host = remember { SnackbarHostState() }
    val undo = stringResource(R.string.undo)
    val accessibility = LocalAccessibilityManager.current
    val messages = remember(host, undo, accessibility) { Messages(screen, host, undo, accessibility) }
    val listState = rememberLazyListState()

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (notes == null || sync == null) {
            return@Surface
        }
        LaunchedEffect(toOpen) {
            if (toOpen != null) {
                val id = notes.current(toOpen)
                if (id != null && id != openId) {
                    finishNote.value()
                    isNew = false
                    cameFrom = emptyList()
                    openId = id
                }
                onOpened()
            }
        }
        LaunchedEffect(start) {
            if (start != null) {
                finishNote.value()
                cameFrom = emptyList()
                showSync = false
                showPeople = false
                showSettings = false
                addShared = false
                shareId = null
                startSearch = start == SEARCH
                isNew = start in listOf(TEXT, CHECKLIST)
                openId = if (isNew) notes.addNote(start, null) else null
                onStarted()
            }
        }
        LaunchedEffect(openId) {
            // Back from a note leads to the list
            if (openId != null) {
                showSettings = false
            }
        }
        Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
            val context = LocalContext.current
            val pasteNew = {
                val before = openId
                scope.launch {
                    context.addImages(notes, null, context.copiedImages(), messages)?.let {
                        // Unless something else was opened meanwhile
                        if (openId == before) {
                            isNew = false
                            openId = it
                        }
                    }
                }
                Unit
            }
            val resources = LocalResources.current
            // From one note to another, so Back leads to where it was
            val goTo = { target: String ->
                val from = openId
                if (target != from) {
                    finishNote.value()
                    cameFrom = if (from == null) emptyList() else cameFrom + from
                    isNew = false
                    openId = target
                }
            }
            val follow = remember<(String) -> Unit>(notes, messages) {
                { name: String ->
                    val target = notes.findByTitle(name)?.id
                    if (target == null) messages.show(resources.getString(R.string.no_such_note, name)) else goTo(target)
                }
            }
            val goBack = {
                val last = cameFrom.indexOfLast { notes.get(it)?.number("trashed") == 0L }
                isNew = false
                openId = cameFrom.getOrNull(last)
                cameFrom = cameFrom.take(last.coerceAtLeast(0))
            }
            val note = openId?.let(notes::get)?.takeIf { it.number("trashed") == 0L }
            CompositionLocalProvider(LocalOpenNote provides follow, LocalDrafts provides drafts) {
                if (note == null) {
                    val files = rememberBackupFiles(notes, sync, messages)
                    if (showSettings) {
                        SettingsPage(sync, files, messages, light, onLight, { showSync = true }, { showPeople = true }.takeIf { sync.isLinked && sync.status.admin }, { showSettings = false })
                    } else {
                        ListScreen(notes, listState, messages, files, pasteNew, stateOf(sync), { if (sync.isLinked) addShared = true else showSync = true }, { showSettings = true }, startSearch, { startSearch = false }, now) { id, new ->
                            openId = id
                            isNew = new
                        }
                    }
                } else {
                    key(note.id) {
                        NoteScreen(notes, note, isNew, scope, messages, finishNote, { shareId = note.id }, goTo, goBack)
                    }
                }
            }
            if (showSync) {
                SyncBox(sync, scope, messages) { showSync = false }
            }
            if (showPeople) {
                PeopleBox(notes, sync, scope, messages) { showPeople = false }
            }
            if (addShared) {
                AddSharedBox(sync, scope, messages) { addShared = false }
            }
            shareId?.let { id ->
                val setUp = {
                    shareId = null
                    showSync = true
                }
                val shared = { newId: String ->
                    isNew = false
                    openId = newId
                    shareId = newId
                }
                ShareBox(notes, sync, id, scope, messages, setUp, shared) { shareId = null }
            }
            if (incoming != null) {
                val added = stringResource(R.string.text_added)
                IncomingBox(notes, incoming, onIncoming) { id ->
                    finishNote.value()
                    val withText = if (incoming.text.isBlank()) id else notes.addText(id, incoming.title, incoming.text)
                    onIncoming()
                    val before = openId
                    scope.launch {
                        val target = if (incoming.images.isEmpty()) withText else context.addImages(notes, withText, incoming.images, messages) ?: withText
                        if (target != null) {
                            messages.show(added)
                        }
                        // Unless something else was opened meanwhile
                        if (target != null && target != openId && openId == before) {
                            finishNote.value()
                            isNew = false
                            openId = target
                        }
                    }
                }
            }
            SnackbarHost(host, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)))
        }
    }
}

// weekly: null = this phone can't
class BackupFiles(val open: () -> Unit, val save: () -> Unit, val export: () -> Unit, val weekly: Boolean?, val onWeekly: (Boolean) -> Unit)

private suspend fun Context.write(uri: Uri, write: (OutputStream) -> Unit): Boolean = withContext(Dispatchers.IO) {
    try {
        contentResolver.openOutputStream(uri, "wt")?.buffered()?.use(write) != null
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

// Null for anything but Markdown files and zips
private fun Context.notesFile(uri: Uri): NotesFile? {
    val (shown, type) = try {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        name to contentResolver.getType(uri)
    } catch (_: SecurityException) {
        null to null
    }
    val plain = shown ?: uri.lastPathSegment.orEmpty()
    // Some apps give no ending
    val name = if (isMarkdown(plain)) plain else plain + when (type) { "text/markdown" -> ".md"; "application/zip" -> ".zip"; else -> "" }
    return NotesFile(name) { contentResolver.openInputStream(uri) }.takeIf { isMarkdown(name) }
}

// Null when the file can't be read
private suspend fun Context.import(uri: Uri, notes: Notes, keys: Keys?): Imported? = try {
    withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)?.bufferedReader() }?.use { importBackup(notes, it, keys) }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

@Composable
private fun rememberBackupFiles(notes: Notes, sync: Sync, messages: Messages): BackupFiles {
    val context = LocalContext.current
    val resources = LocalResources.current
    // Not that of the list: opening a note must not stop an import
    val scope = (context.applicationContext as NotesApp).scope
    var locked by remember { mutableStateOf<String?>(null) }
    var otherCode by remember { mutableStateOf<Uri?>(null) }

    fun showCount(count: Int?) = messages.show(
        when (count) {
            null -> resources.getString(R.string.not_a_backup)
            0 -> resources.getString(R.string.nothing_new)
            else -> resources.getQuantityString(R.plurals.imported, count, count)
        }
    )

    // Returns false when it needs another pairing code
    suspend fun import(uri: Uri, keys: Keys?): Boolean {
        when (val result = context.import(uri, notes, keys)) {
            null -> messages.show(resources.getString(R.string.file_failed))
            is Imported.Count -> showCount(result.notes)
            Imported.NotABackup -> showCount(null)
            Imported.Locked -> return false
            is Imported.NeedsPassword -> locked = result.text
        }
        return true
    }

    suspend fun importNotes(files: List<NotesFile>) {
        val (count, failed) = importMarkdown(notes, files)
        val imported = resources.getQuantityString(R.plurals.imported, count, count)
        messages.show(if (failed > 0) resources.getString(R.string.imported_partly, imported) else if (count > 0) imported else resources.getString(R.string.nothing_new))
    }

    val open = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val files = withContext(Dispatchers.IO) { uris.mapNotNull(context::notesFile) }
                if (files.isNotEmpty()) {
                    importNotes(files)
                } else if (!import(uris.first(), sync.backupKeys())) {
                    otherCode = uris.first()
                }
            }
        }
    }
    val save = rememberLauncherForActivityResult(CreateDocument(BACKUP_TYPE)) { uri ->
        if (uri != null) {
            val backup = Backup(notes)
            val keys = sync.backupKeys()
            scope.launch {
                val saved = if (keys == null) R.string.backup_saved_plain else R.string.backup_saved
                messages.show(resources.getString(if (context.write(uri) { backup.write(it, keys) }) saved else R.string.file_failed))
            }
        }
    }

    val export = rememberLauncherForActivityResult(CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            val files = MarkdownExport(notes)
            scope.launch {
                messages.show(resources.getString(if (context.write(uri, files::write)) R.string.exported else R.string.file_failed))
            }
        }
    }

    otherCode?.let { uri ->
        BackupCodeBox(scope, { otherCode = null }) { keys -> import(uri, keys) }
    }
    locked?.let { text ->
        PasswordQuestion({ locked = null }) { password ->
            locked = null
            scope.launch {
                val opened = withContext(Dispatchers.Default) { openTomatoBackup(text, password) }
                if (opened == null) messages.show(resources.getString(R.string.wrong_password)) else showCount(importTomatoBackup(notes, opened))
            }
        }
    }
    val app = context.applicationContext as NotesApp
    // Any type: file managers often don't know what a .notesync is
    return BackupFiles({ open.launch(arrayOf("*/*")) }, { save.launch("notesync-${LocalDate.now()}.notesync") }, { export.launch("notesync-${LocalDate.now()}.zip") }, app.weeklyBackup.takeIf { canSaveToDownloads }) { app.weeklyBackup = it }
}

@Composable
private fun PasswordQuestion(onCancel: () -> Unit, onPassword: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    val title = stringResource(R.string.password)
    Question(title, stringResource(R.string.password_text), stringResource(R.string.import_short), onCancel, { onPassword(password) }) {
        androidx.compose.foundation.text.BasicTextField(
            password,
            { password = it },
            Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(14.dp),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions { onPassword(password) },
            cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.onSurface),
        )
    }
}

@Composable
fun DeleteQuestion(@PluralsRes text: Int, count: Int, onCancel: () -> Unit, extra: String = "", onDelete: () -> Unit) =
    Question(stringResource(R.string.delete_forever), "${pluralStringResource(text, count, count)} $extra".trim(), stringResource(R.string.delete), onCancel, onDelete)
