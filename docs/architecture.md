# Architecture

## Starting point

The workspace held three unrelated applications (a local media streamer, a torrent client and a
Telegram-backed gallery) and no messaging code, backend or shared library. Kithline was therefore
started as a new project in its own directory and repository; none of those projects was changed.

## Two ways to run it

**Without a server (the default from 0.2.0).** Two phones are enough. Free public relays that speak
the Nostr protocol carry encrypted messages, call setup and files up to 2 MB, and hold them while
the other phone is offline. Calls and larger files go straight from phone to phone. If a network
blocks direct calls, the user can set up a TURN relay, and may let large files use it too.

**With your own server.** The server of 0.1.0 still works and is still tested: it stores and
forwards ciphertext, keeps encrypted files, and adds phone-number lookup, online status, reports
and account export, which cannot exist without it.

The engine talks to either through one interface, `Backend`, implemented by `KithlineApi` (server)
and `RelayBackend` (relays).

## Shape without a server

```mermaid
flowchart LR
  subgraph A["Phone A"]
    UI["feature-* (Compose, ViewModels)"] --> ENG["core-engine"]
    ENG --> CRY["core-crypto (libsignal, Tink, secp256k1)"]
    ENG --> DB["core-database (Room + SQLCipher, Keystore)"]
  end
  subgraph R["Public relays (untrusted)"]
    N1["relay 1"]
    N2["relay 2 ..."]
  end
  B["Phone B"]
  ENG -- "sealed, signed events (wss)" --> R
  R -- "stored until fetched" --> B
  ENG <-- "WebRTC: calls and files, directly or through an optional TURN relay" --> B
```

## Shape with a server

```mermaid
flowchart LR
  NET["Android app"] -- "HTTPS + WebSocket (ciphertext)" --> SRV["server (Ktor modular monolith)"]
  SRV --> PG[("PostgreSQL")]
  SRV --> BLOB[("Encrypted file parts on disk")]
  SRV -. optional .-> REDIS[("Redis rate limits")]
  NET <-- "DTLS-SRTP + E2EE frames, directly or relayed" --> TURN["coturn"]
```

* The **engine** is plain Kotlin/JVM. It holds every protocol rule and talks to the platform through
  small interfaces (`ChatStore`, `SecretStore`, `DeviceSigner`, `FileArea`, `CallPlatform`,
  `PeerLinkFactory`, `Backend`). Android provides one implementation. The tests provide another and
  run several complete clients against the real server with a real PostgreSQL, or against an
  in-process test relay with no server.
* The **server** is a modular monolith: authentication, keys, directory, messaging, attachments,
  TURN credentials and safety are separate classes with their own routes and could be split later.

## Modules

| Module | Kind | Contents |
|---|---|---|
| `protocol` | JVM | Wire DTOs, versions, limits, signing payloads, server address format |
| `core-common` | JVM | Encoding, account ids, E.164 normalisation (libphonenumber) |
| `core-model` | JVM | Domain model and the end-to-end encrypted payload format |
| `core-crypto` | JVM | libsignal stores and sessions, file encryption, call keys, relay keys |
| `core-network` | JVM | `Backend`, REST and WebSocket client, relay (Nostr) client |
| `core-engine` | JVM | Messaging, groups, delivery, inbox, contacts, transfers, calls, group calls, consent |
| `core-testing` | JVM | In-memory stores, fake media and data links, a test relay |
| `core-database` | Android | Room on SQLCipher, Keystore keys, preferences, recordings |
| `core-designsystem` | Android | Theme, shared components, QR, permissions, relay settings |
| `feature-onboarding` | Android | Account creation, relay or server setup |
| `feature-contacts` | Android | Adding people, groups, QR codes, safety numbers |
| `feature-chat` | Android | Conversations, chat, attachments, voice notes, media viewer, search |
| `feature-calls` | Android | WebRTC (calls and direct files), call screens, recording, history |
| `feature-settings` | Android | Privacy, security, connection, data, account |
| `app` | Android | Wiring, navigation, app lock, background work, restart, notifications |
| `server` | JVM | Ktor server, Flyway migrations |

## Decisions about running without a server

