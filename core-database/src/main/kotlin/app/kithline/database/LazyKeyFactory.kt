package app.kithline.database

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/** Defers the Keystore operation that unwraps the SQLCipher passphrase until the first real query. */
class LazyKeyFactory(private val passphrase: () -> ByteArray) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = lazy { SupportOpenHelperFactory(passphrase()).create(configuration) }
        return object : SupportSQLiteOpenHelper {
            private var writeAheadLogging: Boolean? = null

            private fun delegate(): SupportSQLiteOpenHelper {
                val created = helper.value
                writeAheadLogging?.let {
                    created.setWriteAheadLoggingEnabled(it)
                    writeAheadLogging = null
                }
                return created
            }

            override val databaseName: String? get() = configuration.name

            override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                if (helper.isInitialized()) helper.value.setWriteAheadLoggingEnabled(enabled) else writeAheadLogging = enabled
            }

            override val writableDatabase: SupportSQLiteDatabase get() = delegate().writableDatabase

            override val readableDatabase: SupportSQLiteDatabase get() = delegate().readableDatabase

            override fun close() {
                if (helper.isInitialized()) helper.value.close()
            }
        }
    }
}
