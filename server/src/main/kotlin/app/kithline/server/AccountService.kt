package app.kithline.server

import app.kithline.common.AccountIds
import app.kithline.common.Bytes
import app.kithline.common.toBase64Url
import app.kithline.protocol.AccountExport
import app.kithline.protocol.BlockListResponse
import app.kithline.protocol.DeviceInfo
import app.kithline.protocol.DeviceListResponse
import app.kithline.protocol.PresenceResponse
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.ReportRequest
import java.sql.Connection
import java.time.Clock

private val REPORT_REASONS = setOf("spam", "abuse", "impersonation", "illegal", "other")

/** Devices, sessions, privacy settings, blocking, reporting, export and deletion. */
class AccountService(
    private val db: Database,
    private val directory: DirectoryService,
    private val hub: ConnectionHub,
    private val limiter: RateLimiter,
    private val clock: Clock,
) {
    /** Run after any change to an account's devices or after it is deleted. */
    private val deviceListeners = mutableListOf<Connection.(String) -> Unit>()

    suspend fun devices(principal: Principal): DeviceListResponse = db.tx { DeviceListResponse(deviceInfo(this, principal)) }

    private fun deviceInfo(connection: Connection, principal: Principal) = connection.query(
        "select device_id, name, platform, created_at, last_seen_at from devices where account_id = ? order by device_id",
        principal.accountId,
    ) {
        DeviceInfo(it.getInt(1), it.getString(2), it.getString(3), it.getLong(4), it.getLong(5), it.getInt(1) == principal.deviceId)
    }

    /**
     * Removes a device and everything that authorises it: sessions, prekeys and queued messages.
     * An account whose last device is removed can never be reached again, so it is deleted.
     */
    suspend fun removeDevice(accountId: String, deviceId: Int) {
        db.tx {
            val removed = execute("delete from devices where account_id = ? and device_id = ?", accountId, deviceId)
            if (removed == 0) notFound("device_unknown")
            val remaining = queryOne("select count(*) from devices where account_id = ?", accountId) { it.getInt(1) }
            if (remaining == 0) deleteAccount(this, accountId)
            deviceListeners.forEach { it(this, accountId) }
        }
        hub.disconnect(Principal(accountId, deviceId), "revoked")
    }

    suspend fun delete(principal: Principal) {
        val devices = db.tx {
            val ids = query("select device_id from devices where account_id = ?", principal.accountId) { it.getInt(1) }
            deleteAccount(this, principal.accountId)
            deviceListeners.forEach { it(this, principal.accountId) }
            ids
        }
        devices.forEach { hub.disconnect(Principal(principal.accountId, it), "revoked") }
    }

    private fun deleteAccount(connection: Connection, accountId: String) {
        connection.execute("delete from envelopes where sender_account = ?", accountId)
        connection.execute("delete from blocks where blocked_id = ?", accountId)
        connection.execute("delete from accounts where id = ?", accountId)
    }

    suspend fun privacy(accountId: String): PrivacySettings = db.tx { privacy(this, accountId) }

    private fun privacy(connection: Connection, accountId: String) = connection.queryOne(
        "select show_online, show_last_seen, allow_group_add from accounts where id = ?", accountId,
    ) { PrivacySettings(it.getBoolean(1), it.getBoolean(2), it.getBoolean(3)) } ?: notFound("account_unknown")

    suspend fun setPrivacy(principal: Principal, settings: PrivacySettings) {
        db.tx {
            execute(
                "update accounts set show_online = ?, show_last_seen = ?, allow_group_add = ? where id = ?",
                settings.showOnline, settings.showLastSeen, settings.allowGroupAdd, principal.accountId,
            )
        }
    }

    /** Presence is reciprocal: you only see it if you also share it. */
    suspend fun presence(principal: Principal, target: String): PresenceResponse {
        limiter.require("presence:${principal.accountId}", 600, 600)
        return db.tx {
            requireReachable(principal.accountId, target)
            val mine = privacy(this, principal.accountId)
            val theirs = privacy(this, target)
            val blockedByMe = isBlocked(owner = principal.accountId, other = target)
            val online = if (mine.showOnline && theirs.showOnline && !blockedByMe) hub.isOnline(target) else null
            val lastSeen = if (mine.showLastSeen && theirs.showLastSeen && !blockedByMe) {
                queryOne("select max(last_seen_at) from devices where account_id = ?", target) { it.getLong(1) }
            } else {
                null
            }
            PresenceResponse(online, lastSeen)
        }
    }

    suspend fun blocks(accountId: String): BlockListResponse = db.tx { BlockListResponse(blocked(this, accountId)) }

    private fun blocked(connection: Connection, accountId: String) =
        connection.query("select blocked_id from blocks where account_id = ? order by created_at", accountId) { it.getString(1) }

    suspend fun block(principal: Principal, target: String) {
        if (!AccountIds.isValid(target) || target == principal.accountId) badRequest("invalid_account")
        db.tx {
            execute(
                "insert into blocks (account_id, blocked_id, created_at) values (?, ?, ?) on conflict do nothing",
                principal.accountId, target, clock.millis(),
            )
            execute("delete from envelopes where recipient_account = ? and sender_account = ?", principal.accountId, target)
        }
    }

    suspend fun unblock(principal: Principal, target: String) {
        db.tx { execute("delete from blocks where account_id = ? and blocked_id = ?", principal.accountId, target) }
    }

    /** Reports carry no message content; the server has none to attach. */
    suspend fun report(principal: Principal, request: ReportRequest) {
        limiter.require("report:${principal.accountId}", 20, 86_400)
        if (!AccountIds.isValid(request.accountId)) badRequest("invalid_account")
        if (request.reason !in REPORT_REASONS) badRequest("invalid_reason")
        db.tx {
            execute(
                "insert into reports (id, reporter, reported, reason, note, created_at) values (?, ?, ?, ?, ?, ?)",
                Bytes.random(12).toBase64Url(), principal.accountId, request.accountId, request.reason,
                request.note?.take(500), clock.millis(),
            )
        }
    }

    suspend fun export(principal: Principal): AccountExport = db.tx {
        val id = principal.accountId
        AccountExport(
            accountId = id,
            createdAt = queryOne("select created_at from accounts where id = ?", id) { it.getLong(1) } ?: notFound(),
            phone = directory.status(this, id),
            privacy = privacy(this, id),
            devices = deviceInfo(this, principal),
            blocked = blocked(this, id),
            groups = emptyList(),
            pendingEnvelopes = queryOne("select count(*) from envelopes where recipient_account = ?", id) { it.getInt(1) } ?: 0,
            attachmentBytes = 0,
        )
    }
}
