package notesync.app

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import notesync.app.data.CHECKLIST
import notesync.app.data.Clock
import notesync.app.data.Database
import notesync.app.data.Notes
import notesync.app.data.Problem
import notesync.app.data.Record
import notesync.app.data.Sync
import notesync.app.data.SyncState
import notesync.app.data.SyncStatus
import notesync.app.data.TEXT
import notesync.app.data.prepareImage
import notesync.app.data.with
import notesync.app.ui.BackupFiles
import notesync.app.ui.Messages
import notesync.app.ui.NotesScreens
import notesync.app.ui.NotesTheme
import notesync.app.ui.SettingsPage
import notesync.app.ui.formatTime
import notesync.app.widget.TapActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Runs the real app without a phone, and saves pictures of it in build/screenshots
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-xhdpi")
class ScreensTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val app get() = rule.activity.application as NotesApp
    private val notes: Notes get() = app.notes!!

    @Before
    fun waitForNotes() = rule.waitUntil(10_000) { app.notes != null }

    private fun picture(name: String, wait: Boolean = true) {
        val file = File(System.getProperty("screenshots")!!, "$name.png").apply { parentFile!!.mkdirs() }
        if (wait) {
            rule.waitForIdle()
        }
        rule.runOnUiThread {
            // The window in front, for example a menu
            val view = WindowInspector.getGlobalWindowViews().last()
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun fill() = rule.runOnIdle {
        val trip = notes.addNote(TEXT, "travel")
        val text = "# Plan\nTrain at **9:05**, see [timetable](https://example.com)\n\n- [x] Tickets\n- [ ] Hotel\n  - near the station\n\n> Bring an umbrella\n\n`code` and ~~old~~ *new*"
        notes.update(trip, "title" to "Trip to Tampere", "body" to text)
        importBackup(notes, TOMATO_BACKUP)
        val work = notes.addNote(CHECKLIST, "work")
        notes.update(work, "title" to "Work")
        notes.addRows(work, "Send invoice\nBook the meeting room for the first week of January\nCall Mika\nÄäkköset ja ğüşı")
    }

    private fun titles() = notes.list().map { it.text("title") }

    // For the README, see tools/readme-pictures.mjs
    @Test
    fun `the pictures of the README`() {
        assertEquals(6, rule.runOnIdle { importBackup(notes, DEMO) })
        picture("readme-list")
        rule.onNodeWithText("Shopping").performClick()
        rule.onNodeWithText("Done (2)").assertIsDisplayed()
        picture("readme-checklist")
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Weekend in the north").performClick()
        rule.onNodeWithText("Edit").assertIsDisplayed()
        picture("readme-text")
    }

    @Test
    fun `a new checklist`() {
        rule.onNodeWithText("No notes yet").assertIsDisplayed()
        picture("empty")
        rule.onNodeWithText("New checklist").performClick()
        rule.onNodeWithContentDescription("Title").performTextInput("Shopping")
        rule.onNodeWithContentDescription("Add a row").performTextInput("Milk")
        rule.onNode(hasSetTextAction() and hasText("Milk")).performImeAction()
        rule.onNodeWithContentDescription("Add a row").performTextInput("Bread\nEggs\n")
        rule.onNodeWithContentDescription("Milk").performClick()
        rule.onNodeWithText("Done (1)").assertIsDisplayed()
        // Neither of these is confirmed before going back
        rule.onNodeWithContentDescription("Add a row").performTextInput("Butter")
        rule.onNodeWithContentDescription("Tags, with commas").performTextInput("home, #food")
        picture("checklist")
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("3 open").assertIsDisplayed()
        val id = notes.list().single().id
        assertEquals(listOf("Milk", "Bread", "Eggs", "Butter"), notes.rows(id).map { it.text("text") })
        assertEquals(listOf("food", "home"), notes.tags())
        // It is on disk too
        rule.waitUntil(5_000) { Database(app).use { it.load() }.map { it.record }.toSet() == notes.allRecords().toSet() }
    }

    @Test
    fun `a new note left empty is not kept`() {
        rule.onNodeWithText("New checklist").performClick()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("No notes yet").assertIsDisplayed()
    }

    @Test
    fun `list, tags, search, bin and light theme`() {
        fill()
        picture("list")
        rule.onNodeWithContentDescription("New note").performClick()
        picture("menu-new")
        rule.onNodeWithText("Counter").assertIsDisplayed().performClick()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNode(hasContentDescription("Bread")).performClick()
        rule.waitForIdle()
        assertTrue(notes.rows(notes.list().first().id).all { it.flag("done") })
        rule.onNodeWithText("work").performClick()
        rule.onNodeWithText("Shopping").assertDoesNotExist()
        rule.onNodeWithText("All").performClick()
        rule.onNodeWithContentDescription("Search").performClick()
        rule.onNode(hasSetTextAction() and hasContentDescription("Search")).performTextInput("umbrella PLAN")
        rule.onNodeWithText("Bring an umbrella").assertIsDisplayed()
        picture("search")
        rule.onNodeWithText("Trip to Tampere").assertIsDisplayed()
        rule.onNodeWithText("Work").assertDoesNotExist()
        rule.onNode(hasSetTextAction()).performTextInput(" tampere")
        rule.onNodeWithText("Trip to Tampere").assertIsDisplayed()
        picture("search-name")
        rule.onNodeWithContentDescription("Close search").performClick()

        rule.onNodeWithText("Work").performTouchInput { swipeLeft() }
        rule.waitUntil { notes.bin().size == 1 }
        rule.onNodeWithText("Undo").performClick()
        rule.waitUntil { notes.bin().isEmpty() }
        rule.onNodeWithText("Cups").performTouchInput { swipeLeft() }
        rule.waitUntil { notes.bin().size == 1 }
        rule.onNodeWithContentDescription("Menu").performClick()
        picture("menu")
        rule.onNodeWithText("Bin").performClick()
        picture("bin")
        rule.onNodeWithText("Delete").performClick()
        rule.onNodeWithText("Delete 1 note for good?").assertIsDisplayed()
        picture("question")
        rule.onAllNodesWithText("Delete").onLast().performClick()
        rule.onNodeWithText("The bin is empty").assertIsDisplayed()
        rule.onNodeWithText("Undo").assertDoesNotExist()
        rule.onNodeWithContentDescription("Back").performClick()
        openSetting("Light theme")
        rule.onNodeWithText("Light theme").assertIsOn()
        picture("settings-light")
        rule.onNodeWithContentDescription("Back").performClick()
        picture("light")
        openSetting("Light theme")
        rule.onNodeWithText("Light theme").assertIsOff()
        picture("settings")
        rule.onNodeWithText("License").performScrollTo()
        picture("settings-end")
    }

    @Test
    fun `a text note is read formatted and edited plain`() {
        fill()
        rule.onNodeWithText("Trip to Tampere").performClick()
        picture("text")
        rule.onNodeWithText("Edit").performClick()
        rule.onNode(hasSetTextAction() and hasText("# Plan", substring = true)).performTextInput("New ")
        picture("text-edit")
        rule.onNodeWithText("View").performClick()
        rule.waitForIdle()
        assertTrue(notes.list().single { it.text("title") == "Trip to Tampere" }.text("body").contains("New "))
    }

    @Test(timeout = 60_000)
    fun `the pairing window`() {
        openSetting("Sync")
        rule.onNode(hasSetTextAction()).performTextInput("TN1.wrong")
        rule.onNodeWithText("Connect").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("This code is not complete").fetchSemanticsNodes().isNotEmpty() }
        picture("sync-connect")
    }

    @Test(timeout = 60_000)
    fun `tags for several notes`() {
        fill()
        openMenu("Select notes")
        rule.onNodeWithText("Cups").performClick()
        openMenu("Add tags")
        picture("add-tags")
        rule.onNode(hasSetTextAction()).performTextInput("kitchen")
        rule.onNodeWithText("Add").performClick()
        rule.waitForIdle()
        assertTrue("kitchen" in notes.tags())
    }

    @Test
    fun `the sync window without a connection`() {
        fill()
        // Nothing listens there
        rule.runOnIdle { MainScope().launch { app.sync!!.connect(makeCode("http://localhost:9")) } }
        rule.waitUntil(10_000) { app.sync!!.status.problem == Problem.OFFLINE }
        rule.onNodeWithText("Offline").assertIsDisplayed()
        openSetting("Sync")
        // In the settings, and in the window above them
        rule.onAllNodesWithText("The server can’t be reached. Changes wait here.").assertCountEquals(2)
        picture("sync-offline")
        rule.onNodeWithText("Disconnect").performClick()
        rule.onNodeWithText("Disconnect?").assertIsDisplayed()
        rule.onNodeWithText("Disconnect").performClick()
        rule.waitUntil { !app.sync!!.isLinked }
        rule.onNodeWithText("Not connected. The notes are only on this phone.").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Offline").assertDoesNotExist()
        assertEquals(6, notes.list().size)
        assertEquals(null, app.code)
    }

    @Test
    fun `sharing a note`() {
        fill()
        rule.runOnIdle { MainScope().launch { app.sync!!.connect(makeCode("http://localhost:9")) } }
        rule.waitUntil(10_000) { app.sync!!.status.problem == Problem.OFFLINE }
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithContentDescription("Add a row").performTextInput("Half typed")
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Share").performClick()
        rule.onNodeWithText("Share this note?").assertIsDisplayed()
        picture("share-question")
        // Not without the server: another device may have written into the note, and that has to be here first
        rule.onNodeWithText("Share").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Not shared: the server can’t be reached").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Share this note?").assertDoesNotExist()
        assertTrue(notes.shares().isEmpty())

        // With a server that answers
        val sync = Sync(notes, app, MainScope(), FakeServer())
        // Not through the looper of the main thread, which only goes on here when the test asks for something on the screen
        assertTrue(rule.runOnUiThread { runBlocking { withTimeout(10_000) { sync.connect(makeCode("http://localhost:9")) } } })
        assertEquals(null, sync.status.problem)
        rule.runOnUiThread {
            rule.activity.setContent { NotesTheme(false) { NotesScreens(notes, sync, null, {}, false) {} } }
        }
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Share").performClick()
        rule.onNodeWithText("Share").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Copy code").fetchSemanticsNodes().isNotEmpty() }
        picture("share-code")
        rule.onNodeWithText("Close").performClick()
        // Still open, although it has a new id
        rule.onNodeWithText("Half typed").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Shared · 5 open").assertIsDisplayed()
        picture("shared")
        assertEquals(6, notes.list().size)
        rule.waitUntil(5_000) { Database(app).use { it.load() }.toSet() == notes.allEntries().toSet() }
    }

    private fun screenshot(): ByteArray {
        val image = Bitmap.createBitmap(3000, 1500, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(0xFF33AA66.toInt())
            drawText("Screenshot", 300f, 900f, Paint().apply { color = 0xFFFFFFFF.toInt(); textSize = 300f })
        }
        return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    @Test
    fun `an image shared by another app, opened large and removed`() {
        fill()
        val uri = Uri.parse("content://other.app/screenshot")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(screenshot()) }
        val small = prepareImage(screenshot())!!
        assertEquals(2000 to 1000, small.width to small.height)
        assertEquals(null, prepareImage(byteArrayOf(1, 2, 3)))
        rule.runOnUiThread {
            val intent = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(rule.activity, intent)
        }
        rule.onNodeWithText("1 image").assertIsDisplayed()
        rule.onNodeWithText("+ New note").performClick()
        val picture = hasContentDescription("Open image") and isEnabled()
        rule.waitUntil(10_000) { rule.onAllNodes(picture).fetchSemanticsNodes().isNotEmpty() }
        picture("image")
        val note = notes.records("image").single().text("note")
        rule.onNode(picture).performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasContentDescription("Image")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription("Image").assertIsDisplayed()
        picture("image-open")
        rule.onNodeWithText("Close").performClick()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("1 image").assertIsDisplayed()
        picture("image-list")
        rule.onNodeWithText("Image").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(picture).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(picture).performClick()
        rule.onNodeWithText("Remove").performClick()
        rule.onNodeWithText("Remove this image?").assertIsDisplayed()
        rule.onNodeWithText("Remove").performClick()
        rule.waitForIdle()
        assertTrue(notes.imagesOf(note).isEmpty())
    }

    @Test
    fun `a link leads to the other note and back`() {
        fill()
        rule.onNodeWithText("Trip to Tampere").performClick()
        rule.onNodeWithText("Edit").performClick()
        rule.onNode(hasSetTextAction() and hasText("# Plan", substring = true)).performTextInput("[")
        rule.onNode(hasSetTextAction() and hasText("# Plan", substring = true)).performTextInput("[")
        rule.onNodeWithText("Link to a note").assertIsDisplayed()
        picture("link")
        rule.onAllNodesWithText("Work").onLast().performClick()
        rule.waitForIdle()
        val trip = notes.list().single { it.text("title") == "Trip to Tampere" }
        assertTrue(trip.text("body"), "[[Work]]" in trip.text("body"))
        // By itself, so a tap in the middle of the line hits it
        rule.runOnIdle { notes.update(trip.id, "body" to "[[Work]]") }
        rule.onNodeWithText("View").performClick()
        rule.onNode(hasText("Work") and !hasSetTextAction()).performTouchInput { click(Offset(10f, centerY)) }
        rule.onNodeWithText("Call Mika").assertIsDisplayed()
        rule.onNodeWithText("Linked from").assertIsDisplayed()
        picture("linked-from")
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Trip to Tampere").assertIsDisplayed()
        rule.onNodeWithText("Edit").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithContentDescription("New note").assertIsDisplayed()
    }

    @Test
    fun `the app lock hides the notes, and the open one is still there afterwards`() {
        fill()
        openSetting("App lock")
        rule.onNodeWithText("Set a screen lock on this phone first").assertIsDisplayed()
        rule.onNodeWithText("App lock").assertIsOff()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        rule.onNodeWithText("App lock").performClick()
        assertTrue(app.lock.isOn)
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithContentDescription("Add a row").performTextInput("Half typed")
        rule.runOnIdle { app.lock.onActivityStopped(rule.activity) }
        rule.runOnIdle { app.lock.comeBack(SystemClock.elapsedRealtime() + 1_000) }
        assertEquals(false, app.lock.isLocked)
        rule.runOnIdle { app.lock.comeBack(SystemClock.elapsedRealtime() + 61_000) }
        rule.onNodeWithText("Locked").assertIsDisplayed()
        rule.onNodeWithText("Call Mika").assertDoesNotExist()
        picture("locked")
        rule.runOnIdle { app.lock.unlock() }
        rule.onNodeWithText("Half typed").assertIsDisplayed()
        rule.runOnIdle { app.lock.turn(false) }
    }

    private fun openMenu(name: String) {
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText(name).performClick()
    }

    private fun openSetting(name: String) {
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Settings").performClick()
        // Not the title of its group, which can be the same word
        rule.onNode(hasText(name) and hasClickAction()).performScrollTo().performClick()
    }

    @Test
    fun `dates are written the same everywhere`() {
        val time = LocalDateTime.of(2025, 11, 21, 14, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals("21 Nov 2025 · 14:05", formatTime(time))
    }

    @Test
    fun `undo is there for five seconds`() {
        fill()
        for ((title, time, isThere) in listOf(Triple("Work", 4_000L, true), Triple("Cups", 7_000L, false))) {
            rule.waitForIdle()
            val id = notes.findByTitle(title)!!.id
            rule.mainClock.autoAdvance = false
            rule.onNodeWithText(title).performTouchInput { swipeLeft() }
            rule.mainClock.advanceTimeBy(500)
            assertTrue(notes.get(id)!!.number("trashed") > 0)
            rule.mainClock.advanceTimeBy(time)
            rule.onAllNodesWithText("Undo").assertCountEquals(if (isThere) 1 else 0)
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun `a reminder stays on top until it is done`() {
        fill()
        rule.onNodeWithText("Work").performClick()
        openMenu("Remind me")
        rule.onNodeWithText("Tomorrow morning").assertIsDisplayed()
        picture("remind")
        rule.onNodeWithText("Tomorrow morning").performClick()
        val work = notes.list().first { it.text("title") == "Work" }.id
        assertTrue(notes.get(work)!!.number("remind") > System.currentTimeMillis())
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Reminder ·", substring = true).assertDoesNotExist()
        rule.runOnIdle { notes.update(work, "remind" to 1_700_000_000_000) }
        rule.onNodeWithText("Reminder ·", substring = true).assertIsDisplayed()
        picture("reminder")
        rule.onNodeWithText("Done").performClick()
        rule.onNodeWithText("Reminder ·", substring = true).assertDoesNotExist()
        assertEquals(0, notes.get(work)!!.number("remind"))
    }

    @Test
    fun `an older version is restored`() {
        fill()
        val trip = notes.list().first { it.text("title") == "Trip to Tampere" }
        rule.runOnIdle { notes.update(trip.id, "body" to "gone") }
        rule.onNodeWithText("Trip to Tampere").performClick()
        openMenu("Older versions")
        rule.onNodeWithText("Until", substring = true).assertIsDisplayed()
        picture("versions")
        rule.onNodeWithText("Until", substring = true).performClick()
        rule.onNodeWithText("Restore").performClick()
        rule.waitForIdle()
        assertEquals(trip.text("body"), notes.get(trip.id)!!.text("body"))
    }

    @Test
    fun `the shortcuts of the icon, and a tag in the text`() {
        fill()
        fun start(what: String) {
            val tap = Intent(app, TapActivity::class.java).putExtra(START, what)
            Robolectric.buildActivity(TapActivity::class.java, tap).create()
            val next = generateSequence { shadowOf(app).nextStartedActivity }.last()
            assertEquals(MainActivity::class.java.name, next.component!!.className)
            rule.runOnUiThread { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(rule.activity, next) }
            rule.waitForIdle()
        }
        val before = notes.list().size
        start(CHECKLIST)
        rule.onNodeWithContentDescription("Title").performTextInput("Party #Fun")
        // The one that is open is kept, the empty one after it is not
        start(TEXT)
        start(SEARCH)
        assertEquals(before + 1, notes.list().size)
        rule.onNode(hasSetTextAction() and hasContentDescription("Search")).performTextInput("party")
        rule.onNodeWithText("Party #Fun").assertIsDisplayed()
        rule.onNodeWithText("Work").assertDoesNotExist()
        rule.onNodeWithContentDescription("Close search").performClick()
        rule.onNodeWithText("Fun").performClick()
        rule.onNodeWithText("Party #Fun").assertIsDisplayed()
        rule.onNodeWithText("Trip to Tampere").assertDoesNotExist()
        assertEquals(1, notes.tags().count { it.equals("fun", ignoreCase = true) })
    }

    @Test
    fun `several notes at once`() {
        fill()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Select notes").performClick()
        rule.onNodeWithText("0 selected").assertIsDisplayed()
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithText("Cups").performClick()
        rule.onNodeWithText("2 selected").assertIsDisplayed()
        picture("select")
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Pin").performClick()
        rule.waitForIdle()
        assertTrue(listOf("Work", "Cups").all { notes.findByTitle(it)!!.flag("pinned") })
        rule.onNodeWithText("travel").performClick()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Select notes").assertDoesNotExist()
        rule.onNodeWithText("Bin").performClick()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("All").performClick()
        val count = notes.list().size
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Select notes").performClick()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Select all").performClick()
        rule.onNodeWithText("$count selected").assertIsDisplayed()
        rule.onNodeWithText("Delete").performClick()
        rule.waitUntil { notes.bin().size == count }
        rule.onNodeWithText("Undo").performClick()
        rule.waitUntil { notes.list().size == count }
        rule.onNodeWithContentDescription("New note").assertIsDisplayed()
    }

    @Test
    fun `rows go to another list`() {
        fill()
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Move rows").performClick()
        rule.onAllNodesWithText("Call Mika").onLast().performClick()
        picture("move-rows")
        rule.onNodeWithText("Next").performClick()
        picture("move-where")
        rule.onNodeWithText("Shopping").performClick()
        rule.waitForIdle()
        assertTrue(notes.rows(notes.findByTitle("Shopping")!!.id).any { it.text("text") == "Call Mika" })
        rule.onNodeWithText("Undo").performClick()
        rule.waitForIdle()
        assertTrue(notes.rows(notes.findByTitle("Work")!!.id)[2].text("text") == "Call Mika")
    }

    // Closed without a title and without rows, a list goes away
    @Test
    fun `rows come back to a list that was closed empty`() {
        fun rows() = rule.runOnIdle { notes.records("item").filter { it.text("text") == "Only one" }.map { notes.get(it.text("note"))?.number("trashed") } }
        val source = rule.runOnIdle {
            notes.update(notes.addNote(CHECKLIST, null), "title" to "Later")
            notes.addNote(CHECKLIST, null).also { notes.addRows(it, "Only one") }
        }
        rule.onNodeWithText("Only one").performClick()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Move rows").performClick()
        rule.onAllNodesWithText("Only one").onLast().performClick()
        rule.onNodeWithText("Next").performClick()
        rule.onNodeWithText("Later").performClick()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.waitForIdle()
        assertEquals(null, notes.get(source))
        rule.onNodeWithText("Undo").performClick()
        rule.waitForIdle()
        // It was never sent, so it is gone for good. The row must not go with it.
        assertEquals(listOf<Long?>(0L), rows())
        rule.onNodeWithText("The old list is gone. The rows stay where they are.").assertIsDisplayed()
    }

    @Test
    fun `asking for updates`() {
        var answer: String? = null
        rule.runOnUiThread {
            rule.activity.setContent {
                val messages = Messages(rememberCoroutineScope(), remember { SnackbarHostState() }, "")
                NotesTheme(false) { SettingsPage(app.sync!!, BackupFiles({}, {}, {}, null) {}, messages, false, {}, {}, null, {}) { answer } }
            }
        }
        rule.onNodeWithText("Check for updates").performScrollTo().performClick()
        rule.onNodeWithText("GitHub can’t be reached, or has no answer now.").assertIsDisplayed()
        answer = "0.0.9"
        rule.onNodeWithText("Check for updates").performScrollTo().performClick()
        rule.onNodeWithText("This is the latest version.").assertIsDisplayed()
        answer = ""
        rule.onNodeWithText("Check for updates").performScrollTo().performClick()
        rule.onNodeWithText("The latest release has no version for this app.").assertIsDisplayed()
        answer = "99.0"
        rule.onNodeWithText("Check for updates").performScrollTo().performClick()
        rule.onNodeWithText("Download").assertIsDisplayed()
        rule.onNodeWithText("Version 99.0 is out. It installs over this one and keeps the notes.").assertIsDisplayed()
        picture("settings-update")
    }

    @Test
    fun `a list becomes a note and back`() {
        fill()
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithContentDescription("Add a row").performTextInput("Half typed")
        rule.onNodeWithContentDescription("Menu").performClick()
        picture("menu-note")
        rule.onNodeWithText("Make it a note").performClick()
        rule.onNodeWithText("Edit").assertIsDisplayed()
        rule.onNodeWithContentDescription("Half typed").assertIsDisplayed()
        picture("now-a-note")
        rule.onNodeWithText("Undo").performClick()
        rule.waitForIdle()
        assertEquals(CHECKLIST, notes.findByTitle("Work")!!.text("type"))
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Make it a note").performClick()
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Make it a checklist").performClick()
        rule.waitForIdle()
        val work = notes.findByTitle("Work")!!
        assertEquals("Half typed" to 5, notes.rows(work.id).last().text("text") to notes.rows(work.id).size)
        rule.onNodeWithContentDescription("Add a row").assertIsDisplayed()
    }

    @Test
    fun `tasks in a text, a list pasted into the title, and marked text of another app`() {
        fill()
        rule.onNodeWithText("Trip to Tampere").performClick()
        rule.onNodeWithContentDescription("Hotel").performClick()
        picture("tasks")
        assertTrue("- [x] Hotel" in notes.list().first { it.text("title") == "Trip to Tampere" }.text("body"))
        rule.onNodeWithContentDescription("Tickets").performClick()
        assertTrue("- [ ] Tickets" in notes.list().first { it.text("title") == "Trip to Tampere" }.text("body"))
        rule.onNodeWithContentDescription("Back").performClick()

        rule.onNodeWithContentDescription("New note").performClick()
        rule.onNodeWithText("Checklist").performClick()
        rule.onNodeWithContentDescription("Title").performTextInput("- Flour\n- [x] Sugar")
        rule.onNodeWithText("Flour").assertIsDisplayed()
        rule.onNodeWithText("Done (1)").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back").performClick()

        val marked = Intent(Intent.ACTION_PROCESS_TEXT).setClass(app, SaveActivity::class.java).putExtra(Intent.EXTRA_PROCESS_TEXT, " Marked words ")
        assertTrue(Robolectric.buildActivity(SaveActivity::class.java, marked).create().get().isFinishing)
        rule.waitForIdle()
        assertEquals("Marked words" to listOf("saved"), notes.list().first { it.text("body").startsWith("Marked") }.run { text("body") to list("tags") })
    }

    @Test
    fun `text shared by another app`() {
        fill()
        fun send(text: String) = rule.runOnUiThread {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "A page").putExtra(Intent.EXTRA_TEXT, text)
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(rule.activity, intent)
        }
        send("https://example.com/new")
        rule.onNodeWithText("Add to").assertIsDisplayed()
        picture("incoming")
        rule.onNodeWithText("+ New note").performClick()
        rule.waitForIdle()
        assertEquals("https://example.com/new", notes.list().first { it.text("title") == "A page" }.text("body"))
        assertEquals(listOf("saved"), notes.list().first { it.text("title") == "A page" }.list("tags"))
        // With that note open, into a list
        send("Oranges\nApples")
        rule.onAllNodesWithText("Shopping").onLast().performClick()
        rule.onNodeWithText("Apples").assertIsDisplayed()
        assertEquals(null, app.incoming)
    }

    @Test
    fun `the weekly backup is saved once`() {
        // The app looks by itself too, and must not do it in the middle of this
        rule.runOnIdle { app.weeklyBackup = false }
        fill()
        app.getSharedPreferences("settings", 0).edit().remove("lastBackup").commit()
        fun saved() = shadowOf(app.contentResolver).insertStatements.map { it.contentValues }
        val before = saved().size
        rule.runOnIdle { app.weeklyBackup = true }
        rule.runOnUiThread { app.scope.launch { app.tick() } }
        rule.waitUntil(5_000) { app.getSharedPreferences("settings", 0).getLong("lastBackup", 0) > 0 }
        val file = saved().last()
        assertEquals("Download/NoteSync", file.getAsString("relative_path"))
        assertTrue(file.getAsString("_display_name").startsWith("notesync-"))
        rule.runOnUiThread { app.scope.launch { app.tick() } }
        rule.waitForIdle()
        assertEquals(before + 1, saved().size)
        openSetting("Weekly backup")
        rule.onNodeWithText("Weekly backup").assertIsOff()
        assertEquals(false, app.weeklyBackup)
    }

    @Test
    fun `the people of the admin`() {
        rule.onNodeWithContentDescription("Menu").performClick()
        rule.onNodeWithText("Settings").performClick()
        rule.onNode(hasText("Sync") and hasClickAction()).assertIsDisplayed()
        rule.onNodeWithText("People").assertDoesNotExist()
        rule.runOnIdle {
            app.code = makeCode("http://localhost:9")
            app.status = SyncStatus(1, null, admin = true)
            notes.addPerson("Mika", ByteArray(32))
            notes.addPerson("Someone with a very long name", ByteArray(32) { 1 })
        }
        // As after a restart
        val restarted = Sync(notes, app, MainScope())
        rule.runOnUiThread {
            rule.activity.setContent { NotesTheme(false) { NotesScreens(notes, restarted, null, {}, false) {} } }
        }
        openSetting("People")
        rule.onNodeWithText("Mika").assertIsDisplayed()
        picture("people")
        rule.onAllNodesWithText("Code").onFirst().performClick()
        rule.onNodeWithText("Copy code").assertIsDisplayed()
        rule.onNodeWithText("Close").performClick()
        rule.onAllNodesWithText("Remove").onLast().performClick()
        rule.onNodeWithText("Remove Someone with a very long name?").assertIsDisplayed()
        // The server can't be reached: nothing changes
        rule.onNodeWithText("Remove").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Mika").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, notes.people().size)
    }

    @Test
    fun `a very long note is read back`() {
        val text = "ğ🍅 long ".repeat(300_000)
        rule.runOnIdle { notes.adopt(listOf(Record("0123456789abcdefghij", "note").with(mapOf("type" to TEXT, "body" to text, "trashed" to 1), Clock("device01")))) }
        rule.waitUntil(20_000) { Database(app).use { it.load() }.singleOrNull()?.record?.text("body") == text }
    }

    @Test
    fun `the sync state is on disk`() {
        val id = rule.runOnIdle { notes.addNote(TEXT, null).also { notes.startOver("an epoch") } }
        rule.waitUntil(5_000) { Database(app).use { it.syncState() } == SyncState("an epoch", 0, restarted = true) }
        rule.runOnIdle { notes.applySync(emptyList(), listOf(notes.get(id)!! to 7L), 7) }
        rule.waitUntil(5_000) { Database(app).use { it.syncState() } == SyncState("an epoch", 7, restarted = true) }
        // With shared notes, and without them again
        val shared = rule.runOnIdle { notes.shareNote(id).also { notes.startOver("shared epoch", notes.shares().keys.single()) } }
        rule.waitUntil(5_000) { Database(app).use { it.syncState() }.shares.values.toList() == listOf(SyncState("shared epoch", 0, restarted = true)) }
        rule.runOnIdle {
            notes.delete(listOf(shared))
            notes.forgetLeft()
        }
        rule.waitUntil(5_000) { Database(app).use { it.syncState().shares.isEmpty() && it.load().none { entry -> entry.space != null } } }
        rule.runOnIdle { notes.applySync(emptyList(), emptyList(), 7) }
        assertEquals(notes.allEntries().toSet(), Database(app).use { it.load() }.toSet())
    }

    @Test
    fun `rows move by their handle and leave with a swipe`() {
        fill()
        rule.onNodeWithText("Work").performClick()
        val id = notes.list().single { it.text("title") == "Work" }.id
        fun rows() = notes.rows(id).map { it.text("text").take(4) }
        assertEquals(listOf("Send", "Book", "Call", "Ääkk"), rows())
        val density = rule.density.density
        rule.onNodeWithText("Send invoice").performTouchInput {
            down(center.copy(x = 372 * density - 54 * density))
            repeat(40) {
                moveBy(androidx.compose.ui.geometry.Offset(0f, 4 * density))
                advanceEventTime(16)
            }
        }
        picture("dragging")
        rule.onNodeWithText("Send invoice").performTouchInput { up() }
        rule.waitForIdle()
        // 160 dp down: past a row of two lines (73) and two of one line (49 each)
        assertEquals(listOf("Book", "Call", "Ääkk", "Send"), rows())
        rule.onNodeWithText("Call Mika").performTouchInput { swipeLeft() }
        rule.waitUntil { rows().size == 3 }
        rule.onNodeWithText("Undo").performClick()
        rule.waitUntil { rows().size == 4 }
    }

    @Test
    fun `notes move after a long press`() {
        fill()
        assertEquals(listOf("Shopping", "Work", "Trip to Tampere", "Second", "Cups", "Broken"), titles())
        val density = rule.density.density
        rule.onNodeWithText("Work").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            repeat(25) {
                moveBy(androidx.compose.ui.geometry.Offset(0f, 4 * density))
                advanceEventTime(16)
            }
            up()
        }
        rule.waitForIdle()
        assertEquals(listOf("Shopping", "Trip to Tampere", "Second", "Work", "Cups", "Broken"), titles())
    }
}
