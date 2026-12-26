package notesync.app.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import notesync.app.LockGate
import notesync.app.NotesApp
import notesync.app.R
import notesync.app.data.Notes
import notesync.app.ui.Caps
import notesync.app.ui.NotesTheme
import notesync.app.ui.lineBelow
import notesync.app.ui.nameOf

// Asks which note a widget shows. Android opens it when one is placed, and again with "Reconfigure" on a long press.
class WidgetActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val widget = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
        // Leaving without a choice places no widget
        setResult(Activity.RESULT_CANCELED, result)
        if (widget == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        val app = application as NotesApp
        val settings = WidgetSettings(this)
        setContent {
            NotesTheme(app.light) {
                LockGate(app.lock) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        val notes = app.notes ?: return@Surface
                        WidgetChoice(notes, settings.look(widget)) { note, look ->
                            settings.save(widget, note, look)
                            showWidgets(this, notes)
                            setResult(Activity.RESULT_OK, result)
                            finish()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WidgetChoice(notes: Notes, startLook: Look, onChoose: (String, Look) -> Unit) {
    var look by rememberSaveable { mutableStateOf(startLook) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp)) {
        Caps(stringResource(R.string.background), Modifier.padding(top = 20.dp).semantics { heading() }, MaterialTheme.typography.labelSmall, colors.onSurfaceVariant)
        Row {
            for (choice in Look.entries) {
                Box(Modifier.selectable(choice == look, role = Role.RadioButton) { look = choice }.heightIn(min = 48.dp).padding(end = 20.dp), Alignment.Center) {
                    Caps(stringResource(choice.label), Modifier.lineBelow(choice == look), color = if (choice == look) colors.onSurface else colors.onSurfaceVariant)
                }
            }
        }
        Caps(stringResource(R.string.choose_note), Modifier.padding(top = 16.dp, bottom = 8.dp).semantics { heading() }, MaterialTheme.typography.labelSmall, colors.onSurfaceVariant)
        val list = notes.list()
        if (list.isEmpty()) {
            Text(stringResource(R.string.no_notes), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        LazyColumn {
            items(list, { it.id }) { note ->
                HorizontalDivider(color = colors.outlineVariant)
                Text(
                    nameOf(notes, note).ifEmpty { stringResource(R.string.untitled) },
                    Modifier.fillMaxWidth().clickable { onChoose(note.id, look) }.padding(vertical = 16.dp),
                    colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}
