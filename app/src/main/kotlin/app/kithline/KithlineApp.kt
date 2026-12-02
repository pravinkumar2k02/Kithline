package app.kithline

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import app.kithline.feature.calls.CallCoordinator
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class KithlineApp : Application(), Configuration.Provider {
    @Inject lateinit var workers: HiltWorkerFactory
    @Inject lateinit var connection: ConnectionController
    @Inject lateinit var calls: CallCoordinator
    @Inject lateinit var foreground: ForegroundState

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workers).build()

    override fun onCreate() {
        super.onCreate()
        calls.appVisible = { foreground.visible.value }
        calls.start()
        connection.start()
    }
}
