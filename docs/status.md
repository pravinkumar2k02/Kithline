# Status: 0.1.0 pre-release (2 December 2026)

This is an early build of part of a larger plan. It has had **no independent security review**.

## What was verified

**Automated** (`./gradlew test`, 72 tests): wire format; phone numbers and ids; the libsignal
session layer including replay, corruption, downgrade and key change; file and call key handling;
the server against a real PostgreSQL; and two complete clients against the real server for offline
delivery, tampering, resumable and corrupted transfers, call signalling and recording consent.

**On two Android 16 emulators** (x86_64, calls through the development TURN relay):

| Checked | Build |
|---|---|
| Registration over pinned TLS, finding someone by phone number (shown as unverified) | release |
| A message sent while the other app was force-stopped arrives and is marked delivered | release |
| Audio call connects through the relay | release |
| Recording waits for consent, shows on both screens, stops when consent is withdrawn, is noted in the chat, is saved, and decodes on playback | release |
| Read receipts, matching safety numbers, sending a photo, sending and playing a voice note | debug |
| Video call through the relay, same security code on both screens | debug |

## What was not verified

* No physical phone. Nothing on Android 8 to 15, tablets, foldables, right-to-left layouts.
* Sound and picture quality, including whether the recording and spoken announcement are audible:
  the emulators ran without audio.
* Scanning QR codes with a camera.
* Bluetooth and wired headsets, screen sharing, picture-in-picture, switching networks mid-call.
* Ringing and message arrival while the app is closed or in the background.
* App lock, screenshot blocking, notification settings, pausing transfers from the screen, very large
  files.
* coturn, Docker Compose, Redis rate limiting, Prometheus and Grafana, the server on Linux or macOS.
* The CI pipeline. It is written (`ci/github-actions.yml`: tests, Android build and lint, secret and
  dependency scanning) but is not switched on and has never run.

## Phases

| Phase | State |
|---|---|
| 1. Architecture, threat model, skeletons, device identity, two-device setup | Done, except passkeys |
| 2. Prekeys, hybrid sessions, encrypted text, local encryption, receipts, key verification | Done |
| 3. Encrypted media, thumbnails, resumable transfers, voice notes, local search | Done |
| 4. One-to-one calls, TURN, call notifications, adaptive quality, security binding | Done; coturn configuration provided but not run |
| 5. Groups, membership key rotation, group calls through an SFU | **Not built** (sender-key functions exist and are tested in `core-crypto` only) |
| 6. Consent recording, encrypted storage, retention, deletion | Done for one-to-one calls, **audio only** |
| 7. Linked devices, backup, status updates, privacy and abuse controls | Partly: privacy, blocking, reporting, revocation. **No** linking, backup or status |
| 8. Performance, accessibility, security testing, audit preparation, staged rollout | **Not done**, apart from basic labels and the written test plan |

## First-release acceptance criteria

| # | Criterion | State |
|---|---|---|
| 1 | Passkey-protected accounts | **Not met as written.** Accounts use a non-exportable Android Keystore key, with an optional screen lock. WebAuthn passkeys need a public domain. |
| 2 | Device-generated cryptographic identity | Met |
| 3 | Discovery by id, QR code or phone number | Met for id and number; camera scanning untested |
| 4 | Server cannot read messages | Met; tests inspect what the server stores |
| 5 | Encrypted text to an offline device | Met |
| 6 | Key changes shown clearly | Met in the engine and tests; the on-screen warning was not exercised on a device |
| 7 | Verification by QR code or safety number | Safety numbers checked on devices; QR scanning untested |
| 8 | Encrypted files pause and resume | Met in tests |
| 9 | Audio and video calls through TURN | Met on emulators with the development relay; coturn untested |
| 10 | No recording without consent | Met |
| 11 | Sign-out or revocation removes authorisation | Met in tests |
| 12 | Replay, corruption and downgrade rejected | Met in tests |
| 13 | No secrets in logs, source, push payloads or server plaintext | By design and tests; not independently audited. There is no push service. |

## Also not built

SMS or voice verification, Firebase push, S3 or MinIO storage, Android Telecom integration, polls,
mentions, link previews, sharing contacts or location, chat wallpapers, sealed sender, channels and
communities, PSTN calling.

## Known limitations

* Calls ring reliably only while the app is open, or with **Stay connected in the background** on.
  Without it Kithline checks for messages about every 15 minutes.
* libsignal 0.86.5 is the newest release on Maven Central; newer ones are published only on
  Signal's own repository and should be adopted.
* The server package is large because it carries PostgreSQL for use without Docker.
* Losing the phone loses the account. There is no backup.
