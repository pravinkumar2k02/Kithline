# Threat model

**Assets:** message and file contents, call media, recordings, identity and session keys, the social
graph, phone numbers, account control.

**Trusted:** the user's unlocked, uncompromised device; the Android Keystore; the cryptographic
libraries. **Not trusted:** public relays, any server and its database, file storage, TURN relays,
networks, other users.

## STRIDE summary

| Threat | Examples | Mitigations | Residual risk |
|---|---|---|---|
| Spoofing | Claiming someone's number; forged sender; fake server | Numbers are unverified aliases; sender bound inside ciphertext; pinned certificate; device-key challenge login | First-contact key substitution until verified |
| Tampering | Altered ciphertext, files or routing | AEAD everywhere; routing repeated inside payload; file hashes | Server can drop or delay |
| Repudiation | "I never recorded" | Recording notices stored in both chats and not deletable in the app | Not cryptographic proof to third parties |
| Information disclosure | Server breach; relay observation; push or log leaks | No plaintext, keys or names on the server; no push service; logs carry no bodies, headers or ids | Metadata (see inventory) |
| Denial of service | Flooding, prekey exhaustion, huge uploads | Per-account and per-address rate limits, bundle limits, queue and quota ceilings, size limits, signed last-resort key | A determined flood still needs network-level defence |
| Elevation of privilege | Using another account's device or upload | Tokens bound to a device; uploads writable only by owner; admin token separate | Server operator is all-powerful over availability and metadata |

## Specific scenarios

**Malicious relay (no server).** Cannot read, forge, alter or re-address messages: events need valid
signatures, the inner message is sealed to the recipient and signed by the sender's account key,
which the account id is derived from, and the payload repeats the routing. Replays are refused. It
can withhold, delay or drop messages (several relays are used), and see the metadata in the
inventory. It cannot substitute another account's published keys, which are signed by the account
key. Without a server there are no one-time prekeys, so a new session relies on the signed prekeys;
compromise of those before the first reply could expose a first message.

**Files on public relays.** Pieces are ciphertext under a random per-file key, accepted only if the
whole matches the hash in the message. A relay can withhold or damage them, in which case the file is
fetched from the sender's phone.

**Third-party sign-up page.** ExpressTURN's website runs inside the app in a restricted view: no
script bridge, no file access, other sites open in the browser. The app reads three fields of the
account page only when the user asks, accepts only ExpressTURN addresses from it, and then forgets
the sign-in.

**Contact code replaced on the way.** A link sent through a third party can be swapped for the
attacker's own. The app then shows a different account id; scanning in person or comparing safety
numbers detects it.

**Malicious group member.** Can read everything sent to the group and keep it. Cannot speak as
another member, since each message arrives on that member's own session. Cannot change the group
unless admin. A removed member receives nothing sent afterwards. An admin can add anyone, which
every member sees noted in the chat; there is no consent step before being added, and blocking
stops a person's messages and invitations.

**Group call.** No media server exists; every pair connects directly with its own key. A member
claiming to record without everyone's consent makes honest apps leave the call.

**Malicious server.** Cannot read content or forge messages in an established session. Can see
metadata, withhold traffic, and substitute keys when two people first meet; the substitution is
visible when they compare safety numbers, and any later substitution raises a key-change warning
and stops sending. Could add a bogus device to a contact: raises a new-device warning.

**Compromised database.** Yields public keys, queued ciphertext, metadata and keyed hashes of phone
numbers. With the separately stored pepper as well, numbers can be recovered by brute force, because
numbers have little entropy.

**Compromised file storage.** Ciphertext only; tampering is detected by hash and AEAD.

**Rogue TURN relay.** Sees addresses, timing and volume. Media is DTLS-SRTP plus frame encryption.
Credentials expire and carry no account id.

**Rogue SFU.** Not applicable: group calls are a mesh with no media server.

**Man in the middle on the network.** TLS with certificate pinning (or public CAs). A mismatch fails
closed.

**Stolen device.** Database key is in the Keystore; optional app lock and screen protection; revoke
the device from the server (with one device, delete the account). An attacker who can unlock the
phone can read messages.

**SIM swap and number recycling.** A number never grants access to an account. A new holder can only
create a new account with new keys; the app warns when a saved contact's number now leads elsewhere.

**Contact discovery enumeration.** Lookup needs an account, takes one number at a time, is rate
limited per account and address, and registration is limited per address. A patient attacker with
many addresses can still probe numbers; turning discovery off removes an account from results.

**Compromised linked device.** Linking is not implemented. Revocation and per-device keys are.

**Replay and downgrade.** Covered by ratchet counters, remembered handshakes and message ids, a
minimum suite and session version, a required post-quantum ratchet, and call offer checks.

**Backup compromise.** There are no backups. Android system backup and device transfer are disabled.

**Malicious file.** The server cannot scan ciphertext. Files are never opened automatically (except
decoding image previews and voice notes), names are sanitised, and saving a general file shows a
warning. Media decoder vulnerabilities in Android remain a risk.

**Malicious call peer.** Can record with external means despite consent. A client that claims to be
recording without consent causes an honest client to end the call.

**Stolen account credential.** The device key cannot be exported from the Keystore. A stolen bearer
token works until expiry or revocation and cannot decrypt anything.

**Denial of service against a user.** Blocking removes queued messages and silently drops new ones.
