// Images in a note: added, shown under the title, and opened large
package notesync.app.ui

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import notesync.app.R
import notesync.app.canSaveToDownloads
import notesync.app.data.Notes
import notesync.app.data.Record
import notesync.app.data.TEXT
import notesync.app.data.decodeImage
import notesync.app.data.imageEnding
import notesync.app.data.newId
import notesync.app.data.prepareImage
import notesync.app.saveToDownloads

private const val IN_NOTE = 1080
private const val LARGE = 2000
private const val MAX_ZOOM = 6f
private const val LARGEST_FILE = 50_000_000

// Whether the clipboard holds an image. What it is gets read only when it is pasted.
fun Context.hasCopiedImage(): Boolean = clipboard().primaryClipDescription?.let { it.hasMimeType("image/*") && !it.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) } == true

fun Context.copiedImages(): List<Uri> = clipboard().primaryClip?.let { clip -> List(clip.itemCount) { clip.getItemAt(it).uri } }.orEmpty().filterNotNull()

private fun Context.clipboard() = getSystemService(ClipboardManager::class.java)

// Null when it is so large that it may not fit into memory
private fun readLimited(input: InputStream): ByteArray? {
    val out = ByteArrayOutputStream()
    val part = ByteArray(64 * 1024)
    while (true) {
        val count = input.read(part)
        if (count < 0) {
            return out.toByteArray()
        }
        out.write(part, 0, count)
        if (out.size() > LARGEST_FILE) {
            return null
        }
    }
}

private suspend fun Context.readImage(uri: Uri): ByteArray? = withContext(Dispatchers.IO) {
    // Another app must not be able to name one of this app's own files
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
        return@withContext null
    }
    try {
        contentResolver.openInputStream(uri)?.use(::readLimited)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

// noteId: null = into a new note. Returns the id of the note, or null when none of them could be read.
suspend fun Context.addImages(notes: Notes, noteId: String?, uris: List<Uri>, messages: Messages): String? {
    var target = noteId
    var failed = 0
    for (uri in uris) {
        val image = readImage(uri)?.let { withContext(Dispatchers.Default) { prepareImage(it) } }
        val id = newId()
        val isSaved = image != null && withContext(Dispatchers.IO) {
            try {
                notes.images.save(id, image.bytes)
                true
            } catch (_: IOException) {
                false
            }
        }
        if (image == null || !isSaved) {
            failed++
            continue
        }
        // A new note that was closed meanwhile is gone or in the bin, because it was still empty
        val note = target?.takeIf { notes.get(it)?.number("trashed") == 0L } ?: notes.addNote(TEXT, null)
        target = note
        notes.addImage(note, id, image)
    }
    if (failed > 0) {
        messages.show(getString(R.string.image_failed))
    }
    return target.takeIf { failed < uris.size }
}

// The name and the type an image gets as a file in the downloads. What its record says comes from others and could be
// anything, so only the endings that imageEnding knows are used.
fun savedAs(image: Record): Pair<String, String> {
    val ending = imageEnding(image.text("type"))
    return "notesync-${image.id.take(6)}.$ending" to if (ending == "bin") "application/octet-stream" else "image/$ending"
}

// Null until its file has arrived. Read again when others arrive.
@Composable
private fun rememberPicture(notes: Notes, id: String, side: Int): ImageBitmap? {
    val picture by produceState<ImageBitmap?>(null, id, notes.arrived) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { notes.images.read(id)?.let { decodeImage(it, side) }?.asImageBitmap() }
        }
    }
    return picture
}

@Composable
fun NoteImage(notes: Notes, image: Record, onOpen: () -> Unit) {
    val picture = rememberPicture(notes, image.id, IN_NOTE)
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.open_image)
    val ratio = image.number("width").coerceAtLeast(1).toFloat() / image.number("height").coerceAtLeast(1)
    Box(Modifier.fillMaxWidth().padding(horizontal = SidePadding, vertical = 6.dp), Alignment.Center) {
        Box(
            Modifier
                .heightIn(max = 360.dp)
                .aspectRatio(ratio.coerceIn(0.2f, 5f))
                .border(1.dp, colors.outlineVariant)
                .clickable(picture != null, role = Role.Button, onClick = onOpen)
                .semantics { contentDescription = label },
            Alignment.Center,
        ) {
            if (picture == null) {
                Caps(stringResource(R.string.loading), color = colors.onSurfaceVariant)
            } else {
                Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
    }
}

// scope must outlive the window
@Composable
fun ImageBox(notes: Notes, image: Record, readOnly: Boolean, scope: CoroutineScope, messages: Messages, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val picture = rememberPicture(notes, image.id, LARGE)
    var askRemove by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    if (askRemove) {
        Question(stringResource(R.string.remove_image), stringResource(R.string.remove_image_text), stringResource(R.string.remove), { askRemove = false }, {
            notes.update(image.id, "gone" to true)
            onClose()
        })
        return
    }
    val save = {
        scope.launch {
            val (name, type) = savedAs(image)
            val isSaved = canSaveToDownloads && withContext(Dispatchers.IO) {
                notes.images.read(image.id)?.let { bytes -> saveToDownloads(context, name, type) { it.write(bytes) } } == true
            }
            messages.show(resources.getString(if (isSaved) R.string.image_saved else R.string.file_failed))
        }
        onClose()
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
            Box(
                Modifier.weight(1f).fillMaxWidth().clipToBounds().pointerInput(Unit) {
                    detectTransformGestures { _, pan, change, _ ->
                        zoom = (zoom * change).coerceIn(1f, MAX_ZOOM)
                        val space = Offset(size.width * (zoom - 1) / 2, size.height * (zoom - 1) / 2)
                        offset = (offset + pan).let { Offset(it.x.coerceIn(-space.x, space.x), it.y.coerceIn(-space.y, space.y)) }
                    }
                },
                Alignment.Center,
            ) {
                if (picture != null) {
                    Image(
                        picture, stringResource(R.string.image),
                        Modifier.fillMaxSize().graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = offset.x
                            translationY = offset.y
                        },
                        contentScale = ContentScale.Fit,
                    )
                }
            }
            FlowRow(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(8.dp, Alignment.End), Arrangement.spacedBy(8.dp)) {
                if (!readOnly) {
                    LineButton(stringResource(R.string.remove), { askRemove = true }, danger = true)
                }
                if (canSaveToDownloads) {
                    LineButton(stringResource(R.string.save), save)
                }
                LineButton(stringResource(R.string.close), onClose, strong = true)
            }
        }
    }
}
