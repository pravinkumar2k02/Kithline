# Cryptographic design

Kithline composes existing, reviewed constructions. It defines no new cipher, mode or ratchet. The
composition itself has **not** been independently reviewed.

## Libraries

| Use | Library |
|---|---|
| Sessions, ratchet, sealing (HPKE), safety numbers | Signal's libsignal 0.86.5 |
| Relay event and account signatures (BIP-340 Schnorr) | secp256k1-kmp 0.24.0 (libsecp256k1) |
| File and recording encryption, HKDF | Google Tink 1.24.0 |
| Local database | SQLCipher 4 (`sqlcipher-android`) |
| Media transport and frame encryption | WebRTC (`io.github.webrtc-sdk:android`) |
| Device credential and key wrapping | Android Keystore |

## Messages

* **Session setup: PQXDH.** X25519 identity, signed and one-time prekeys, plus a Kyber prekey
  (one-time, with a signed last-resort key). libsignal combines the classical and KEM secrets with
  HKDF-SHA-256 under its own domain string.
* **After setup: the Triple Ratchet.** The Double Ratchet (X25519) mixed with Signal's sparse
  post-quantum ratchet (SPQR).
* **Downgrade refusal.** The client rejects any message below libsignal message version 4 and any
  message without post-quantum ratchet data. The server and the client both reject a cipher suite
  below `Protocol.MIN_SUITE`.
* **Per device.** Each device has its own identity key and its own session with every peer device.
* **Binding.** The encrypted payload repeats sender, device, recipient and message id; a mismatch
  with what the server claims is rejected.
* **Replay.** libsignal rejects repeated ratchet messages; reused handshakes on the last-resort
  Kyber key are remembered and refused; the engine also remembers processed message ids.
* **Out of order and loss.** libsignal keeps skipped message keys within its limits.
* **Padding.** Plaintext is padded to 256-byte blocks.
* **Atomicity.** Ratchet state and the decrypted message are written in one database transaction.

## Exactly what is and is not post-quantum

| Property | Protected against a future quantum computer? |
|---|---|
| Confidentiality of the first message of a session | Yes, by PQXDH's **CRYSTALS-Kyber-1024**. This is the round-3 Kyber used by this libsignal release, **not** final FIPS 203 ML-KEM-1024. |
| Confidentiality of later messages, and post-compromise recovery | Yes, progressively, by SPQR using **ML-KEM-768 (FIPS 203)** together with X25519. |
| Authentication of identities, prekey signatures, safety numbers | **No.** Classical elliptic-curve signatures. ML-DSA is not used. An attacker with a quantum computer *at the time of the conversation* could impersonate. |
| Attachment contents | The per-file AES-256 key travels inside the session, so it inherits the rows above. |
| Call media frames | The call secrets travel inside the session, so they inherit the rows above. DTLS-SRTP underneath is classical. |
| Group messages and group calls | Sent over the pairwise sessions, so they inherit the rows above. |
| Relay sealing (HPKE, X25519) and relay signatures | **No.** They protect routing details and sender identity, not content. |
| TLS between app and server | No. It protects metadata and tokens, not message content. |
| Device login (ECDSA P-256) | No. |
| Data at rest (SQLCipher, Keystore AES) | Symmetric, 256-bit. |

## Identity and verification

* First key seen for a device is trusted (trust on first use) and shown as *not verified*.
* A different key later is accepted for receiving but flagged: verification is removed, a notice is
  placed in the conversation, and **nothing is sent** until the user accepts the change.
* A new device on a known contact also removes verification and raises a notice.
* Safety numbers are libsignal's numeric and scannable fingerprints, one per remote device.
* A contact QR code carries the account id and the SHA-256 of an identity key. Scanned from the
  other person's screen it verifies; received as a link it only helps to find them.

## Without a server

* The account id is derived from a secp256k1 key; contacts accept a published key bundle only if it
  is signed by that key.
* Each message is signed by the sender's account key, padded to 1 KiB, sealed to the recipient's box
  key and posted under a one-time key (see `protocol.md`). Content protection is the libsignal
  session inside; the outer layer hides and authenticates routing.
* No one-time prekeys exist without a server. Sessions start from the signed elliptic-curve prekey
  and the signed last-resort Kyber prekey, which are rotated weekly.
* A key reset is announced to contacts in a new session, so that they see the change warning.

## Groups

Group messages are encrypted once per member over the pairwise sessions; there are no sender keys in
use. `core-crypto` still contains and tests sender-key functions for a possible server fan-out.

## Files

Tink `AesGcmHkdfStreaming`: 32-byte random key per file, HKDF-SHA-256, 1 MiB ciphertext segments.
A random salt and nonce prefix per stream, plus a segment counter and last-segment flag, make nonce
reuse and truncation, reordering or splicing fail. The ciphertext is produced once; a resumed upload
sends the same bytes, so nothing is ever re-encrypted under a reused nonce. The pointer sent in the
encrypted message holds the key, sizes, and SHA-256 of both ciphertext and plaintext.

## Calls

* Offer, answer, candidates and renegotiation are encrypted messages, so DTLS fingerprints are
  authenticated by the messaging identities and invisible to the server.
* Frame key = HKDF-SHA-256(offer secret ‖ answer secret, salt = call id,
  info = "kithline/call-media/v1" ‖ both identity keys). Both secrets are 32 random bytes.
* Frames are encrypted with WebRTC's `FrameCryptor` (AES-GCM) before DTLS-SRTP.
* A six-digit code derived from the frame key and both DTLS fingerprints is shown on both screens.
* Offers are refused if repeated, older than 90 seconds, below the minimum call version, without a
  media secret or without a DTLS fingerprint. A renegotiation that changes the fingerprint ends the
  call.

## Local storage

* Everything (protocol state, messages, contacts, recording keys) is in a SQLCipher database whose
  random 256-bit key is wrapped by a non-exportable Keystore AES-GCM key.
* Erasing keys is the deletion mechanism. Flash storage may retain ciphertext.

## Tests

`core-crypto` tests cover session setup with the post-quantum ratchet present, loss and reordering,
replay (including a replayed last-resort handshake), bit flips, truncation and random input,
version downgrade, forged prekey signatures, key change blocking, substituted bundles, safety number
agreement, transaction rollback, sender keys, file tampering and truncation, a fixed file-format
vector, an RFC 5869 HKDF vector and call-key binding. There are no cross-implementation
interoperability vectors for sessions: libsignal's own test suite covers its protocol.
