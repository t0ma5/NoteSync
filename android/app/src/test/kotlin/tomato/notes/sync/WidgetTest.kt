package tomato.notes.sync

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tomato.notes.sync.data.CHECKLIST
import tomato.notes.sync.data.TEXT
import tomato.notes.sync.widget.Look
import tomato.notes.sync.widget.NoteWidget
import tomato.notes.sync.widget.WidgetActivity
import tomato.notes.sync.widget.WidgetSettings
import tomato.notes.sync.widget.buildWidget
import tomato.notes.sync.widget.rowsOf
import tomato.notes.sync.widget.showWidgets

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-xhdpi")
class WidgetTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<NotesApp>()
    private val manager = AppWidgetManager.getInstance(app)
    private val notes get() = app.notes!!

    private fun run(ms: Long = 1000) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before
    fun waitForNotes() {
        repeat(500) {
            if (app.notes == null) {
                Thread.sleep(10)
                run(10)
            }
        }
    }

    private fun place(note: String, look: Look): Int {
        val id = shadowOf(manager).createWidget(NoteWidget::class.java, R.layout.widget)
        WidgetSettings(app).save(id, note, look)
        showWidgets(app, notes)
        run()
        return id
    }

    private fun shopping(): String {
        val id = notes.addNote(CHECKLIST, null)
        notes.update(id, "title" to "Shopping")
        notes.addRows(id, "Milk\nBread\nCoffee, the dark one from the market hall")
        notes.update(notes.rows(id)[1].id, "done" to true)
        return id
    }

    private fun View.texts(): List<String> = when (this) {
        is TextView -> if (visibility == View.VISIBLE) listOf(text.toString()).filter { it.isNotEmpty() } else emptyList()
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).texts() }
        else -> emptyList()
    }

    // Android fills the list only inside the frame a launcher puts around a widget
    private fun framed(widget: Int) = AppWidgetHostView(app).apply {
        setAppWidget(widget, null)
        updateAppWidget(buildWidget(app, notes, widget))
    }

    // Over something like a wallpaper
    private fun picture(widgets: List<Int>) {
        val (width, height) = 640 to 420
        val image = Bitmap.createBitmap(width + 80, (height + 40) * widgets.size + 40, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val colors = intArrayOf(0xFFE8A87C.toInt(), 0xFFC38D9E.toInt(), 0xFF41B3A3.toInt(), 0xFFF5F5F0.toInt())
        canvas.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, image.width.toFloat(), image.height.toFloat(), colors, null, Shader.TileMode.CLAMP) })
        for ((i, widget) in widgets.withIndex()) {
            val frame = FrameLayout(app)
            frame.addView(framed(widget))
            repeat(3) {
                frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                frame.layout(0, 0, width, height)
                run(100)
            }
            canvas.save()
            canvas.translate(40f, 40f + i * (height + 40))
            frame.draw(canvas)
            canvas.restore()
        }
        val file = File(System.getProperty("screenshots")!!, "widget.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `it shows the note and follows its changes`() {
        val list = shopping()
        val text = notes.addNote(TEXT, null)
        notes.update(text, "title" to "Trip", "body" to "# Plan\nTrain at **9:05**\n\n- [x] Tickets\n- [ ] Hotel\n- umbrella")
        val widgets = listOf(place(list, Look.GLASS), place(text, Look.CLEAR), place(list, Look.DARK))
        picture(widgets)
        fun title() = shadowOf(manager).getViewFor(widgets[0]).findViewById<TextView>(R.id.widget_title).text.toString()
        assertEquals("Shopping", title())
        assertEquals(3, framed(widgets[0]).findViewById<ListView>(R.id.widget_rows).adapter.count)
        assertEquals(listOf("Milk", "Coffee, the dark one from the market hall", "Bread"), rowsOf(app, notes, notes.get(list)!!).map { it.text.toString() })
        assertEquals(listOf("Plan", "Train at 9:05", "✓ Tickets", "○ Hotel", "• umbrella"), rowsOf(app, notes, notes.get(text)!!).map { it.text.toString() })

        // Shown by itself after a change, also when sharing gave the note a new id
        notes.update(list, "title" to "Groceries")
        run()
        assertEquals("Groceries", title())
        val shared = notes.shareNote(list)
        notes.update(shared, "title" to "Together")
        run()
        assertEquals("Together", title())
        notes.update(shared, "trashed" to 1)
        run()
        assertEquals("Choose a note", title())
    }

    @Test
    fun `a tap ticks a row`() {
        val row = notes.rows(shopping()).first().id
        val tick = Intent(app, NoteWidget::class.java).setAction("tomato.notes.sync.TICK").putExtra("row", row)
        NoteWidget().onReceive(app, tick)
        run()
        assertTrue(notes.get(row)!!.flag("done"))
        NoteWidget().onReceive(app, tick)
        run()
        assertTrue(!notes.get(row)!!.flag("done"))
        // Nothing for a row that is gone
        notes.update(row, "gone" to true)
        NoteWidget().onReceive(app, tick)
        run()
    }

    @Test
    fun `choosing a note when it is placed`() {
        val list = shopping()
        val widget = shadowOf(manager).createWidget(NoteWidget::class.java, R.layout.widget)
        val intent = Intent(app, WidgetActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
        ActivityScenario.launchActivityForResult<WidgetActivity>(intent).use { scenario ->
            rule.onNodeWithText("CLEAR").performClick()
            rule.onNodeWithText("Shopping").assertIsDisplayed()
            scenario.onActivity { activity ->
                val view = activity.window.decorView
                val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(image))
                val file = File(System.getProperty("screenshots")!!, "widget-choice.png").apply { parentFile!!.mkdirs() }
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            rule.onNodeWithText("Shopping").performClick()
            assertEquals(android.app.Activity.RESULT_OK, scenario.result.resultCode)
        }
        assertEquals(list to Look.CLEAR, WidgetSettings(app).note(widget) to WidgetSettings(app).look(widget))
        assertEquals(1, manager.getAppWidgetIds(ComponentName(app, NoteWidget::class.java)).size)
    }

    @Test
    fun `a tap on the title opens the note`() {
        val list = shopping()
        val other = notes.addNote(CHECKLIST, null)
        notes.update(other, "title" to "Other")
        fun intent(id: String) = Intent(app, MainActivity::class.java).putExtra(OPEN_NOTE, id)
        ActivityScenario.launch<MainActivity>(intent(list)).use { scenario ->
            rule.onNodeWithText("Milk").assertIsDisplayed()
            rule.onNodeWithText("DONE (1)").assertIsDisplayed()
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intent(other)) }
            rule.onNodeWithText("DONE (1)").assertDoesNotExist()
            rule.onNodeWithText("Other").assertIsDisplayed()
        }
    }
}
