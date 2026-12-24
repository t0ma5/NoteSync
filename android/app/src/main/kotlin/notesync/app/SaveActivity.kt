package notesync.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import kotlinx.coroutines.launch

// "NoteSync" in the menu that Android shows for marked text in any app. Saves it as a new note without leaving that app.
class SaveActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
        val app = application as NotesApp
        if (intent.action == Intent.ACTION_PROCESS_TEXT && text.isNotBlank()) {
            app.scope.launch {
                app.waitForNotes().saveText(text)
                Toast.makeText(app, R.string.text_saved, Toast.LENGTH_SHORT).show()
                app.syncNow()
            }
        }
        finish()
    }
}
