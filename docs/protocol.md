# Wire protocol (version 1)

All requests are HTTPS, JSON bodies unless noted. DTOs are in the `protocol` module.

## Authentication

1. `POST /v1/challenge` returns a single-use nonce valid for five minutes.
2. `POST /v1/register` or `/v1/login` carries an ECDSA (P-256, SHA-256) signature over a
   length-prefixed, domain-separated byte string that includes the nonce. Registration also binds
   the device key to the identity key.
3. The reply holds an opaque 24-hour token. The server stores only its hash. Removing a device
   deletes its tokens, keys and queue at once and closes its socket with code 4401.

## Endpoints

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

## Sending

The request names every device of the destination with its registration id. If the list is wrong the
server answers `409` with `missing`, `extra` and `stale` devices; the client fetches bundles for
those and retries. `clientMessageId` makes retries idempotent for seven days. A sender who is
blocked receives the normal success answer and nothing is stored. Undelivered envelopes expire after
at most 30 days (call signalling after 60 seconds).

## Encrypted payload

`Plaintext { v, id, from, fromDevice, to, sentAt, profileName?, expiresIn?, content }` where
`content` is one of text, file, reaction, edit, delete, receipt, typing, timer, call signal,
own-device sync, sender key or group update. The last three are defined for later features.

## Server address

`kithline://server?u=<https url>&fp=<sha-256 of the certificate>`, shown by the server as text and
QR code.
