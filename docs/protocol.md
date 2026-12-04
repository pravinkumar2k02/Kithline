# Wire protocol (version 1)

DTOs are in the `protocol` and `core-model` modules.

## Without a server: public relays

Relays speak Nostr (NIP-01) over `wss`. Each account has:

* a **signing key** (secp256k1, BIP-340). The account id is derived from its public key:
  the first 16 bytes of SHA-256("kithline/account/v1" ‖ key), encoded as the id.
* a **box key** (libsignal elliptic-curve key pair) used only to seal envelopes.

### Contact code

`kithline://add?id=<account id>&k=<SHA-256 of an identity key>&p=<signing public key>&n=<name>`

The id must be the one derived from `p`, otherwise the code is refused. `k` verifies the identity key
when scanned in person. `n` is only a label.

### Published keys

A replaceable event of kind 30078 with `d` = `kithline/bundle/v1`, signed by the account:
registration id, identity key, box key, signed prekey, signed Kyber prekey, time, and a `revoked`
flag. Republished when keys rotate, when the relay list changes and at least every 12 hours.

### Messages

For each recipient device:

1. The libsignal ciphertext and routing fields (`from`, `box`, `to`, `type`, `suite`, `id`, `at`)
   are signed by the sender's account key over a length-prefixed, domain-separated string.
2. The result is padded to 1 KiB blocks and sealed to the recipient's box key (libsignal HPKE, with
   the recipient key as context).
3. It is posted as kind 4944 (stored) or 24944 (momentary), signed by a **new key used once**, with
   tags `p` = recipient key and, if limited, `expiration`.

The recipient accepts an event only with a valid event signature, a box it can open, a valid inner
signature from the claimed sender, and an unseen event id. The inner payload is then checked as
below. Stored events are put in sending order before processing. There is no acknowledgement to the
relay; what was processed is remembered on the phone.

### Files

**Up to 2 MB** of ciphertext is left on the relays in pieces of 48 KiB, each an event of kind 4946
signed by a key used once, filed under `d` = SHA-256("kithline/chunk/v1/<attachment id>/<n>") with
an expiry of 14 days. Only someone who has the message knows the attachment id. The recipient
assembles the pieces and accepts them only if the ciphertext hash matches.

**Larger files, or pieces that cannot be had**, go from phone to phone. The recipient sends an
encrypted `want` (attachment id, offset); the sender answers with a WebRTC offer for a data channel;
answer and candidates follow, all as encrypted messages. Only files in a conversation the requester
belongs to are served. The connection uses address discovery (STUN) only, unless the user lets
large files use their call relay (off by default). With **Always relay calls** on, a file goes only
through that relay, and without the permission not at all. The recipient verifies the ciphertext
hash and resumes from where it stopped.

## Groups

`GroupUpdate { groupId, name, members[{accountId, admin, relayKey, name, since}], revision }` is sent
pairwise to each member. Rules each device applies:

* A new group is accepted only from a member listed as admin, with the receiver listed.
* Changes are accepted only from someone who is admin in the list **already held**, with a higher
  revision (or the same revision and a lower author id).
* `since` records when a member was added, so that a list written without knowing that someone had
  left does not bring them back, while a new invitation does.
* `GroupLeave` removes its sender. If no admin remains, every device promotes the member with the
  lowest id.

Group messages are ordinary payloads with `group` set, sent once to each member. A message from
someone not yet known as a member is kept for up to 7 days until the membership arrives. Delivery
and read marks are shown once every member has reported them. Limit: 32 members.

## Calls

One-to-one: encrypted `offer`, `ringing`, `answer`, `candidates`, `renegotiate`, `hangup`,
`mediaState` and recording consent messages (see `crypto-design.md`).

Group calls (`GroupCall { callId, signal }` with `group` set): `start`, `join`, `present` (told to a
newcomer), `leave`, `link` (one-to-one signalling for one pair), and recording request, reply, state
and revoke. Of two members, the one with the lower account id offers the pair's connection. Someone
removed from the group, or who leaves it, is cut off its call by every device that learns of it.
Limits: 8 in audio, 4 in video.

## Encrypted payload

`Plaintext { v, id, from, fromDevice, to, sentAt, profileName?, expiresIn?, group?, content }` where
`content` is one of text, file, reaction, edit, delete, receipt, typing, timer, call signal, file
link, hello, group update, group leave, group call, or own-device sync (for a later feature).

## With a server

All requests are HTTPS, JSON bodies unless noted.

### Authentication

1. `POST /v1/challenge` returns a single-use nonce valid for five minutes.
2. `POST /v1/register` or `/v1/login` carries an ECDSA (P-256, SHA-256) signature over a
   length-prefixed, domain-separated byte string that includes the nonce. Registration also binds
   the device key to the identity key.
3. The reply holds an opaque 24-hour token. The server stores only its hash. Removing a device
   deletes its tokens, keys and queue at once and closes its socket with code 4401.

### Endpoints

| Method and path | Purpose |
|---|---|
| `GET /health`, `GET /v1/info` | Liveness; server limits |
| `GET /v1/devices`, `DELETE /v1/devices/{id}` | List and revoke devices (revoking your own signs out) |
| `DELETE /v1/account`, `GET /v1/account/export` | Delete account; export server-side data |
| `GET`/`PUT /v1/account/privacy` | Online and last-seen sharing |
| `GET`/`PUT /v1/account/phone`, `POST /v1/directory/lookup` | Phone alias and rate-limited lookup |
| `GET /v1/accounts/{id}`, `/presence`, `/prekeys` | Public keys; presence; prekey bundles (consumes one-time keys) |
| `PUT /v1/keys`, `GET /v1/keys/count`, `POST /v1/keys/identity` | Prekey stock; rotation; identity reset |
| `POST /v1/accounts/{id}/messages` | Send one ciphertext per destination device |
| `GET /v1/messages`, `POST /v1/messages/ack` | Pull and acknowledge |
| `GET /v1/ws` (WebSocket) | Push delivery and acknowledgement |
| `GET /v1/blocks`, `PUT`/`DELETE /v1/blocks/{id}`, `POST /v1/reports` | Safety |
| `GET /v1/calls/ice` | STUN/TURN servers with short-lived credentials |
| `POST /v1/attachments`, `PUT .../parts/{n}`, `GET .../status`, `POST .../complete`, `GET`/`DELETE .../{id}` | Resumable ciphertext upload; ranged download |
| `POST /admin/verify-number/{id}` | Operator attestation (admin token) |

### Sending

The request names every device of the destination with its registration id. If the list is wrong the
server answers `409` with `missing`, `extra` and `stale` devices; the client fetches bundles for
those and retries. `clientMessageId` makes retries idempotent for seven days. A sender who is
blocked receives the normal success answer and nothing is stored. Undelivered envelopes expire after
at most 30 days (call signalling after 60 seconds).

### Server address

`kithline://server?u=<https url>&fp=<sha-256 of the certificate>`, shown by the server as text and
QR code.
