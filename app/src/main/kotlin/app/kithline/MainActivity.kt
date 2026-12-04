package app.kithline

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.kithline.database.AppPreferences
import app.kithline.database.ChatRepository
import app.kithline.designsystem.KithlineTheme
import app.kithline.feature.onboarding.OnboardingScreen
import app.kithline.model.ContactCode
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val LOCK_GRACE_MS = 30_000L

/** A request from outside to show something, such as a tapped notification or an invite link. */
data class Destination(val conversation: String? = null, val contactCode: String? = null)

private enum class Root { LOADING, ONBOARDING, MAIN }

/** Whether the app is locked. It outlives the screen, which is rebuilt when the phone is turned. */
class LockState : ViewModel() {
    val locked = mutableStateOf<Boolean?>(null)
    var stoppedAt = 0L
}

@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject lateinit var preferences: AppPreferences
    @Inject lateinit var repository: ChatRepository
    @Inject lateinit var foreground: ForegroundState
    @Inject lateinit var notifier: Notifier

    private val lock by viewModels<LockState>()
    private val destination = mutableStateOf<Destination?>(null)
    private var prompting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Secure until the preference has been read, so nothing flashes into a screenshot.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (savedInstanceState == null) read(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                preferences.settings.collect { settings ->
                    if (settings.screenSecurity) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    val away = lock.stoppedAt > 0 && SystemClock.elapsedRealtime() - lock.stoppedAt > LOCK_GRACE_MS
                    if (lock.locked.value == null || away) lock.locked.value = settings.appLock
                    if (!settings.appLock) lock.locked.value = false
                    lock.stoppedAt = 0
                }
            }
        }
        val root = combine(repository.accountId(), preferences.settings.map { it.onboardingFinished }) { account, onboarded ->
            if (account != null && onboarded) Root.MAIN else Root.ONBOARDING
        }
        setContent {
            KithlineTheme {
                Surface(Modifier.fillMaxSize()) {
                    val state by root.collectAsStateWithLifecycle(Root.LOADING)
                    // Keeps where the user was, and any photo or file still on its way back to
                    // that screen, while the lock screen is in front.
                    val screens = rememberSaveableStateHolder()
                    when {
                        lock.locked.value == null || state == Root.LOADING -> Unit
                        lock.locked.value == true -> LockScreen(::unlock)
                        state == Root.ONBOARDING -> OnboardingScreen()
                        else -> screens.SaveableStateProvider("main") {
                            AskForNotifications()
                            MainNavigation(
                                destination = destination.value,
                                onDestinationHandled = { destination.value = null },
                                onConversationVisible = { id ->
                                    foreground.openConversation = id
                                    if (id != null) notifier.clear(id)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        read(intent)
    }

    private fun read(intent: Intent) {
        val conversation = intent.getStringExtra(EXTRA_CONVERSATION)
        val link = intent.dataString?.takeIf { ContactCode.parse(it) != null }
        if (conversation != null || link != null) destination.value = Destination(conversation, link)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) lock.stoppedAt = SystemClock.elapsedRealtime()
    }

    private fun unlock() {
        if (prompting) return
        prompting = true
        val prompt = BiometricPrompt(
            this,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    prompting = false
                    lock.locked.value = false
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    prompting = false
                    // The screen lock was removed from the device: there is nothing left to ask for.
                    if (errorCode == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL) lock.locked.value = false
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.lock_prompt))
                .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
                .build(),
        )
    }
}

@Composable
private fun LockScreen(onUnlock: () -> Unit) {
    LaunchedEffect(Unit) { onUnlock() }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(Icons.Filled.Lock, contentDescription = null)
        Text(stringResource(R.string.lock_title), style = MaterialTheme.typography.titleLarge)
        Button(onClick = onUnlock) { Text(stringResource(R.string.lock_unlock)) }
    }
}

@Composable
private fun AskForNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
}
