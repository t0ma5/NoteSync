package tomato.notes.sync

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tomato.notes.sync.data.Clock
import tomato.notes.sync.data.Database
import tomato.notes.sync.data.LinkStore
import tomato.notes.sync.data.Notes
import tomato.notes.sync.data.Problem
import tomato.notes.sync.data.Sync
import tomato.notes.sync.data.SyncStatus
import tomato.notes.sync.ui.NotesScreens
import tomato.notes.sync.ui.NotesTheme
import tomato.notes.sync.widget.showWidgets

const val OPEN_NOTE = "note"
private const val SYNC_EVERY = 60_000L
private const val WIDGET_DELAY = 300L

class NotesApp : Application(), LinkStore {
    val scope = MainScope()

    // Done once the notes are read
    private val ready = CompletableDeferred<Unit>()
    private var widgetUpdate: Job? = null

    // Null until everything is read, a moment after the start
    var notes by mutableStateOf<Notes?>(null)
        private set
    var sync by mutableStateOf<Sync?>(null)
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

    // Readable only by this app. Whoever can get at it could read the notes next to it as well.
    override var code: String?
        get() = settings.getString("code", null)
        set(value) = settings.edit().putString("code", value).apply()
    override var joined: Set<String>?
        get() = settings.getStringSet("joined", null)
        set(value) = settings.edit().putStringSet("joined", value).apply()
    override var status: SyncStatus
        get() = SyncStatus(settings.getLong("syncTime", 0).takeIf { it > 0 }, Problem.entries.find { it.name == settings.getString("syncProblem", null) }, settings.getBoolean("admin", false))
        set(value) = settings.edit().putLong("syncTime", value.time ?: 0).putString("syncProblem", value.problem?.name).putBoolean("admin", value.admin).apply()

    fun syncNow(): Job = scope.launch { sync?.sync() }

    suspend fun waitForNotes(): Notes {
        ready.await()
        return notes!!
    }

    override fun onCreate() {
        super.onCreate()
        thread {
            val database = Database(this)
            val entries = database.load()
            val device = database.device()
            val syncState = database.syncState()
            scope.launch {
                val loaded = Notes(entries, Clock(device), database, syncState)
                sync = Sync(loaded, this@NotesApp, scope)
                loaded.onSaved = {
                    // Several changes in a row are shown at once
                    widgetUpdate?.cancel()
                    widgetUpdate = scope.launch {
                        delay(WIDGET_DELAY)
                        showWidgets(this@NotesApp, loaded)
                    }
                }
                notes = loaded
                ready.complete(Unit)
            }
        }
    }
}

class MainActivity : ComponentActivity() {
    // A note that a widget wants to be opened
    private var toOpen by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        toOpen = intent.getStringExtra(OPEN_NOTE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as NotesApp
        setBars(app.light)
        if (savedInstanceState == null) {
            toOpen = intent.getStringExtra(OPEN_NOTE)
        }
        setContent {
            LaunchedEffect(app.light) { setBars(app.light) }
            NotesTheme(app.light) {
                NotesScreens(app.notes, app.sync, toOpen, { toOpen = null }, app.light) { app.light = it }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    // Null while the notes are still being read
                    if (app.sync != null) {
                        app.syncNow()
                    }
                    delay(if (app.sync == null) 100 else SYNC_EVERY)
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // What was changed just now goes out before Android puts the app to sleep
        val app = application as NotesApp
        if (app.notes?.unsent()?.isNotEmpty() == true) {
            app.syncNow()
        }
    }

    private fun setBars(light: Boolean) {
        val transparent = Color.TRANSPARENT
        val style = if (light) SystemBarStyle.light(transparent, transparent) else SystemBarStyle.dark(transparent)
        enableEdgeToEdge(style, style)
    }
}
