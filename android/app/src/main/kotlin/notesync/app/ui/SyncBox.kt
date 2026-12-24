package notesync.app.ui

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PersistableBundle
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.StringRes
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillManager
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import notesync.app.NotesApp
import notesync.app.R
import notesync.app.data.Joined
import notesync.app.data.Keys
import notesync.app.data.Notes
import notesync.app.data.PAIRING
import notesync.app.data.Problem
import notesync.app.data.Sync
import notesync.app.data.SyncStatus
import notesync.app.data.readCode

// For the top of the list: only when something is wrong
@Composable
fun stateOf(sync: Sync): String? = when {
    !sync.isLinked || sync.status.problem == null -> null
    sync.status.problem == Problem.OFFLINE -> stringResource(R.string.offline)
    else -> stringResource(R.string.not_synced)
}

@Composable
private fun describe(status: SyncStatus): String {
    val time = status.time?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) }
    val problem = when (status.problem) {
        Problem.OFFLINE -> R.string.sync_offline
        Problem.REFUSED -> R.string.sync_refused
        Problem.UNREADABLE -> R.string.sync_unreadable
        Problem.TOO_LONG -> R.string.sync_too_long
        Problem.SHARE_REFUSED -> R.string.share_refused
        null -> return if (time == null) stringResource(R.string.syncing) else stringResource(R.string.synced_at, time)
    }
    return listOfNotNull(stringResource(problem), time?.let { stringResource(R.string.last_synced, it) }).joinToString(" ")
}

// scope must outlive the box: connecting goes on after it is closed
@Composable
fun SyncBox(sync: Sync, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    var askDisconnect by rememberSaveable { mutableStateOf(false) }
    val activity = LocalActivity.current
    val app = LocalContext.current.applicationContext as NotesApp
    val resources = LocalResources.current
    val saveCode = {
        val code = app.code
        if (activity != null && code != null) {
            scope.launch {
                when (activity.savePairingCode(code)) {
                    Saved.YES -> messages.show(resources.getString(R.string.code_saved))
                    Saved.IMPOSSIBLE -> messages.show(resources.getString(R.string.no_password_manager))
                    Saved.NO -> {}
                }
            }
        }
        onClose()
    }
    when {
        !sync.isLinked -> ConnectBox(sync, scope, messages, onClose)
        askDisconnect -> Question(
            stringResource(R.string.disconnect_question), stringResource(R.string.disconnect_text), stringResource(R.string.disconnect), onClose,
            {
                scope.launch { sync.disconnect() }
                onClose()
            },
        )
        else -> ActionBox(
            stringResource(R.string.sync), describe(sync.status), onClose,
            listOfNotNull(
                Action(stringResource(R.string.disconnect)) { askDisconnect = true },
                Action(stringResource(R.string.save_code), onClick = saveCode).takeIf { hasPasswordManager },
                Action(stringResource(R.string.sync_now)) { scope.launch { sync.sync() } },
                Action(stringResource(R.string.close), strong = true, onClick = onClose),
            ),
        )
    }
}

@Composable
private fun ConnectBox(sync: Sync, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    val resources = LocalResources.current
    val activity = LocalActivity.current
    CodeBox(R.string.sync, R.string.sync_intro, R.string.connect, R.string.pairing_code, scope, onClose) { code ->
        if (!sync.connect(code)) {
            R.string.code_incomplete
        } else {
            messages.show(resources.getString(if (sync.status.problem == null) R.string.connected else R.string.not_synced))
            if (hasPasswordManager && activity != null && sync.status.problem == null) {
                scope.launch { activity.savePairingCode(code.trim()) }
            }
            null
        }
    }
}

@Composable
fun AddSharedBox(sync: Sync, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    val resources = LocalResources.current
    CodeBox(R.string.add_shared, R.string.add_shared_intro, R.string.add, R.string.shared_code, scope, onClose) { code ->
        when (sync.join(code)) {
            Joined.INCOMPLETE -> R.string.code_incomplete
            Joined.PAIRING_CODE -> R.string.code_is_pairing
            Joined.OTHER_SERVER -> R.string.other_server
            Joined.NOT_YET -> {
                messages.show(resources.getString(if (sync.status.problem == Problem.OFFLINE) R.string.sync_offline else R.string.shared_not_yet))
                null
            }
            Joined.ADDED -> {
                messages.show(resources.getString(R.string.shared_added))
                null
            }
        }
    }
}

