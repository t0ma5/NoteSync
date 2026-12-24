package notesync.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.OutputStream

const val BACKUP_EVERY = 7 * 24 * 60 * 60 * 1000L

// Older ones need a permission for all files
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
val canSaveToDownloads = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

const val BACKUP_TYPE = "application/octet-stream"

// Into Download/NoteSync, where it stays when the app is removed. Returns whether it worked.
@RequiresApi(Build.VERSION_CODES.Q)
fun saveToDownloads(context: Context, name: String, type: String, write: (OutputStream) -> Unit): Boolean {
    val files = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, type)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/NoteSync")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    return try {
        val file = files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
        val isWritten = try {
            files.openOutputStream(file)?.use { write(it) } != null
        } catch (_: IOException) {
            false
        }
        if (isWritten) {
            files.update(file, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } else {
            files.delete(file, null, null)
        }
        isWritten
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        // For example without space, or while the storage is not there
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}
