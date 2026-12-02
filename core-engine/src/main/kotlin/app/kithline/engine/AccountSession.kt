package app.kithline.engine

import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.model.LocalAccount
import app.kithline.network.ApiFailure
import app.kithline.network.KithlineApi
import app.kithline.network.TokenSource
import app.kithline.protocol.DeviceDescriptor
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.Protocol
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.ServerAddress
import app.kithline.protocol.ServerInfo
import app.kithline.protocol.SessionResponse
import app.kithline.protocol.SigningPayloads
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class UnsupportedServer(version: Int) : Exception("server speaks API version $version")

/** Registration and device-key login. There are no passwords and no reusable secrets on the wire. */
class AccountSession(
    private val ctx: EngineContext,
    private val apiFactory: (ServerAddress, TokenSource) -> KithlineApi,
    private val onRevoked: () -> Unit,
) : TokenSource {
    private val mutex = Mutex()

    @Volatile
    private var session: SessionResponse? = null

    @Volatile
    var serverInfo: ServerInfo? = null
        private set

    /** Points the client at the server of an existing account. */
    fun attach() {
        val account = ctx.chats.account() ?: return
        ctx.apiOrNull = apiFactory(ServerAddress(account.serverUrl, account.serverCertificateSha256), this)
    }

    fun detach() {
        ctx.apiOrNull = null
        session = null
        serverInfo = null
    }

    suspend fun probe(address: ServerAddress): ServerInfo {
        val info = apiFactory(address, this).info()
        if (info.apiVersion != Protocol.API_VERSION) throw UnsupportedServer(info.apiVersion)
        return info
    }

    suspend fun register(address: ServerAddress, displayName: String, deviceName: String): LocalAccount {
        check(ctx.chats.account() == null) { "already registered" }
        val api = apiFactory(address, this)
        serverInfo = probe(address)
        ctx.signer.ensureKey()
        if (!ctx.crypto.hasIdentity()) ctx.crypto.createIdentity()
        val keys = ctx.crypto.publishableKeys()
        val challenge = api.challenge()
        val publicKey = ctx.signer.publicKey()
        val signature = ctx.signer.sign(SigningPayloads.register(challenge.nonce.fromBase64(), publicKey, keys.identityKey.fromBase64()))
        val response = api.register(
            RegisterRequest(
                challenge.challengeId, publicKey.toBase64(), signature.toBase64(),
                DeviceDescriptor(deviceName.take(64), "android"), keys,
            ),
        )
        val account = LocalAccount(
            response.accountId, response.deviceId, displayName.trim().take(64), address.url, address.certificateSha256,
        )
        ctx.chats.saveAccount(account)
        session = response
        ctx.apiOrNull = api
        return account
    }

    override suspend fun token(refresh: Boolean): String = mutex.withLock {
        val existing = session
        if (!refresh && existing != null && existing.expiresAt - 60_000 > ctx.clock()) return@withLock existing.accessToken
        val account = ctx.account()
        val api = ctx.api
        val challenge = api.challenge()
        val signature = ctx.signer.sign(SigningPayloads.login(challenge.nonce.fromBase64(), account.accountId, account.deviceId))
        val fresh = try {
            api.login(LoginRequest(challenge.challengeId, account.accountId, account.deviceId, signature.toBase64()))
        } catch (e: ApiFailure) {
            // The device was removed from the account: erase what it held.
            if (e.status == 401 && e.code == "device_unknown") onRevoked()
            throw e
        }
        session = fresh
        fresh.accessToken
    }
}
