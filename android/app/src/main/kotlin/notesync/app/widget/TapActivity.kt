package notesync.app.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import notesync.app.MainActivity
import notesync.app.OPEN_NOTE
import notesync.app.START

// Where a tap on a row of a checklist goes: the square ticks it, the text opens the note. All rows of a widget have to
// share one intent, and that can't be both. The shortcuts of the app icon come through here too. Never seen: it has no window and is gone at once.
class TapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val row = intent.getStringExtra(ROW)
        if (row != null) {
            sendBroadcast(Intent(this, NoteWidget::class.java).setAction(TICK).putExtra(ROW, row))
        } else {
            startActivity(
                Intent(this, MainActivity::class.java).putExtra(OPEN_NOTE, intent.getStringExtra(OPEN_NOTE)).putExtra(START, intent.getStringExtra(START))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        }
        finish()
    }
}
