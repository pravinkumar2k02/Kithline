# Architecture

## Starting point

The workspace held three unrelated applications (a local media streamer, a torrent client and a
Telegram-backed gallery) and no messaging code, backend or shared library. Kithline was therefore
started as a new project in its own directory and repository; none of those projects was changed.

## Shape

```mermaid
flowchart LR
  subgraph Phone["Android app"]
    UI["feature-* (Compose, ViewModels)"]
    ENG["core-engine (messaging, transfers, calls)"]
    CRY["core-crypto (libsignal, Tink)"]
    DB["core-database (Room + SQLCipher, Keystore)"]
    NET["core-network (OkHttp, pinned TLS)"]
    RTC["WebRTC + frame encryption"]
    UI --> ENG --> CRY --> DB
    ENG --> NET
    ENG --> DB
    UI --> RTC
  end
  NET -- "HTTPS + WebSocket (ciphertext)" --> SRV["server (Ktor modular monolith)"]
  SRV --> PG[("PostgreSQL")]
  SRV --> BLOB[("Encrypted file parts on disk")]
  SRV -. optional .-> REDIS[("Redis rate limits")]
  RTC <-- "DTLS-SRTP + E2EE frames, directly or relayed" --> TURN["coturn"]
```

* The **engine** is plain Kotlin/JVM. It holds every protocol rule and talks to the platform through
  small interfaces (`ChatStore`, `SecretStore`, `DeviceSigner`, `FileArea`, `CallPlatform`). Android
  provides one implementation; the tests provide another and run two complete clients against a real
  server and a real PostgreSQL.
* The **server** is a modular monolith: authentication, keys, directory, messaging, attachments,
  TURN credentials and safety are separate classes with their own routes and could be split later.
* **Replaceable parts:** blob storage (`BlobStore`), rate limiting (`RateLimiter`), call media
  (`CallPlatform`), secret and chat persistence. The wire protocol is versioned in `protocol`.

## Modules

| Module | Kind | Contents |
|---|---|---|
| `protocol` | JVM | Wire DTOs, versions, limits, signing payloads, server address format |
| `core-common` | JVM | Encoding, account ids, E.164 normalisation (libphonenumber) |
| `core-model` | JVM | Domain model and the end-to-end encrypted payload format |
| `core-crypto` | JVM | libsignal stores and sessions, file encryption, call key derivation |
| `core-network` | JVM | REST and WebSocket client, certificate pinning |
| `core-engine` | JVM | Messaging, delivery, inbox, contacts, transfers, call and consent state machine |
| `core-testing` | JVM | In-memory stores and fake call media |
| `core-database` | Android | Room on SQLCipher, Keystore keys, preferences, recordings |
| `core-designsystem` | Android | Theme, shared components, QR, permission helper |
| `feature-onboarding` | Android | Server setup, registration, optional number |
| `feature-contacts` | Android | Lookup, QR codes, safety numbers, block and report |
| `feature-chat` | Android | Conversations, chat, attachments, voice notes, media viewer, search |
| `feature-calls` | Android | WebRTC, call screen and notifications, recording, call history |
| `feature-settings` | Android | Privacy, security, devices, data, account |
| `app` | Android | Wiring, navigation, app lock, background work, notifications |
| `server` | JVM | Ktor server, Flyway migrations |

There is no `feature-auth`, `feature-groups`, `feature-status`, `feature-media` or `feature-backup`
module: authentication lives in onboarding, media in chat, and the other features are not built.

## Infrastructure

| Need | Laptop (no Docker) | Docker Compose |
|---|---|---|
| Database | PostgreSQL bundled with the server | `postgres` service |
| Files | Server data directory | `server-data` volume |
| Rate limits | In memory | `redis` |
| STUN/TURN | `scripts/dev-turn` (testing only) | `coturn` |
| Metrics | `/metrics` with a token | Prometheus and Grafana (profile) |
| Push | None: a WebSocket, an optional foreground service, and a 15-minute job | same |

## Security decisions

1. **libsignal, not a home-made protocol.** It is AGPL-3.0, so Kithline is too.
2. **Server pinned by certificate fingerprint.** Self-hosting needs no domain or certificate
   authority, and a changed certificate fails closed.
3. **Account credential = non-exportable Keystore P-256 key**, signing single-use challenges. No
   passwords. WebAuthn passkeys are not implemented (see below).
4. **Phone numbers are aliases.** Only a keyed hash is stored; every number is "unverified" unless
   the operator attests it; a verified claim hides and removes unverified ones.
5. **Receipts, typing, call signalling, reactions, edits and deletes are ordinary encrypted
   messages**, so the server learns none of them as such.
6. **Attachments stay ciphertext on both devices** and are decrypted to a temporary file to view.
7. **Recording needs a grant object only the call state machine can create.**

## Decisions that fall short of the brief, and why

| Asked for | What exists | Reason |
|---|---|---|
| Passkeys (WebAuthn) | Keystore device key | Android requires a public HTTPS domain with Digital Asset Links for passkeys; a self-hosted LAN server has none. |
| SMS or voice verification | Operator attestation only | Needs a paid verification provider and its credentials. |
| Firebase Cloud Messaging | WebSocket, foreground service, periodic job | Needs the operator's own Firebase project; nothing fake was put in its place. |
| ML-KEM everywhere | PQXDH uses CRYSTALS-Kyber-1024; the ratchet uses ML-KEM-768 | This is what the audited library implements. See `crypto-design.md`. |
| MinIO / S3 | File system `BlobStore` | The interface exists; the S3 implementation does not. |
| Android Telecom integration | Call-style notifications and a foreground service | Not built. |
| AGP 9 / newest libraries | AGP 8.13.2, Kotlin 2.3.21, compileSdk 36, libsignal 0.86.5 | A set verified on the build machine. 0.86.5 is the newest libsignal on Maven Central; later releases are only on Signal's repository, which the build machine could not reach. |

## Unresolved risks

* No independent review or audit of the protocol use, the engine or the server.
* The libsignal and WebRTC versions must be kept current; neither is updated automatically.
* A malicious server can withhold, delay or reorder messages and see who talks to whom and when.
* Trust on first use: until two people verify each other, a malicious server could substitute keys
  on first contact.
* Consent for recording is enforced by honest clients. A modified client, or a second device held
  to the speaker, can record regardless.
* The database key is protected by the Keystore but not bound to user authentication, so that
  messages can arrive while the phone is locked. App lock gates the interface only.
