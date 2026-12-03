package app.kithline.database

import android.content.Context
import android.security.NetworkSecurityPolicy
import androidx.room.Room
import app.kithline.engine.FileArea
import app.kithline.engine.KithlineEngine
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

class AndroidFileArea(context: Context) : FileArea {
    override val attachments = File(context.filesDir, "attachments").apply { mkdirs() }
    override val temporary = File(context.cacheDir, "open").apply { mkdirs() }
    override val recordings = File(context.filesDir, "recordings").apply { mkdirs() }
}

@Module
@InstallIn(SingletonComponent::class)
object DataModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): KithlineDatabase {
        System.loadLibrary("sqlcipher")
        return Room.databaseBuilder(context, KithlineDatabase::class.java, "kithline.db")
            // The key is read when the database is first opened, which is never on the main thread.
            .openHelperFactory(LazyKeyFactory { DatabaseKey(context).sqlCipherKey() })
            .build()
    }

    @Provides
    @Singleton
    fun repository(database: KithlineDatabase): ChatRepository = ChatRepository(database)

    @Provides
    @Singleton
    fun fileArea(@ApplicationContext context: Context): FileArea = AndroidFileArea(context)

    @Provides
    @Singleton
    fun recordings(database: KithlineDatabase, files: FileArea): RecordingRepository = RecordingRepository(database, files)

    @Provides
    @Singleton
    fun preferences(@ApplicationContext context: Context): AppPreferences = AppPreferences(context)

    @Provides
    @Singleton
    fun engine(@ApplicationContext context: Context, database: KithlineDatabase, files: FileArea): KithlineEngine {
        // Test builds may also talk to a relay on this device or the emulator's host computer. Which
        // addresses may go unencrypted is the build's network security configuration: none, as shipped.
        val policy = NetworkSecurityPolicy.getInstance()
        return KithlineEngine(
            RoomSecretStore(database), RoomChatStore(database), KeystoreDeviceSigner(), files,
            insecureRelayHosts = setOf("localhost", "127.0.0.1", "10.0.2.2").filter(policy::isCleartextTrafficPermitted).toSet(),
        )
    }
}
