// What is set once and then left alone
package notesync.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.launch
import notesync.app.NotesApp
import notesync.app.R
import notesync.app.data.PROJECT
import notesync.app.data.Sync
import notesync.app.data.isNewer
import notesync.app.data.newestVersion

@Composable
fun SettingsPage(
    sync: Sync,
    files: BackupFiles,
    messages: Messages,
    light: Boolean,
    onLight: (Boolean) -> Unit,
    onSync: () -> Unit,
    // Null for everyone but the admin
    onPeople: (() -> Unit)?,
    onClose: () -> Unit,
    newest: suspend () -> String? = ::newestVersion,
) {
    val lock = (LocalContext.current.applicationContext as NotesApp).lock
    val lockImpossible = stringResource(R.string.lock_impossible)
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopRow {
            IconAction(R.drawable.ic_back, stringResource(R.string.back), onClose, Modifier.padding(start = 6.dp))
            Caps(stringResource(R.string.settings), Modifier.padding(start = 6.dp).semantics { heading() }, MaterialTheme.typography.labelLarge)
        }
        Column(Modifier.page().weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 32.dp)) {
            Group(R.string.sync)
            Press(stringResource(R.string.sync), if (sync.isLinked) describe(sync.status) else stringResource(R.string.sync_none), onClick = onSync)
            if (onPeople != null) {
                Press(stringResource(R.string.people), stringResource(R.string.people_note), onClick = onPeople)
            }

            Group(R.string.look)
            Setting(R.string.light_theme, null, light, onLight)

            Group(R.string.security)
            Setting(R.string.app_lock, R.string.app_lock_note, lock.isOn) {
                // Without a screen lock on the phone nobody could open it again
                if (it && !lock.isPossible) messages.show(lockImpossible) else lock.turn(it)
            }

            Group(R.string.backup)
            files.weekly?.let { Setting(R.string.weekly_backup, R.string.weekly_note, it, files.onWeekly) }
            Press(stringResource(R.string.save_backup), stringResource(if (sync.isLinked) R.string.save_note else R.string.save_note_plain), onClick = files.save)
            Press(stringResource(R.string.import_short), stringResource(R.string.import_note), onClick = files.open)
            Press(stringResource(R.string.export_markdown), stringResource(R.string.export_note), onClick = files.export)

            Group(R.string.about)
            Updates(messages, newest)
        }
    }
}

@Composable
private fun Updates(messages: Messages, newest: suspend () -> String?) {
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
        }
    }
    if (isOut) {
        Press(stringResource(R.string.download), PROJECT.removePrefix("https://")) { open("$PROJECT/releases/latest") }
    } else {
        Press(stringResource(R.string.check_updates), stringResource(R.string.version_note, version)) {
            if (!isAsking) {
                isAsking = true
                state = resources.getString(R.string.update_asking)
                scope.launch {
                    val found = newest()
                    isAsking = false
                    isOut = !found.isNullOrEmpty() && isNewer(found, version)
                    state = when {
                        found == null -> resources.getString(R.string.update_failed)
                        found.isEmpty() -> resources.getString(R.string.update_missing)
                        isOut -> resources.getString(R.string.update_out, found)
                        else -> resources.getString(R.string.update_none)
                    }
                }
            }
        }
    }
    if (state.isNotEmpty()) {
        Text(
            state, Modifier.padding(horizontal = SidePadding).padding(bottom = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
            MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall,
        )
    }
    Press(stringResource(R.string.source_code), PROJECT.removePrefix("https://"), R.drawable.ic_github) { open(PROJECT) }
    Press(stringResource(R.string.license), stringResource(R.string.license_note)) { open("$PROJECT/blob/main/LICENSE") }
}

@Composable
private fun Group(name: Int) = Caps(
    stringResource(name),
    Modifier.padding(horizontal = SidePadding).padding(top = 24.dp, bottom = 4.dp).semantics { heading() },
    MaterialTheme.typography.labelSmall,
    MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun Names(name: String, note: String?, modifier: Modifier = Modifier) = Column(modifier, Arrangement.spacedBy(2.dp)) {
    Text(name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
    if (note != null) {
        Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

// Does something at once
@Composable
private fun Press(name: String, note: String, @DrawableRes icon: Int? = null, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp).padding(horizontal = SidePadding, vertical = 10.dp),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterVertically,
) {
    Names(name, note, Modifier.weight(1f))
    if (icon != null) {
        Icon(painterResource(icon), null, Modifier.size(24.dp), MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun Setting(name: Int, note: Int?, isOn: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().toggleable(isOn, role = Role.Switch, onValueChange = onChange).heightIn(min = 56.dp).padding(horizontal = SidePadding, vertical = 10.dp),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Names(stringResource(name), note?.let { stringResource(it) }, Modifier.weight(1f))
        // Flat and square like the rest, the same as in Gallery
        Box(
            Modifier.size(44.dp, 24.dp).background(if (isOn) colors.onSurface else colors.background).border(1.dp, if (isOn) colors.onSurface else colors.onSurfaceVariant).padding(5.dp),
            if (isOn) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.size(14.dp).background(if (isOn) colors.background else colors.onSurfaceVariant))
        }
    }
}
