package app.kithline.feature.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.kithline.common.PhoneNumbers
import app.kithline.database.AppPreferences
import app.kithline.database.AppSettings
import app.kithline.database.ChatRepository
import app.kithline.designsystem.errorMessage
import app.kithline.designsystem.forgetWebSignIns
import app.kithline.engine.ExpressTurn
import app.kithline.engine.FileArea
import app.kithline.engine.KithlineEngine
import app.kithline.engine.RelaySettings
import app.kithline.model.ClientSettings
import app.kithline.model.LocalAccount
import app.kithline.protocol.AccountExport
import app.kithline.protocol.DeviceInfo
import app.kithline.protocol.PhoneStatus
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.Protocol
import app.kithline.protocol.SetPhoneRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsState(
    val account: LocalAccount? = null,
    /** True for an account that uses public relays and no server. */
    val serverless: Boolean = false,
    val relays: RelaySettings? = null,
    val client: ClientSettings = ClientSettings(),
    /** Null until the server has answered. */
    val privacy: PrivacySettings? = null,
    val phone: PhoneStatus? = null,
    val devices: List<DeviceInfo>? = null,
    val attachmentBytes: Long = 0,
    val recordingBytes: Long = 0,
    val message: Int? = null,
    val offerOfflineErase: Boolean = false,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val engine: KithlineEngine,
    private val preferences: AppPreferences,
    private val files: FileArea,
    repository: ChatRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val mutable = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = mutable.asStateFlow()
    val app = preferences.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())
    val contacts = repository.contacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun load() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                fun size(directory: File) = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                val serverless = engine.serverless
                mutable.update {
                    it.copy(
                        account = engine.account, client = engine.chats.settings(),
                        serverless = serverless, relays = if (serverless) engine.relaySettings() else null,
                        attachmentBytes = size(files.attachments), recordingBytes = size(files.recordings),
                    )
                }
                if (engine.account == null || serverless) return@withContext
                runCatching { engine.api.privacy() }.onSuccess { privacy -> mutable.update { it.copy(privacy = privacy) } }
                runCatching { engine.api.phoneStatus() }.onSuccess { phone -> mutable.update { it.copy(phone = phone) } }
                runCatching { engine.api.devices().devices }.onSuccess { devices -> mutable.update { it.copy(devices = devices) } }
            }
        }
    }

    fun consumedMessage() = mutable.update { it.copy(message = null) }

    fun dismissOfflineErase() = mutable.update { it.copy(offerOfflineErase = false) }

    private fun work(success: Int? = null, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                if (success != null) mutable.update { it.copy(message = success) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(message = errorMessage(e)) }
            }
        }
    }

    fun updateApp(change: (AppSettings) -> AppSettings) = work { preferences.update(change) }

    fun updateClient(settings: ClientSettings) = work {
        engine.chats.saveSettings(settings)
        mutable.update { it.copy(client = settings) }
    }

    fun updatePrivacy(settings: PrivacySettings) = work {
        engine.api.setPrivacy(settings)
        mutable.update { it.copy(privacy = settings) }
    }

    fun saveNumber(input: String, region: String, discoverable: Boolean) {
        val e164 = PhoneNumbers.toE164(input, region.takeIf { it.isNotEmpty() && !input.trim().startsWith("+") })
        if (e164 == null) {
            mutable.update { it.copy(message = R.string.set_number_invalid) }
            return
        }
        work {
            val phone = engine.api.setPhone(SetPhoneRequest(e164, discoverable))
            mutable.update { it.copy(phone = phone) }
        }
    }

    fun removeNumber() = work {
        val phone = engine.api.setPhone(SetPhoneRequest(null))
        mutable.update { it.copy(phone = phone) }
    }

    fun resetKeys() = work(R.string.set_reset_done) { engine.resetEncryptionKeys() }

    fun relayProblem(settings: RelaySettings) = engine.relayProblem(settings)

    fun saveRelays(settings: RelaySettings) = work(R.string.set_connection_saved) { store(settings) }

    /** Takes over the credentials the user's own ExpressTURN account page showed. */
    fun useExpressTurn(username: String, password: String, servers: String) = work(R.string.set_connection_saved) {
        ExpressTurn.apply(engine.relaySettings(), username, password, servers)?.let { store(it) }
    }

    private suspend fun store(settings: RelaySettings) {
        engine.saveRelaySettings(settings)
        // "Always relay" without a call relay would stop every call.
        if (!settings.usesCallRelay) preferences.update { it.copy(relayCallsOnly = false) }
        mutable.update { it.copy(relays = settings) }
    }

    fun revoke(deviceId: Int) = work {
        engine.api.removeDevice(deviceId)
        val devices = engine.api.devices().devices
        mutable.update { it.copy(devices = devices) }
    }

    fun logout() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { engine.logout() }
                preferences.update { AppSettings() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.update { it.copy(offerOfflineErase = true) }
            }
        }
    }

    fun eraseOffline() {
        forgetWebSignIns()
        work {
            engine.wipe()
            preferences.update { AppSettings() }
        }
    }

    fun deleteAccount() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { engine.deleteAccount() }
                forgetWebSignIns()
                preferences.update { AppSettings() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Without a server, an account can still be erased here when no relay can be told.
                mutable.update { if (it.serverless) it.copy(offerOfflineErase = true) else it.copy(message = errorMessage(e)) }
            }
        }
    }

    fun export(target: Uri) = work(R.string.set_export_done) {
        val data = Protocol.json.encodeToString(AccountExport.serializer(), engine.api.export())
        context.contentResolver.openOutputStream(target)!!.use { it.write(data.toByteArray()) }
    }
}
