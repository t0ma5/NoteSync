package notesync.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.time.LocalDate
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import notesync.app.data.Backup
import notesync.app.data.Clock
import notesync.app.data.Database
import notesync.app.data.Keys
import notesync.app.data.LinkStore
import notesync.app.data.Notes
import notesync.app.data.Problem
import notesync.app.data.Sync
import notesync.app.data.SyncStatus
import notesync.app.ui.NotesScreens
import notesync.app.ui.NotesTheme
import notesync.app.widget.showWidgets

const val OPEN_NOTE = "note"
// What to begin with: a type of note, or SEARCH
const val START = "start"
const val SEARCH = "search"
private const val SYNC_EVERY = 60_000L
private const val WIDGET_DELAY = 300L

class NotesApp : Application(), LinkStore {
    val scope = MainScope()

    // Done once the notes are read
    private val ready = CompletableDeferred<Unit>()
    private var widgetUpdate: Job? = null

    lateinit var lock: AppLock
        private set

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

    // Goes on while the app is open, for the reminders
    var now by mutableLongStateOf(System.currentTimeMillis())
        private set

    // What another app shared and that has no place yet
    var incoming by mutableStateOf<Incoming?>(null)

    private var weeklyState by mutableStateOf<Boolean?>(null)
    private var backupFailed = false
    private var isBackingUp = false

    var weeklyBackup: Boolean
        get() = canSaveToDownloads && (weeklyState ?: settings.getBoolean("weeklyBackup", true))
        set(value) {
            weeklyState = value
            settings.edit().putBoolean("weeklyBackup", value).apply()
        }

    // Once a minute while the app is open
    fun tick() {
        now = System.currentTimeMillis()
        val notes = notes ?: return
        val isDue = now - settings.getLong("lastBackup", 0) >= BACKUP_EVERY
        if (!canSaveToDownloads || !weeklyBackup || !isDue || backupFailed || isBackingUp || notes.records("note").isEmpty()) {
            return
        }
        isBackingUp = true
        // Goes on when the app is left in the middle of it
        scope.launch {
            writeWeekly(Backup(notes), sync?.backupKeys())
            isBackingUp = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun writeWeekly(backup: Backup, keys: Keys?) {
        if (withContext(Dispatchers.IO) { saveToDownloads(this@NotesApp, "notesync-${LocalDate.now()}.notesync", BACKUP_TYPE) { out -> out.buffered().use { backup.write(it, keys) } } }) {
            settings.edit().putLong("lastBackup", System.currentTimeMillis()).apply()
        } else {
            // Not again before the next start
            backupFailed = true
            Toast.makeText(this, R.string.backup_failed, Toast.LENGTH_LONG).show()
        }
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
    override var imageFailures: String?
        get() = settings.getString("imageFailures", null)
        set(value) = settings.edit().putString("imageFailures", value).apply()

    fun syncNow(): Job = scope.launch { sync?.sync() }

    suspend fun waitForNotes(): Notes {
        ready.await()
        return notes!!
    }

    override fun onCreate() {
        super.onCreate()
        lock = AppLock(this).also(::registerActivityLifecycleCallbacks)
        thread {
            val database = Database(this)
            val entries = database.load()
            val device = database.device()
            val syncState = database.syncState()
            database.images.keepOnly(entries.map { it.record }.filter { !it.isGone }.mapTo(mutableSetOf()) { it.id })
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
                if (code == null) {
                    loaded.emptyOldBin()
                }
                notes = loaded
                ready.complete(Unit)
            }
        }
    }
}

// Text or images from the share menu of another app
data class Incoming(val title: String, val text: String, val images: List<Uri> = emptyList())

class MainActivity : ComponentActivity() {
    // A note that a widget wants to be opened
    private var toOpen by mutableStateOf<String?>(null)
    private var toStart by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        read(intent)
    }

    private fun read(intent: Intent) {
        toOpen = intent.getStringExtra(OPEN_NOTE)
        // Opened again from the list of recent apps, it still has the old text
        val isOld = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        toStart = intent.getStringExtra(START).takeIf { !isOld }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val images = when {
            intent.type?.startsWith("image/") != true -> emptyList()
            intent.action == Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            else -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        }
        val isShared = intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE
        if (isShared && !isOld && (text.isNotBlank() || images.isNotEmpty())) {
            (application as NotesApp).incoming = Incoming(intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty(), text, images)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as NotesApp
        setBars(app.light)
        if (savedInstanceState == null) {
            read(intent)
        }
        setContent {
            LaunchedEffect(app.light) { setBars(app.light) }
            NotesTheme(app.light) {
                LockGate(app.lock) {
                    NotesScreens(app.notes, app.sync, toOpen, { toOpen = null }, app.light, app.now, app.incoming, { app.incoming = null }, toStart, { toStart = null }) { app.light = it }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    // Null while the notes are still being read
                    if (app.sync != null) {
                        app.syncNow()
                        app.tick()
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
