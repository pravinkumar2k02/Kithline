package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.toBase64
import app.kithline.common.toBase64Url
import app.kithline.protocol.DeviceMismatch
import app.kithline.protocol.EnvelopeType
import app.kithline.protocol.IncomingEnvelope
import app.kithline.protocol.Limits
import app.kithline.protocol.PendingResponse
import app.kithline.protocol.Protocol
import app.kithline.protocol.SendRequest
import app.kithline.protocol.SendResponse
import java.sql.Connection
import java.time.Clock

private const val MAX_QUEUE_PER_DEVICE = 10_000
private const val DEDUPE_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
private val CLIENT_ID = Regex("[A-Za-z0-9_-]{8,64}")

fun validateClientMessageId(id: String) {
    if (!CLIENT_ID.matches(id)) badRequest("invalid_message_id")
}

/** Store-and-forward queue for ciphertext. Nothing here can read message content. */
class MessageService(
    private val db: Database,
    private val hub: ConnectionHub,
    private val limiter: RateLimiter,
    private val metrics: Metrics,
    private val clock: Clock,
) {
    suspend fun send(sender: Principal, destination: String, request: SendRequest): SendResponse {
        limiter.require("send:${sender.accountId}", 1200, 60)
        validateClientMessageId(request.clientMessageId)
        request.groupId?.let(::validateClientMessageId)
        if (request.suite < Protocol.MIN_SUITE) badRequest("suite_refused")
        if (request.envelopes.size > Limits.MAX_ENVELOPES_PER_SEND) badRequest("too_many_envelopes")
        if (request.envelopes.map { it.deviceId }.toSet().size != request.envelopes.size) badRequest("duplicate_device")
        val contents = request.envelopes.associate { envelope ->
            val allowed = if (request.groupId == null) setOf(EnvelopeType.SIGNAL, EnvelopeType.PREKEY) else setOf(EnvelopeType.SENDER_KEY)
            if (envelope.type !in allowed) badRequest("invalid_type")
            envelope.deviceId to decode(envelope.content, "content", Limits.MAX_ENVELOPE_BYTES)
        }
        val now = clock.millis()
        val ttl = (request.ttlSeconds ?: Limits.MAX_ENVELOPE_TTL_SECONDS).coerceIn(1, Limits.MAX_ENVELOPE_TTL_SECONDS)

        val recipients = db.tx {
            queryOne("select 1 from accounts where id = ?", destination) { true } ?: notFound("account_unknown")
            // Blocked senders get the normal answer, and nothing is stored.
            if (isBlocked(owner = destination, other = sender.accountId)) return@tx emptyList()
            val alreadyAccepted = queryOne(
                "select server_timestamp from sent_messages where sender_account = ? and sender_device = ? " +
                    "and client_message_id = ? and recipient = ?",
                sender.accountId, sender.deviceId, request.clientMessageId, destination,
            ) { true } == true
            if (alreadyAccepted) return@tx emptyList()

            val devices = query(
                "select device_id, registration_id from devices where account_id = ?", destination,
            ) { it.getInt(1) to it.getInt(2) }
                .filterNot { destination == sender.accountId && it.first == sender.deviceId }
                .toMap()
            val offered = request.envelopes.associate { it.deviceId to it.registrationId }
            val mismatch = DeviceMismatch(
                missing = (devices.keys - offered.keys).sorted(),
                extra = (offered.keys - devices.keys).sorted(),
                stale = offered.filter { (id, registration) -> devices[id] != null && devices[id] != registration }.keys.sorted(),
            )
            if (mismatch != DeviceMismatch()) throw MismatchException(mismatch)

            execute(
                "insert into sent_messages (sender_account, sender_device, client_message_id, recipient, server_timestamp) " +
                    "values (?, ?, ?, ?, ?)",
                sender.accountId, sender.deviceId, request.clientMessageId, destination, now,
            )
            request.envelopes.sortedBy { it.deviceId }.map { envelope ->
                val recipient = Principal(destination, envelope.deviceId)
                enqueue(
                    this, recipient, sender, envelope.type, request.suite, contents.getValue(envelope.deviceId),
                    request.clientMessageId, request.groupId, request.urgent, now, now + ttl * 1000,
                )
                recipient
            }
        }
        recipients.forEach(hub::wake)
        metrics.envelopesAccepted(recipients.size)
        return SendResponse(now)
    }

    fun enqueue(
        connection: Connection,
        recipient: Principal,
        sender: Principal,
        type: Int,
        suite: Int,
        content: ByteArray,
        clientMessageId: String,
        groupId: String?,
        urgent: Boolean,
        now: Long,
        expiresAt: Long,
    ) {
        // Inserts for one recipient are serialised, so queue order equals commit order and a reader
        // that has seen sequence n can never later find an unread smaller one.
        connection.query(
            "select 1 from devices where account_id = ? and device_id = ? for no key update",
            recipient.accountId, recipient.deviceId,
        ) { }
        val queued = connection.queryOne(
            "select count(*) from envelopes where recipient_account = ? and recipient_device = ?",
            recipient.accountId, recipient.deviceId,
        ) { it.getInt(1) } ?: 0
        if (queued >= MAX_QUEUE_PER_DEVICE) throw ApiException(io.ktor.http.HttpStatusCode.InsufficientStorage, "queue_full")
        connection.execute(
            """
            insert into envelopes (id, recipient_account, recipient_device, sender_account, sender_device, type, suite,
                content, client_message_id, group_id, urgent, server_timestamp, expires_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            Bytes.random(18).toBase64Url(), recipient.accountId, recipient.deviceId, sender.accountId, sender.deviceId,
            type, suite, content, clientMessageId, groupId, urgent, now, expiresAt,
        )
    }

    /** Envelopes queued after [afterSequence], oldest first, together with the last sequence read. */
    suspend fun pending(recipient: Principal, afterSequence: Long, limit: Int): Pair<PendingResponse, Long> = db.tx {
        val rows = query(
            """
            select seq, id, sender_account, sender_device, type, suite, content, server_timestamp, client_message_id, group_id
            from envelopes
            where recipient_account = ? and recipient_device = ? and seq > ? and expires_at > ?
            order by seq limit ?
            """,
            recipient.accountId, recipient.deviceId, afterSequence, clock.millis(), limit + 1,
        ) {
            it.getLong(1) to IncomingEnvelope(
                id = it.getString(2),
                senderAccountId = it.getString(3),
                senderDeviceId = it.getInt(4),
                type = it.getInt(5),
                suite = it.getInt(6),
                content = it.getBytes(7).toBase64(),
                serverTimestamp = it.getLong(8),
                clientMessageId = it.getString(9),
                groupId = it.getString(10),
            )
        }
        val page = rows.take(limit)
        PendingResponse(page.map { it.second }, rows.size > limit) to (page.lastOrNull()?.first ?: afterSequence)
    }

    suspend fun acknowledge(recipient: Principal, ids: List<String>) {
        if (ids.size > 500) badRequest("too_many_ids")
        val now = clock.millis()
        db.tx {
            for (id in ids) {
                val delivered = queryOne(
                    "delete from envelopes where id = ? and recipient_account = ? and recipient_device = ? " +
                        "returning server_timestamp",
                    id, recipient.accountId, recipient.deviceId,
                ) { it.getLong(1) }
                if (delivered != null) metrics.deliveryLatency(now - delivered)
            }
        }
    }

    suspend fun purgeExpired() {
        db.tx {
            execute("delete from envelopes where expires_at <= ?", clock.millis())
            execute("delete from sent_messages where server_timestamp <= ?", clock.millis() - DEDUPE_RETENTION_MS)
        }
    }
}