// Takes a code by scanning or pasting. onCode returns what is wrong with it, or null when the box can close.
@Composable
private fun CodeBox(
    @StringRes title: Int, @StringRes intro: Int, @StringRes confirm: Int, @StringRes label: Int,
    scope: CoroutineScope, onClose: () -> Unit, onCode: suspend (String) -> Int?,
) {
    val context = LocalContext.current
    var code by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    val isPairing = label == R.string.pairing_code
    var autofill by remember { mutableStateOf<AutofillManager?>(null) }
    val use = { text: String ->
        scope.launch {
            problem = onCode(text)
            if (problem == null) {
                if (isPairing && !hasPasswordManager) {
                    autofill?.commit()
                }
                onClose()
            }
        }
        Unit
    }
    var isScanning by remember { mutableStateOf(false) }
    val askForCamera = rememberLauncherForActivityResult(RequestPermission()) { isAllowed ->
        if (isAllowed) isScanning = true else problem = R.string.scan_denied
    }
    val scan = {
        problem = null
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            problem = R.string.scan_failed
        } else if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            isScanning = true
        } else {
            askForCamera.launch(Manifest.permission.CAMERA)
        }
    }
    if (isScanning) {
        ScanBox({ isScanning = false }) {
            isScanning = false
            use(it)
        }
        return
    }
    ActionBox(
        stringResource(title), stringResource(intro), onClose,
        listOf(
            Action(stringResource(R.string.cancel), onClick = onClose),
            Action(stringResource(confirm)) { use(code) },
            Action(stringResource(R.string.scan), strong = true, onClick = scan),
        ),
    ) {
        val ofWindow = LocalAutofillManager.current
        SideEffect { autofill = ofWindow }
        PlainField(
            code, { code = it }, stringResource(label),
            // Password managers offer the code where they see a field for a password
            (if (isPairing) Modifier.semantics { contentType = ContentType.Password } else Modifier).fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(14.dp),
            stringResource(label), MaterialTheme.typography.bodyMedium, singleLine = true,
            keyboard = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        )
        problem?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

// For a backup that was made with another pairing code. onKeys returns whether it was the right one.
@Composable
fun BackupCodeBox(scope: CoroutineScope, onClose: () -> Unit, onKeys: suspend (Keys) -> Boolean) =
    CodeBox(R.string.pairing_code, R.string.backup_code_intro, R.string.import_short, R.string.pairing_code, scope, onClose) { code ->
        val pairing = readCode(PAIRING, code)
        when {
            pairing == null -> R.string.code_incomplete
            onKeys(Keys(pairing.vaultKey)) -> null
            else -> R.string.backup_other_code
        }
    }

// onShared: gets the new id of the note once it is shared. scope must outlive the box: the sync before the sharing goes
// on when the box is closed. Only the sharing itself is given up then.
@Composable
fun ShareBox(
    notes: Notes, sync: Sync, noteId: String, scope: CoroutineScope, messages: Messages,
    onSetUp: () -> Unit, onShared: (String) -> Unit, onClose: () -> Unit,
) {
    val title = stringResource(R.string.share)
    val code = sync.shareCode(noteId)
    val box = rememberCoroutineScope()
    val stillLoading = stringResource(R.string.images_loading)
    val noServer = stringResource(R.string.share_no_server)
    val codeRefused = stringResource(R.string.share_code_refused)
    val changedElsewhere = stringResource(R.string.share_changed_elsewhere)
    var isBusy by remember { mutableStateOf(false) }
    val share = {
        if (!isBusy) {
            isBusy = true
            box.launch {
                // Sharing moves the note as it is here, so what the other devices wrote into it has to be here first
                scope.launch { sync.sync() }.join()
                val isHere = { notes.get(noteId)?.number("trashed") == 0L && !notes.isShared(noteId) }
                val problem = when {
                    sync.status.problem == Problem.OFFLINE -> noServer
                    sync.status.problem == Problem.REFUSED -> codeRefused
                    !isHere() -> changedElsewhere
                    else -> null
                }
                val newIds = if (problem == null) notes.copyImages(noteId) else null
                val tell = { text: String ->
                    messages.show(text)
                    onClose()
                }
                when {
                    problem != null -> tell(problem)
                    newIds == null -> tell(stillLoading)
                    // A sync can have come in while the files were copied
                    !isHere() -> tell(changedElsewhere)
                    else -> onShared(notes.shareNote(noteId, newIds))
                }
                isBusy = false
            }
        }
    }
    when {
        !sync.isLinked -> Question(title, stringResource(R.string.share_needs_sync), stringResource(R.string.set_up), onClose, onSetUp)
        code != null -> GiveCodeBox(title, stringResource(R.string.share_code_text), code, messages, onClose)
        // Closing it gives up the sharing
        isBusy -> ActionBox(title, stringResource(R.string.syncing), onClose, listOf(Action(stringResource(R.string.cancel), onClick = onClose)))
        else -> Question(stringResource(R.string.share_question), stringResource(R.string.share_text), title, onClose, share)
    }
}

@Composable
private fun GiveCodeBox(title: String, text: String, code: String, messages: Messages, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    ActionBox(
        title, text, onClose,
        listOf(
            Action(stringResource(R.string.close), onClick = onClose),
            Action(stringResource(R.string.copy_code)) {
                scope.launch {
                    // Not to be shown in the preview of what was copied, where Android has one
                    val clip = ClipData.newPlainText(null, code)
                    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                    clipboard.setClipEntry(clip.toClipEntry())
                    messages.show(resources.getString(R.string.copied))
                }
            },
            Action(stringResource(R.string.send_code), strong = true) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code)
                context.startActivity(Intent.createChooser(send, null))
            },
        ),
    )
}