1. **Existing public relays instead of a new peer-to-peer network.** Phones behind mobile carriers
   usually cannot accept incoming connections, and an offline phone cannot be reached at all.
   Something in between must hold the message. Nostr relays are many, free, need no account and are
   interchangeable; the app uses several at once and the user can change them.
2. **The account is a key.** The account id is derived from a secp256k1 signing key, so a contact
   code needs no directory, and nobody can publish keys under another's id.
3. **Messages are libsignal ciphertext inside a sealed, signed envelope**, posted under a key used
   once, so that a stored event names its recipient but neither sender nor content.
4. **Calls need only STUN where networks allow.** Public STUN servers tell each phone its own
   address. Otherwise the user adds a TURN relay. Each person has their own account: the app opens
   ExpressTURN's own sign-up page and copies the credentials shown afterwards. It does not create
   accounts for anyone, because the provider offers no way for an app to do so.
5. **Small files wait on the relays, large ones travel directly.** From 0.3.0 ciphertext up to
   2 MB is left on the relays in pieces, so photos and voice messages arrive on any network and
   while the other phone is away. Larger files use a WebRTC data channel, need both apps running,
   and stay off the call relay, keeping its free allowance for calls, unless the user switches that
   on (from 0.3.1). Leaving small files on public relays leans harder on them; they may limit or
   refuse it.
6. **Groups are pairwise.** Each group message is encrypted once per member over the one-to-one
   sessions. The brief suggested sender keys; their one advantage is that a server can copy a single
   ciphertext to everyone, and here there is no server to do that. Pairwise sessions keep forward
   and post-compromise security, need no key rotation when someone leaves, and have no ordering
   problem between key and message. The cost is one encryption per member, hence at most 32.
7. **Group calls are a mesh.** With no media server, every pair connects directly, so nothing in the
   middle can see or mix media. The cost is upload bandwidth: at most 8 in audio and 4 in video.

## Security decisions

1. **libsignal, not a home-made protocol.** It is AGPL-3.0, so Kithline is too.
2. **Relays and servers are not trusted.** Relay events are accepted only with a valid signature;
   a server is pinned by certificate fingerprint.
3. **Server account credential = non-exportable Keystore P-256 key**, signing single-use challenges.
4. **Receipts, typing, call signalling, group changes, reactions, edits and deletes are ordinary
   encrypted messages**, so nothing in between learns them as such.
5. **Attachments stay ciphertext on both devices** and are decrypted to a temporary file to view.
6. **Recording needs a grant object only the call state machines can create.**

## Decisions that fall short of the brief, and why

| Asked for | What exists | Reason |
|---|---|---|
| Sender-key group encryption | Pairwise fan-out | See decision 6 above |
| SFU for group calls | Mesh | An SFU is a server; the owner asked for none |
| Passkeys (WebAuthn) | Keystore device key | Passkeys need a public HTTPS domain |
| SMS or voice verification | None without a server; operator attestation with one | Needs a paid provider |
| Firebase Cloud Messaging | Open connection, optional foreground service, periodic job | Needs an operator's Firebase project |
| ML-KEM everywhere | PQXDH uses CRYSTALS-Kyber-1024; the ratchet uses ML-KEM-768 | What the audited library implements |
| MinIO / S3 | File system `BlobStore` | The interface exists; the implementation does not |
| Android Telecom integration | Call-style notifications and a foreground service | Not built |
| AGP 9 / newest libraries | AGP 8.13.2, Kotlin 2.3.21, compileSdk 36, libsignal 0.86.5 | A set verified on the build machine |

## Unresolved risks

* No independent review or audit of the protocol use, the engine, the relay layer or the server.
* The libsignal and WebRTC versions must be kept current; neither is updated automatically.
* Public relays can refuse, delay, drop or expire messages, and see IP addresses. Using several
  reduces the first problem, not the last.
* Without a server nobody hands out one-time prekeys: new sessions use the signed prekeys only.
* Trust on first use: a contact code received through a third party could be replaced on the way.
  Scanning in person, or comparing safety numbers, detects it.
* Consent for recording is enforced by honest clients. A modified client, or a second device held
  to the speaker, can record regardless.
* The database key is protected by the Keystore but not bound to user authentication, so that
  messages can arrive while the phone is locked. App lock gates the interface only.
