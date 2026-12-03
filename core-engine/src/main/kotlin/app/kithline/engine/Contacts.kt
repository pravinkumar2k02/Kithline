package app.kithline.engine

import app.kithline.common.Bytes
import app.kithline.common.PhoneNumbers
import app.kithline.common.fromBase64
import app.kithline.common.toHex
import app.kithline.crypto.PeerAddress
import app.kithline.crypto.SafetyNumber
import app.kithline.model.Contact
import app.kithline.model.ContactCode
import app.kithline.model.ContactTrust
import app.kithline.model.Conversation
import app.kithline.protocol.AccountView
import app.kithline.protocol.ReportRequest

class NumberSearch(
    val e164: String,
    val matches: List<AccountView>,
    /** A saved contact who had this number, when it now leads somewhere else (recycled number or impostor). */
    val previousOwner: Contact?,
)

class AddedContact(
    val contact: Contact,
    val conversation: Conversation,
    /** Null when the code carried no fingerprint. False is a security warning. */
    val codeMatched: Boolean?,
)

class DeviceSafetyNumber(val deviceId: Int, val safetyNumber: SafetyNumber)

class Contacts(private val ctx: EngineContext, private val delivery: Delivery) {

    /** Fetches an account and saves it as an unverified contact with a conversation. */
    suspend fun add(accountId: String, localName: String? = null, phoneE164: String? = null): AddedContact {
        require(accountId != ctx.account().accountId) { "that is your own account" }
        val view = ctx.api.account(accountId)
        return ctx.atomic {
            record(view)
            val existing = ctx.contactOrNew(accountId)
            val contact = existing.copy(
                localName = localName?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: existing.localName,
                phoneE164 = phoneE164 ?: existing.phoneE164,
                numberVerified = view.numberVerified,
            )
            ctx.chats.saveContact(contact)
            AddedContact(contact, ctx.conversationFor(accountId), null)
        }
    }

    /** Compares what the directory reports with what this device has seen before. */
    private fun record(view: AccountView) {
        val known = ctx.crypto.knownDevices(view.accountId)
        var changed = false
        view.devices.forEach {
            changed = ctx.crypto.recordIdentity(PeerAddress(view.accountId, it.deviceId), it.identityKey.fromBase64()) || changed
        }
        val current = view.devices.map { it.deviceId }
        known.filterNot { it in current }.forEach { ctx.crypto.forgetDevice(PeerAddress(view.accountId, it)) }
        if (changed) {
            ctx.flagKeyChange(view.accountId)
        } else if (known.isNotEmpty() && current.any { it !in known }) {
            ctx.flagNewDevice(view.accountId)
        }
    }

    suspend fun refresh(accountId: String) {
        val view = ctx.api.account(accountId)
        ctx.atomic {
            record(view)
            val contact = ctx.contactOrNew(accountId)
            ctx.chats.saveContact(contact.copy(numberVerified = view.numberVerified))
        }
    }

    /** Looks up one number. Nothing from the device's address book is ever sent. */
    suspend fun findByNumber(input: String, defaultRegion: String? = null): NumberSearch? {
        val e164 = PhoneNumbers.toE164(input, defaultRegion) ?: return null
        val matches = ctx.api.lookup(e164).matches
        val previous = ctx.chats.contacts().firstOrNull { it.phoneE164 == e164 }
            ?.takeIf { saved -> matches.none { it.accountId == saved.accountId } }
        return NumberSearch(e164, matches, previous)
    }

    fun myCode(): ContactCode = ctx.account().let {
        ContactCode(it.accountId, Bytes.sha256(ctx.crypto.identityKey()).toHex(), ctx.api.ownRelayKey(), it.displayName)
    }

    /** Adding from a code scanned off the other person's screen verifies their key. */
    suspend fun addFromCode(code: ContactCode, scannedInPerson: Boolean): AddedContact {
        // Without a server, the code itself says where the account can be reached.
        if (ctx.api.serverless) code.relayKey?.let { ctx.api.remember(code.accountId, it) }
        var added = add(code.accountId)
        val claimed = code.name
        if (claimed != null && added.contact.profileName == null) {
            val named = ctx.atomic { ctx.contactOrNew(code.accountId).copy(profileName = claimed).also(ctx.chats::saveContact) }
            added = AddedContact(named, added.conversation, added.codeMatched)
        }
        val fingerprint = code.identitySha256 ?: return added
        val matched = ctx.crypto.knownDevices(code.accountId).any { device ->
            ctx.crypto.peerIdentity(PeerAddress(code.accountId, device))?.let { Bytes.sha256(it).toHex() } == fingerprint
        }
        val contact = ctx.atomic {
            var contact = ctx.contactOrNew(code.accountId)
            if (!matched) {
                ctx.flagKeyChange(code.accountId)
                contact = ctx.contactOrNew(code.accountId)
            } else if (scannedInPerson && ctx.crypto.knownDevices(code.accountId).size == 1 && !contact.keyChangePending) {
                contact = contact.copy(trust = ContactTrust.VERIFIED)
                ctx.chats.saveContact(contact)
            }
            contact
        }
        return AddedContact(contact, added.conversation, matched)
    }

    fun safetyNumbers(accountId: String): List<DeviceSafetyNumber> = ctx.crypto.knownDevices(accountId).mapNotNull { device ->
        ctx.crypto.safetyNumber(ctx.account().accountId, PeerAddress(accountId, device))?.let { DeviceSafetyNumber(device, it) }
    }

    fun matchesScanned(accountId: String, scanned: ByteArray): Boolean = ctx.crypto.knownDevices(accountId).any {
        ctx.crypto.matchesScannedSafetyNumber(ctx.account().accountId, PeerAddress(accountId, it), scanned)
    }

    fun setVerified(accountId: String, verified: Boolean) = ctx.atomic {
        val contact = ctx.contactOrNew(accountId)
        if (contact.keyChangePending) return@atomic
        ctx.chats.saveContact(contact.copy(trust = if (verified) ContactTrust.VERIFIED else ContactTrust.UNVERIFIED))
    }

    fun acceptKeyChange(accountId: String) {
        ctx.atomic {
            ctx.crypto.acceptIdentityChange(accountId)
            ctx.chats.saveContact(ctx.contactOrNew(accountId).copy(keyChangePending = false, trust = ContactTrust.UNVERIFIED))
        }
        delivery.release(accountId)
    }

    fun rename(accountId: String, name: String) = ctx.atomic {
        ctx.chats.saveContact(ctx.contactOrNew(accountId).copy(localName = name.trim().take(64).ifEmpty { null }))
    }

    suspend fun setBlocked(accountId: String, blocked: Boolean) {
        if (blocked) ctx.api.block(accountId) else ctx.api.unblock(accountId)
        ctx.atomic { ctx.chats.saveContact(ctx.contactOrNew(accountId).copy(blocked = blocked)) }
    }

    suspend fun report(accountId: String, reason: String, note: String?) = ctx.api.report(ReportRequest(accountId, reason, note))
}
