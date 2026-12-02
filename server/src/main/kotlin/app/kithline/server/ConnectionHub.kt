package app.kithline.server

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel

/** Live WebSocket connections of this server process, one per device. */
class ConnectionHub {
    sealed interface Signal {
        /** New envelopes are queued. */
        data object Wake : Signal

        /** The device was removed or replaced; the socket must close. */
        data class Close(val reason: String) : Signal
    }

    class Connection {
        val signals = Channel<Signal>(capacity = 16)
    }

    private val connections = ConcurrentHashMap<Principal, Connection>()

    val size: Int get() = connections.size

    fun register(principal: Principal): Connection {
        val connection = Connection()
        connections.put(principal, connection)?.signals?.trySend(Signal.Close("replaced"))
        return connection
    }

    fun unregister(principal: Principal, connection: Connection) {
        connections.remove(principal, connection)
    }

    /** A full signal buffer means a wake-up is already pending, so dropping this one is harmless. */
    fun wake(principal: Principal) {
        connections[principal]?.signals?.trySend(Signal.Wake)
    }

    suspend fun disconnect(principal: Principal, reason: String) {
        connections.remove(principal)?.signals?.send(Signal.Close(reason))
    }

    fun isOnline(accountId: String): Boolean = connections.keys.any { it.accountId == accountId }
}
