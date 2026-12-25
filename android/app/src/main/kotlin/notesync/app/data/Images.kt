// The files of images. The same rules as extension/shared/images.js, see docs/FORMAT.md. A record of kind `image` says to
// which note one belongs; the file itself is sent once and never changes.
package notesync.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_SIDE = 2000
private const val MAX_BYTES = 1_500_000
// A small screenshot stays exactly as it is
private const val KEEP_BYTES = 500_000
private val ID = Regex("[0-9a-z]{20}")

// What it is called when it is saved as a file. The type comes from others, so it could be anything.
fun imageEnding(type: String) = type.removePrefix("image/").takeIf { it in setOf("png", "jpeg", "webp", "gif") } ?: "bin"

// Ids of others become names of files here
fun isId(text: String) = ID.matches(text)

// One file for each image, and an empty one in `unsent` for each that the server doesn't have yet
class ImageFiles(private val folder: File) {
    private val marks = File(folder, "unsent")

    fun file(id: String): File {
        require(isId(id)) { "Not an id" }
        return File(folder, id)
    }

    private fun mark(id: String) = File(marks, file(id).name)

    fun has(id: String) = file(id).isFile
    fun unsent(): List<String> = marks.list().orEmpty().filter { isId(it) && has(it) }
    fun read(id: String): ByteArray? = file(id).takeIf { it.isFile }?.readBytes()

    fun save(id: String, bytes: ByteArray, sent: Boolean = false) {
        folder.mkdirs()
        if (!sent) {
            markUnsent(id)
        }
        // Never half a file under its real name
        val part = File(folder, "$id.part")
        part.writeBytes(bytes)
        if (!part.renameTo(file(id))) {
            throw IOException("The image could not be saved")
        }
    }

    fun markUnsent(id: String) {
        marks.mkdirs()
        mark(id).createNewFile()
    }

    fun markSent(id: String) {
        mark(id).delete()
    }

    // Removes the files of images that were deleted. Only at the start: later a file may wait for its record.
    fun keepOnly(ids: Set<String>) {
        for (file in listOf(folder, marks).flatMap { it.listFiles().orEmpty().toList() }) {
            if (file.isFile && file.name !in ids) {
                file.delete()
            }
        }
    }
}

class Prepared(val bytes: ByteArray, val type: String, val width: Int, val height: Int)

private fun boundsOf(bytes: ByteArray) = BitmapFactory.Options().apply {
    inJustDecodeBounds = true
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
}

// At most `side` pixels long. Null when this phone can't read it. On Android 8 a photo may lie on its side.
fun decodeImage(bytes: ByteArray, side: Int): Bitmap? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        return try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                // One that can also be drawn on and written
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = min(1f, side.toFloat() / max(info.size.width, info.size.height))
                decoder.setTargetSize(max(1, (info.size.width * scale).roundToInt()), max(1, (info.size.height * scale).roundToInt()))
            }
        } catch (_: IOException) {
            null
        }
    }
    val bounds = boundsOf(bytes)
    val options = BitmapFactory.Options()
    while (max(bounds.outWidth, bounds.outHeight) / options.inSampleSize.coerceAtLeast(1) > side) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

private const val LARGEST_FILE = 50_000_000

// Null when it is so large that it may not fit into memory
fun readLimited(input: InputStream): ByteArray? {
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

// Makes an image small enough to be synced. Photos are always written anew, which also removes the place where they were
// taken. Null when this phone can't read it.
fun prepareImage(bytes: ByteArray): Prepared? {
    val bounds = boundsOf(bytes)
    val isSmall = bounds.outWidth in 1..MAX_SIDE && bounds.outHeight in 1..MAX_SIDE
    if (isSmall && (bounds.outMimeType == "image/png" && bytes.size <= KEEP_BYTES || bounds.outMimeType == "image/gif" && bytes.size <= MAX_BYTES)) {
        return Prepared(bytes, bounds.outMimeType, bounds.outWidth, bounds.outHeight)
    }
    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        @Suppress("DEPRECATION")
        Bitmap.CompressFormat.WEBP
    }
    var picture = decodeImage(bytes, MAX_SIDE) ?: return null
    var quality = 88
    while (true) {
        val out = ByteArrayOutputStream()
        if (!picture.compress(format, quality, out)) {
            return null
        }
        if (out.size() <= MAX_BYTES) {
            return Prepared(out.toByteArray(), "image/webp", picture.width, picture.height)
        }
        picture = picture.scale(max(1, picture.width * 4 / 5), max(1, picture.height * 4 / 5))
        quality = 75
    }
}
