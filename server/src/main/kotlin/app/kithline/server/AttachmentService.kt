package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.toBase64Url
import app.kithline.protocol.UploadState
import io.ktor.http.HttpStatusCode
import java.io.OutputStream
import java.sql.Connection
import java.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** AES-GCM streaming adds a header and a tag per segment; allow that much over the plaintext limit. */
private fun maxCiphertext(maxPlain: Long) = maxPlain + (maxPlain / (1 shl 20) + 2) * 32 + 64

class ByteSpan(val start: Long, val endInclusive: Long) {
    val length get() = endInclusive - start + 1
}

/** Parses a single `Range: bytes=a-` or `bytes=a-b` header against an object of [size] bytes. */
fun parseRange(header: String?, size: Long): ByteSpan? {
    if (header == null) return null
    val match = Regex("bytes=(\\d{1,18})-(\\d{0,18})").matchEntire(header.trim()) ?: badRequest("invalid_range")
    val start = match.groupValues[1].toLong()
    val end = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLong()?.coerceAtMost(size - 1) ?: (size - 1)
    if (start >= size || end < start) throw ApiException(HttpStatusCode.RequestedRangeNotSatisfiable, "invalid_range")
    return ByteSpan(start, end)
}

/**
 * Resumable storage of encrypted files. The server sees ciphertext sizes and hashes only. A random
 * 192-bit id, shared inside an encrypted message, is what lets a recipient download.
 */
class AttachmentService(
    private val db: Database,
    private val blobs: BlobStore,
    private val limiter: RateLimiter,
    private val config: ServerConfig,
    private val clock: Clock,
) {
    private class Row(val id: String, val owner: String, val size: Long, val partBytes: Int, val complete: Boolean, val expiresAt: Long) {
        val partCount get() = ((size + partBytes - 1) / partBytes).toInt()
        fun partSize(part: Int) = if (part == partCount - 1) (size - part.toLong() * partBytes).toInt() else partBytes
    }

    suspend fun create(principal: Principal, size: Long): UploadState {
        limiter.require("upload:${principal.accountId}", 600, 3600)
        if (size <= 0 || size > maxCiphertext(config.maxAttachmentBytes)) {
            throw ApiException(HttpStatusCode.PayloadTooLarge, "attachment_too_large")
        }
        val id = Bytes.random(24).toBase64Url()
        val now = clock.millis()
        val expires = now + config.attachmentRetentionDays * 86_400_000L
        db.tx {
            val used = used(this, principal.accountId)
            if (used + size > config.accountStorageQuotaBytes) throw ApiException(HttpStatusCode.InsufficientStorage, "quota_exceeded")
            execute(
                "insert into attachments (id, owner_account, size, part_bytes, created_at, expires_at) values (?, ?, ?, ?, ?, ?)",
                id, principal.accountId, size, config.partBytes, now, expires,
            )
        }
        return UploadState(id, size, config.partBytes, emptyList(), false, expires)
    }

    fun used(connection: Connection, accountId: String): Long =
        connection.queryOne("select coalesce(sum(size), 0) from attachments where owner_account = ?", accountId) { it.getLong(1) } ?: 0

    private fun Connection.row(id: String): Row = queryOne(
        "select id, owner_account, size, part_bytes, complete, expires_at from attachments where id = ? and expires_at > ?",
        id, clock.millis(),
    ) { Row(it.getString(1), it.getString(2), it.getLong(3), it.getInt(4), it.getBoolean(5), it.getLong(6)) }
        ?: notFound("attachment_unknown")

    private fun Connection.ownedRow(principal: Principal, id: String): Row =
        row(id).also { if (it.owner != principal.accountId) notFound("attachment_unknown") }

    private fun Connection.state(row: Row) = UploadState(
        row.id, row.size, row.partBytes,
        query("select part_number from attachment_parts where attachment_id = ? order by part_number", row.id) { it.getInt(1) },
        row.complete, row.expiresAt,
    )

    suspend fun status(principal: Principal, id: String): UploadState = db.tx { state(ownedRow(principal, id)) }

    /** Largest body a part request may carry. */
    val maxPartBytes: Int get() = config.partBytes

    suspend fun putPart(principal: Principal, id: String, part: Int, bytes: ByteArray, declaredSha256: ByteArray) {
        val row = db.tx { ownedRow(principal, id) }
        if (row.complete) conflict("already_complete")
        if (part < 0 || part >= row.partCount) badRequest("invalid_part")
        if (bytes.size != row.partSize(part)) badRequest("invalid_part_size")
        val actual = Bytes.sha256(bytes)
        if (!actual.contentEquals(declaredSha256)) badRequest("part_corrupted")
        withContext(Dispatchers.IO) { blobs.put(id, part, bytes) }
        db.tx {
            execute(
                "insert into attachment_parts (attachment_id, part_number, size, sha256) values (?, ?, ?, ?) " +
                    "on conflict (attachment_id, part_number) do update set sha256 = excluded.sha256",
                id, part, bytes.size, actual,
            )
        }
    }

    suspend fun complete(principal: Principal, id: String): UploadState = db.tx {
        val row = ownedRow(principal, id)
        val received = queryOne(
            "select count(*), coalesce(sum(size), 0) from attachment_parts where attachment_id = ?", id,
        ) { it.getInt(1) to it.getLong(2) }!!
        if (received.first != row.partCount || received.second != row.size) conflict("parts_missing")
        execute("update attachments set complete = true where id = ?", id)
        state(row(id))
    }

    /** Size of a finished object, for building response headers. */
    suspend fun size(id: String): Long = db.tx {
        val row = row(id)
        if (!row.complete) notFound("attachment_unknown")
        row.size
    }

    suspend fun write(id: String, span: ByteSpan, output: OutputStream) {
        val row = db.tx { row(id) }
        withContext(Dispatchers.IO) {
            var position = span.start
            while (position <= span.endInclusive) {
                val part = (position / row.partBytes).toInt()
                val offset = position - part.toLong() * row.partBytes
                val length = minOf(row.partSize(part) - offset, span.endInclusive - position + 1)
                blobs.copy(id, part, offset, length, output)
                position += length
            }
        }
    }

    suspend fun delete(principal: Principal, id: String) {
        db.tx {
            ownedRow(principal, id)
            execute("delete from attachments where id = ?", id)
        }
        withContext(Dispatchers.IO) { blobs.delete(id) }
    }

    /** Removes expired uploads, and stored objects whose row disappeared with a deleted account. */
    suspend fun purgeExpired() {
        val stored = withContext(Dispatchers.IO) { blobs.list() }
        val live = db.tx {
            execute("delete from attachments where expires_at <= ?", clock.millis())
            query("select id from attachments") { it.getString(1) }.toSet()
        }
        withContext(Dispatchers.IO) { stored.filterNot { it in live }.forEach(blobs::delete) }
    }
}
