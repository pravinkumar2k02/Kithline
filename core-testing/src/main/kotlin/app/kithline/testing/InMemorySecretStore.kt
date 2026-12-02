package app.kithline.testing

import app.kithline.crypto.SecretStore

/** Test double with real transaction rollback. Not for production: nothing is encrypted or persisted. */
class InMemorySecretStore : SecretStore {
    private var data = HashMap<Pair<String, String>, ByteArray>()
    private var depth = 0

    @Synchronized
    override fun get(namespace: String, key: String): ByteArray? = data[namespace to key]?.copyOf()

    @Synchronized
    override fun put(namespace: String, key: String, value: ByteArray) {
        data[namespace to key] = value.copyOf()
    }

    @Synchronized
    override fun delete(namespace: String, key: String) {
        data.remove(namespace to key)
    }

    @Synchronized
    override fun keys(namespace: String): List<String> = data.keys.filter { it.first == namespace }.map { it.second }

    @Synchronized
    override fun clear() = data.clear()

    override fun <T> transaction(block: () -> T): T = synchronized(this) {
        val snapshot = if (depth == 0) HashMap(data) else null
        depth++
        try {
            block()
        } catch (t: Throwable) {
            if (snapshot != null) data = snapshot
            throw t
        } finally {
            depth--
        }
    }

    /** A copy of the whole state, for writing interoperability vectors. */
    @Synchronized
    fun snapshot(): Map<Pair<String, String>, ByteArray> = HashMap(data)
}