// The admin's list of who may sync
@Composable
fun PeopleBox(notes: Notes, sync: Sync, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    val resources = LocalResources.current
    var shownId by rememberSaveable { mutableStateOf<String?>(null) }
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    var isAdding by rememberSaveable { mutableStateOf(false) }
    val people = notes.people()
    val shown = people.find { it.id == shownId }
    val toRemove = people.find { it.id == removeId }
    val failed = { messages.show(resources.getString(R.string.people_failed)) }
    when {
        shown != null -> GiveCodeBox(shown.text("name"), stringResource(R.string.person_code_text, shown.text("name")), sync.personCode(shown.id).orEmpty(), messages) { shownId = null }
        toRemove != null -> Question(
            stringResource(R.string.remove_question, toRemove.text("name")), stringResource(R.string.remove_text), stringResource(R.string.remove), { removeId = null },
            {
                scope.launch {
                    if (!sync.removePerson(toRemove.id)) {
                        failed()
                    }
                    removeId = null
                }
            },
        )
        isAdding -> AddPersonBox({ isAdding = false }) { name ->
            isAdding = false
            scope.launch {
                val id = sync.addPerson(name)
                if (id == null) failed() else shownId = id
            }
        }
        else -> ActionBox(
            stringResource(R.string.people), stringResource(if (people.isEmpty()) R.string.people_empty else R.string.people_text), onClose,
            listOf(Action(stringResource(R.string.close), onClick = onClose), Action(stringResource(R.string.add_person), strong = true) { isAdding = true }),
        ) {
            for (person in people) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Text(person.text("name"), Modifier.weight(1f), MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    LineButton(stringResource(R.string.code), { shownId = person.id })
                    LineButton(stringResource(R.string.remove), { removeId = person.id }, danger = true)
                }
            }
        }
    }
}

@Composable
private fun AddPersonBox(onCancel: () -> Unit, onAdd: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val add = { if (name.isNotBlank()) onAdd(name.trim()) }
    Question(stringResource(R.string.add_person), stringResource(R.string.add_person_text), stringResource(R.string.add), onCancel, add) {
        PlainField(
            name, { name = it }, stringResource(R.string.name),
            Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(14.dp),
            stringResource(R.string.name), singleLine = true,
            keyboard = KeyboardOptions(KeyboardCapitalization.Words, imeAction = ImeAction.Done), actions = KeyboardActions { add() },
        )
    }
}
