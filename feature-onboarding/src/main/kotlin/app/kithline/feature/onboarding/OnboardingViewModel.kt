package app.kithline.feature.onboarding

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.kithline.common.PhoneNumbers
import app.kithline.database.AppPreferences
import app.kithline.designsystem.errorMessage
import app.kithline.engine.ExpressTurn
import app.kithline.engine.KithlineEngine
import app.kithline.engine.RelaySettings
import app.kithline.protocol.ServerAddress
import app.kithline.protocol.SetPhoneRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class OnboardingStep { LOADING, WELCOME, SERVER, PROFILE, RELAYS, CALL_RELAY, NUMBER, SAFETY }

data class OnboardingState(
    val step: OnboardingStep = OnboardingStep.LOADING,
    /** False for an account that uses public relays and no server, which is the usual way. */
    val ownServer: Boolean = false,
    /** Filled while the relay list is being edited. */
    val relays: RelaySettings? = null,
    val server: String = "",
    val fingerprint: String = "",
    val address: ServerAddress? = null,
    val name: String = "",
    val deviceName: String = Build.MODEL.orEmpty().take(64),
    val number: String = "",
    val discoverable: Boolean = true,
    val busy: Boolean = false,
    val error: Int? = null,
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val engine: KithlineEngine,
    private val preferences: AppPreferences,
) : ViewModel() {
    private val mutable = MutableStateFlow(OnboardingState())
    val state: StateFlow<OnboardingState> = mutable.asStateFlow()

    init {
        viewModelScope.launch {
            // An account without finished onboarding means the app was closed after registering.
            val next = withContext(Dispatchers.IO) {
                when {
                    engine.account == null -> OnboardingStep.WELCOME
                    engine.serverless -> OnboardingStep.SAFETY
                    else -> OnboardingStep.NUMBER
                }
            }
            mutable.update { it.copy(step = next) }
        }
    }

    fun edit(change: (OnboardingState) -> OnboardingState) = mutable.update { change(it).copy(error = null) }

    fun back() = mutable.update {
        when (it.step) {
            OnboardingStep.SERVER -> it.copy(step = OnboardingStep.WELCOME, error = null)
            OnboardingStep.PROFILE -> it.copy(step = if (it.ownServer) OnboardingStep.SERVER else OnboardingStep.WELCOME, error = null)
            OnboardingStep.RELAYS -> it.copy(step = OnboardingStep.PROFILE, error = null)
            OnboardingStep.CALL_RELAY -> it.copy(step = OnboardingStep.RELAYS, error = null)
            else -> it
        }
    }

    fun start() = mutable.update { it.copy(step = OnboardingStep.PROFILE, ownServer = false, address = null, error = null) }

    fun useOwnServer() = mutable.update { it.copy(step = OnboardingStep.SERVER, ownServer = true, error = null) }

    fun editRelays() = work {
        val current = engine.relaySettings()
        mutable.update { it.copy(relays = current, step = OnboardingStep.RELAYS) }
    }

    fun relayProblem(settings: RelaySettings) = engine.relayProblem(settings)

    fun saveRelays(settings: RelaySettings) = work {
        engine.saveRelaySettings(settings)
        mutable.update { it.copy(step = OnboardingStep.PROFILE) }
    }

    fun setUpCallRelay() = mutable.update { it.copy(step = OnboardingStep.CALL_RELAY, error = null) }

    fun useExpressTurn(username: String, password: String, servers: String) = work {
        val settings = ExpressTurn.apply(engine.relaySettings(), username, password, servers) ?: return@work
        engine.saveRelaySettings(settings)
        mutable.update { it.copy(relays = settings, step = OnboardingStep.RELAYS) }
    }

    fun serverScanned(text: String) {
        edit { it.copy(server = text, fingerprint = "") }
        connect()
    }

    fun connect() {
        val current = mutable.value
        val address = ServerAddress.parse(current.server, current.fingerprint.ifBlank { null })
        if (address == null) {
            mutable.update { it.copy(error = R.string.onb_server_invalid) }
            return
        }
        work {
            engine.session.probe(address)
            mutable.update { it.copy(address = address, step = OnboardingStep.PROFILE) }
        }
    }

    fun register() {
        val current = mutable.value
        if (current.name.isBlank()) return
        val device = current.deviceName.ifBlank { Build.MODEL }
        if (!current.ownServer) {
            work {
                engine.registerWithoutServer(current.name, device)
                // Without a server there is no other way for a call to arrive while the app is closed.
                preferences.update { it.copy(stayConnected = true) }
                mutable.update { it.copy(step = OnboardingStep.SAFETY) }
            }
            return
        }
        val address = current.address ?: return
        work {
            engine.register(address, current.name, device)
            mutable.update { it.copy(step = OnboardingStep.NUMBER) }
        }
    }

    fun saveNumber(region: String) {
        val current = mutable.value
        val e164 = PhoneNumbers.toE164(current.number, region.takeIf { !current.number.trim().startsWith("+") })
        if (e164 == null) {
            mutable.update { it.copy(error = R.string.onb_number_invalid) }
            return
        }
        work {
            engine.api.setPhone(SetPhoneRequest(e164, current.discoverable))
            mutable.update { it.copy(step = OnboardingStep.SAFETY) }
        }
    }

    fun skipNumber() = mutable.update { it.copy(step = OnboardingStep.SAFETY, error = null) }

    fun finish(appLock: Boolean) = work {
        preferences.update { it.copy(appLock = appLock, onboardingFinished = true) }
    }

    private fun work(block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                mutable.update { it.copy(busy = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(busy = false, error = errorMessage(e)) }
            }
        }
    }
}
