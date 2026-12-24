// Asks for the fingerprint, the face or the PIN of the phone before the notes are shown. It hides them from someone who
// holds the unlocked phone; it is no encryption, and widgets on the home screen still show their note.
package notesync.app

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.withResumed
import notesync.app.ui.Caps
import notesync.app.ui.LineButton

// Choosing an image or scanning a code leaves the app for a moment and must not lock it
private const val LOCK_AFTER = 60_000L

class AppLock(private val app: Application) : Application.ActivityLifecycleCallbacks {
    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var shown = 0
    private var leftAt = 0L

    // Without a screen lock on the phone nobody could open it again
    val isPossible get() = app.getSystemService(KeyguardManager::class.java).isDeviceSecure

    var isOn by mutableStateOf(settings.getBoolean("lock", false))
        private set
    var isLocked by mutableStateOf(isOn && isPossible)
        private set

    fun turn(on: Boolean) {
        isOn = on
        settings.edit().putBoolean("lock", on).apply()
    }

    fun unlock() {
        isLocked = false
    }

    // time: since the phone was started
    fun comeBack(time: Long = SystemClock.elapsedRealtime()) {
        if (isOn && isPossible && leftAt > 0 && time - leftAt > LOCK_AFTER) {
            isLocked = true
        }
    }

    override fun onActivityStarted(activity: Activity) {
        if (shown++ == 0) {
            comeBack()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (--shown == 0) {
            leftAt = SystemClock.elapsedRealtime()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

@RequiresApi(Build.VERSION_CODES.R)
private fun askForUnlock(activity: Activity, title: String, onUnlock: () -> Unit) {
    BiometricPrompt.Builder(activity)
        .setTitle(title)
        .setAllowedAuthenticators(Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL)
        .build()
        .authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = onUnlock()
        })
}

// What was open and half typed is still there after unlocking
@Composable
fun LockGate(lock: AppLock, content: @Composable () -> Unit) {
    val activity = LocalActivity.current
    val state = rememberSaveableStateHolder()
    LaunchedEffect(lock.isOn) {
        // The picture in the list of recent apps
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity?.setRecentsScreenshotEnabled(!lock.isOn)
        } else {
            activity?.window?.setFlags(if (lock.isOn) WindowManager.LayoutParams.FLAG_SECURE else 0, WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    if (lock.isLocked) {
        LockScreen(lock)
    } else {
        state.SaveableStateProvider("notes") { content() }
    }
}

@Composable
private fun LockScreen(lock: AppLock) {
    val activity = LocalActivity.current as ComponentActivity
    val title = stringResource(R.string.unlock_title)
    val older = rememberLauncherForActivityResult(StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) {
            lock.unlock()
        }
    }
    val ask = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            askForUnlock(activity, title, lock::unlock)
        } else {
            @Suppress("DEPRECATION")
            val intent = activity.getSystemService(KeyguardManager::class.java).createConfirmDeviceCredentialIntent(title, null)
            // Null when the screen lock was removed
            if (intent == null) lock.unlock() else older.launch(intent)
        }
    }
    LaunchedEffect(Unit) { activity.lifecycle.withResumed { ask() } }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Caps(stringResource(R.string.locked), color = MaterialTheme.colorScheme.onSurfaceVariant)
            LineButton(stringResource(R.string.unlock), ask, strong = true)
        }
    }
}
