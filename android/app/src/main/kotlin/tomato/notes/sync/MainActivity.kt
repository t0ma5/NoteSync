package tomato.notes.sync

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.concurrent.thread
import tomato.notes.sync.data.Clock
import tomato.notes.sync.data.Database
import tomato.notes.sync.data.Notes
import tomato.notes.sync.ui.NotesScreens
import tomato.notes.sync.ui.NotesTheme

class NotesApp : Application() {
    // Null until everything is read, a moment after the start
    var notes by mutableStateOf<Notes?>(null)
        private set

    private val settings by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private var lightState by mutableStateOf<Boolean?>(null)

    // Dark unless light was chosen
    var light: Boolean
        get() = lightState ?: settings.getBoolean("light", false)
        set(value) {
            lightState = value
            settings.edit().putBoolean("light", value).apply()
        }

    override fun onCreate() {
        super.onCreate()
        thread {
            val database = Database(this)
            val entries = database.load()
            val device = database.device()
            Handler(Looper.getMainLooper()).post { notes = Notes(entries, Clock(device), database) }
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as NotesApp
        setBars(app.light)
        setContent {
            LaunchedEffect(app.light) { setBars(app.light) }
            NotesTheme(app.light) {
                NotesScreens(app.notes, app.light) { app.light = it }
            }
        }
    }

    private fun setBars(light: Boolean) {
        val transparent = Color.TRANSPARENT
        val style = if (light) SystemBarStyle.light(transparent, transparent) else SystemBarStyle.dark(transparent)
        enableEdgeToEdge(style, style)
    }
}
