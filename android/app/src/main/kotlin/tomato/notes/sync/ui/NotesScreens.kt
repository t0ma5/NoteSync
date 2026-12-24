package tomato.notes.sync.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tomato.notes.sync.Incoming
import tomato.notes.sync.NotesApp
import tomato.notes.sync.R
import tomato.notes.sync.canSaveToDownloads
import tomato.notes.sync.data.Notes
import tomato.notes.sync.data.Sync
import tomato.notes.sync.data.importBackup
import tomato.notes.sync.data.makeBackup
import tomato.notes.sync.data.needsPassword
import tomato.notes.sync.data.openTomatoBackup

// Short messages at the bottom; a new one replaces the one before
class Messages(private val scope: CoroutineScope, private val host: SnackbarHostState, private val undoLabel: String) {
    private var job: Job? = null

    fun clear() {
        job?.cancel()
    }

    fun show(text: String, undo: (() -> Unit)? = null) {
        job?.cancel()
        job = scope.launch {
            val duration = if (undo == null) SnackbarDuration.Short else SnackbarDuration.Long
            if (host.showSnackbar(text, undoLabel.takeIf { undo != null }, duration = duration) == SnackbarResult.ActionPerformed) {
                undo?.invoke()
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
    onLight: (Boolean) -> Unit,
) {
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var isNew by rememberSaveable { mutableStateOf(false) }
    var showSync by rememberSaveable { mutableStateOf(false) }
    var showPeople by rememberSaveable { mutableStateOf(false) }
    // Saves what is typed in the open note but not added yet
    val finishNote = remember { mutableStateOf({}) }
    var addShared by rememberSaveable { mutableStateOf(false) }
    var shareId by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val host = remember { SnackbarHostState() }
    val undo = stringResource(R.string.undo)
    val messages = remember(host, undo) { Messages(scope, host, undo) }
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
                    openId = id
                }
                onOpened()
            }
        }
        Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
            val note = openId?.let(notes::get)?.takeIf { it.number("trashed") == 0L }
            if (note == null) {
                val files = rememberBackupFiles(notes, messages)
                ListScreen(notes, listState, messages, files, stateOf(sync), { showSync = true }, { if (sync.isLinked) addShared = true else showSync = true }, { showPeople = true }.takeIf { sync.isLinked && sync.status.admin }, now, light, onLight) { id, new ->
                    openId = id
                    isNew = new
                }
            } else {
                NoteScreen(notes, note, isNew, messages, finishNote, { shareId = note.id }) { openId = null }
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
                ShareBox(notes, sync, id, messages, setUp, shared) { shareId = null }
            }
            if (incoming != null) {
                val added = stringResource(R.string.text_added)
                IncomingBox(notes, incoming, onIncoming) { id ->
                    finishNote.value()
                    openId = notes.addText(id, incoming.title, incoming.text)
                    isNew = false
                    onIncoming()
                    messages.show(added)
                }
            }
            SnackbarHost(host, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)))
        }
    }
}

// weekly: null = this phone can't
class BackupFiles(val open: () -> Unit, val save: () -> Unit, val weekly: Boolean?, val onWeekly: () -> Unit)

private suspend fun Context.read(uri: Uri): String? = withContext(Dispatchers.IO) {
    try {
        contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

private suspend fun Context.write(uri: Uri, text: String): Boolean = withContext(Dispatchers.IO) {
    try {
        contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.encodeToByteArray()) } != null
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

@Composable
private fun rememberBackupFiles(notes: Notes, messages: Messages): BackupFiles {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var locked by remember { mutableStateOf<String?>(null) }

    fun import(text: String) = messages.show(
        when (val count = importBackup(notes, text)) {
            null -> resources.getString(R.string.not_a_backup)
            0 -> resources.getString(R.string.nothing_new)
            else -> resources.getQuantityString(R.plurals.imported, count, count)
        }
    )

    val open = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = context.read(uri)
                when {
                    text == null -> messages.show(resources.getString(R.string.file_failed))
                    needsPassword(text) -> locked = text
                    else -> import(text)
                }
            }
        }
    }
    val save = rememberLauncherForActivityResult(CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val text = makeBackup(notes)
            scope.launch {
                messages.show(resources.getString(if (context.write(uri, text)) R.string.backup_saved else R.string.file_failed))
            }
        }
    }

    locked?.let { text ->
        PasswordQuestion({ locked = null }) { password ->
            locked = null
            scope.launch {
                val opened = withContext(Dispatchers.Default) { openTomatoBackup(text, password) }
                if (opened == null) messages.show(resources.getString(R.string.wrong_password)) else import(opened)
            }
        }
    }
    val app = context.applicationContext as NotesApp
    val onWeekly = {
        app.weeklyBackup = !app.weeklyBackup
        messages.show(resources.getString(if (app.weeklyBackup) R.string.weekly_on else R.string.weekly_off))
    }
    // Any type: file managers often don't know what a .json is
    return BackupFiles({ open.launch(arrayOf("*/*")) }, { save.launch("tomato-notes-${LocalDate.now()}.json") }, app.weeklyBackup.takeIf { canSaveToDownloads }, onWeekly)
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
