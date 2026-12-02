package app.kithline.database

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.kithline.engine.DeviceSigner
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val PROVIDER = "AndroidKeyStore"
private const val DATABASE_WRAP_ALIAS = "kithline.database.wrap"
private const val DEVICE_AUTH_ALIAS = "kithline.device.auth"
private const val IV_BYTES = 12

private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

/**
 * The database key is 32 random bytes, stored only after encryption under a non-exportable
 * Keystore key. Deleting that key makes the database unreadable (cryptographic erasure).
 */
class DatabaseKey(private val context: Context) {
    private val file get() = File(context.noBackupFilesDir, "database.key")

    /**
     * The key in SQLCipher's raw form, x'<64 hex digits>'. It is already uniformly random, so the
     * password stretching SQLCipher would otherwise repeat for every connection adds only delay.
     */
    fun sqlCipherKey(): ByteArray {
        val hex = passphrase().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "x'$hex'".toByteArray(Charsets.US_ASCII)
    }

    @Synchronized
    private fun passphrase(): ByteArray {
        if (file.exists()) {
            val stored = file.readBytes()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, stored, 0, IV_BYTES))
            return cipher.doFinal(stored, IV_BYTES, stored.size - IV_BYTES)
        }
        val passphrase = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val temporary = File(file.path + ".new")
        temporary.writeBytes(cipher.iv + cipher.doFinal(passphrase))
        check(temporary.renameTo(file)) { "could not store the database key" }
        return passphrase
    }

    private fun wrappingKey(): SecretKey {
        (keyStore().getKey(DATABASE_WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(DATABASE_WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }
}

/** The account credential: a P-256 key that is generated in, and never leaves, the Android Keystore. */
class KeystoreDeviceSigner : DeviceSigner {
    override fun ensureKey() {
        if (keyStore().containsAlias(DEVICE_AUTH_ALIAS)) return
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(
                KeyGenParameterSpec.Builder(DEVICE_AUTH_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            generateKeyPair()
        }
    }

    override fun publicKey(): ByteArray =
        keyStore().getCertificate(DEVICE_AUTH_ALIAS)?.publicKey?.encoded ?: error("no device key")

    override fun sign(payload: ByteArray): ByteArray {
        val key = keyStore().getKey(DEVICE_AUTH_ALIAS, null) as? PrivateKey ?: error("no device key")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(payload)
            sign()
        }
    }

    override fun delete() {
        val store = keyStore()
        if (store.containsAlias(DEVICE_AUTH_ALIAS)) store.deleteEntry(DEVICE_AUTH_ALIAS)
    }
}
