package app.kithline.database

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "kithline")

enum class NotificationDetail { FULL, SENDER_ONLY, HIDDEN }

/** Device-local interface choices. Nothing secret is kept here. */
data class AppSettings(
    val screenSecurity: Boolean = true,
    val appLock: Boolean = false,
    val notificationDetail: NotificationDetail = NotificationDetail.SENDER_ONLY,
    val stayConnected: Boolean = false,
    val wifiOnlyTransfers: Boolean = false,
    val recordingRetentionDays: Int = 30,
    /** Send call media only through the relay, hiding this device's address from the other side. */
    val relayCallsOnly: Boolean = false,
    val onboardingFinished: Boolean = false,
)

class AppPreferences(private val context: Context) {
    private object Keys {
        val screenSecurity = booleanPreferencesKey("screenSecurity")
        val appLock = booleanPreferencesKey("appLock")
        val notificationDetail = stringPreferencesKey("notificationDetail")
        val stayConnected = booleanPreferencesKey("stayConnected")
        val wifiOnly = booleanPreferencesKey("wifiOnly")
        val retention = intPreferencesKey("recordingRetentionDays")
        val relayOnly = booleanPreferencesKey("relayCallsOnly")
        val onboarded = booleanPreferencesKey("onboardingFinished")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map(::read)

    suspend fun current(): AppSettings = settings.first()

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            screenSecurity = p[Keys.screenSecurity] ?: d.screenSecurity,
            appLock = p[Keys.appLock] ?: d.appLock,
            notificationDetail = NotificationDetail.entries.firstOrNull { it.name == p[Keys.notificationDetail] } ?: d.notificationDetail,
            stayConnected = p[Keys.stayConnected] ?: d.stayConnected,
            wifiOnlyTransfers = p[Keys.wifiOnly] ?: d.wifiOnlyTransfers,
            recordingRetentionDays = p[Keys.retention] ?: d.recordingRetentionDays,
            relayCallsOnly = p[Keys.relayOnly] ?: d.relayCallsOnly,
            onboardingFinished = p[Keys.onboarded] ?: d.onboardingFinished,
        )
    }

    suspend fun update(change: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val next = change(read(p))
            p[Keys.screenSecurity] = next.screenSecurity
            p[Keys.appLock] = next.appLock
            p[Keys.notificationDetail] = next.notificationDetail.name
            p[Keys.stayConnected] = next.stayConnected
            p[Keys.wifiOnly] = next.wifiOnlyTransfers
            p[Keys.retention] = next.recordingRetentionDays
            p[Keys.relayOnly] = next.relayCallsOnly
            p[Keys.onboarded] = next.onboardingFinished
        }
    }
}
