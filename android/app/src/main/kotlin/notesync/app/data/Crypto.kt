// Keys, encryption and the pairing code. The same as extension/shared/crypto.js, see docs/FORMAT.md.
package notesync.app.data

import java.net.URI
import java.net.URISyntaxException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json

private const val SALT = "notesync/v1"
private const val IV_BYTES = 12
private const val TAG_BITS = 128
private const val KEY_BYTES = 32

fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

class Keys(vaultKey: ByteArray) {
    // HKDF-SHA256. One round gives 32 bytes, more is never needed.
    private val master = hmac(SALT.toByteArray(), vaultKey)
    private fun derive(info: String, bytes: Int) = hmac(master, info.toByteArray() + byteArrayOf(1)).copyOf(bytes)

    private val encryptKey = SecretKeySpec(derive("encrypt", 32), "AES")
    val token = derive("auth", 32).toHex()
    val vault = derive("vault", 16).toHex()

    private fun hmac(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun newIv() = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }

    // Bytes with a name: iv | encrypted | tag. They only open under the same name.
    // iv is only passed by the tests. Never reuse one with the same key.
    fun encryptBytes(name: String, bytes: ByteArray, iv: ByteArray = newIv()): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptKey, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(name.toByteArray())
        return iv + cipher.doFinal(bytes)
    }

    // Throws when the key is wrong, the data was changed, or it has another name
    fun decryptBytes(name: String, all: ByteArray): ByteArray {
        if (all.size < IV_BYTES) {
            throw GeneralSecurityException("Too short")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, encryptKey, GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(all, IV_BYTES, all.size - IV_BYTES)
    }

    fun encrypt(record: Record, iv: ByteArray = newIv()): String =
        Base64.getEncoder().encodeToString(encryptBytes("v1|${record.id}", record.toJson().toString().toByteArray(), iv))

    // Throws also when what is in it is not a record, see checkRecord
    fun decrypt(id: String, data: String, now: Long = System.currentTimeMillis()): Record {
        val record = checkRecord(Json.parseToJsonElement(String(decryptBytes("v1|$id", Base64.getDecoder().decode(data)))), now)
        require(record.id == id) { "Not the record it should be" }
        return record
    }
}

// PAIRING: all notes of a person, for their own devices. SHARING: one shared note, for someone else.
const val PAIRING = "TN1"
const val SHARING = "TNS1"

fun makeCode(kind: String, server: String, vaultKey: ByteArray): String {
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val text = "$kind.${encoder.encodeToString(server.toByteArray())}.${encoder.encodeToString(vaultKey)}"
    return "$text.${checkOf(text)}"
}

private fun checkOf(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).copyOf(4).toHex()

class Pairing(val server: String, val vaultKey: ByteArray)

// Returns null for anything that isn't a complete, correctly copied code
fun readCode(kind: String, code: String): Pairing? {
    val parts = code.trim().split('.')
    if (parts.size != 4 || parts[0] != kind) {
        return null
    }
    val check = checkOf(parts.take(3).joinToString("."))
    return try {
        val server = URI(String(Base64.getUrlDecoder().decode(parts[1])))
        val vaultKey = Base64.getUrlDecoder().decode(parts[2])
        // Without https only on this device itself, for testing
        val isSafe = server.host != null && (server.scheme == "https" || server.host == "localhost")
        if (parts[3] == check && vaultKey.size == KEY_BYTES && isSafe) Pairing("${server.scheme}://${server.authority}", vaultKey) else null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: URISyntaxException) {
        null
    }
}
