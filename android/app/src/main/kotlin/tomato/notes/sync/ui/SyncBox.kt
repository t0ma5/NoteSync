package tomato.notes.sync.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import tomato.notes.sync.R
import tomato.notes.sync.data.Problem
import tomato.notes.sync.data.Sync
import tomato.notes.sync.data.SyncStatus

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
        null -> return if (time == null) stringResource(R.string.syncing) else stringResource(R.string.synced_at, time)
    }
    return listOfNotNull(stringResource(problem), time?.let { stringResource(R.string.last_synced, it) }).joinToString(" ")
}

// scope must outlive the box: connecting goes on after it is closed
@Composable
fun SyncBox(sync: Sync, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    var askDisconnect by rememberSaveable { mutableStateOf(false) }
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
            listOf(
                Action(stringResource(R.string.disconnect)) { askDisconnect = true },
                Action(stringResource(R.string.sync_now)) { scope.launch { sync.sync() } },
                Action(stringResource(R.string.close), strong = true, onClick = onClose),
            ),
        )
    }
}

@Composable
private fun ConnectBox(sync: Sync, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    var code by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    val connect = { text: String ->
        scope.launch {
            if (!sync.connect(text)) {
                problem = R.string.code_incomplete
            } else {
                messages.show(resources.getString(if (sync.status.problem == null) R.string.connected else R.string.not_synced))
                onClose()
            }
        }
        Unit
    }
    val scan = {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { it.rawValue?.let(connect) }
            .addOnFailureListener { problem = R.string.scan_failed }
        Unit
    }
    ActionBox(
        stringResource(R.string.sync), stringResource(R.string.sync_intro), onClose,
        listOf(Action(stringResource(R.string.cancel), onClick = onClose), Action(stringResource(R.string.connect)) { connect(code) }, Action(stringResource(R.string.scan), strong = true, onClick = scan)),
    ) {
        PlainField(
            code, { code = it }, stringResource(R.string.pairing_code),
            Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(14.dp),
            "TN1.…", MaterialTheme.typography.bodyMedium, singleLine = true,
            keyboard = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        )
        problem?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
