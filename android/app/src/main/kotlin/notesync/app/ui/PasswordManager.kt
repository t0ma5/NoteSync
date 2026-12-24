package notesync.app.ui

import android.app.Activity
import android.os.Build
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CredentialManager
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException

// Before Android 14 this would need Google Play services. There, the field for the code offers it through autofill.
val hasPasswordManager = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

enum class Saved { YES, NO, IMPOSSIBLE }

// Android shows its own window for this, with whichever password manager is set up
suspend fun Activity.savePairingCode(code: String): Saved = try {
    CredentialManager.create(this).createCredential(this, CreatePasswordRequest("NoteSync", code))
    Saved.YES
} catch (_: CreateCredentialCancellationException) {
    Saved.NO
} catch (_: CreateCredentialException) {
    Saved.IMPOSSIBLE
}
