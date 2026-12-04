# Status: 0.3.1 (4 December 2026)

This is an early build of part of a larger plan. It has had **no independent security review**.

## New in 0.3.1

* **Use the call relay for large files**: an optional switch, off by default, that lets files over
  2 MB go through the user's TURN relay when the phones cannot reach each other directly.

Checked on two Android 16 emulators, which cannot reach each other directly, with a shrunk build
and the development call relay: with the switch off a 3 MB file stayed at 0 bytes; with it on at
both ends it arrived byte for byte; a second file also arrived byte for byte with **Always relay
calls** on at the receiving end. **Not tried:** ExpressTURN or any other real provider.

## New in 0.3.0

* Photos straight from the camera; hold the round button to record a voice message, or tap.
* Photos, voice messages and files up to 2 MB travel through the relays, so they arrive on any
  network and while the other phone is away.
* The call relay is used for calls only, can be switched off without losing its details, and can be
  set up from ExpressTURN's own sign-up page inside the app.
* Fixed: turning the phone locked the app; the keyboard stayed after saving; a photo or file was
  lost if the app locked while the camera or picker was open.
* The background connection notification is silent, off the lock screen, and one tap from its
  switch.

Checked for 0.3.0 on two Android 16 emulators with a shrunk build and the test relay: a camera photo
and voice messages (held and tapped) arriving and downloading with the sender's app closed; no lock
on rotation or theme change, still locking after 36 seconds away; a slow photo surviving the lock;
the keyboard closing on Save; the call relay switch keeping its details; ExpressTURN's page loading
in the app; no notification at all once its category is switched off, with messages still notifying.
A release build also installed over 0.2.0 and started on an emulator with networking off.
**Not tried:** signing in to a real ExpressTURN account and taking its credentials, the real public
relays with file pieces, calls through a real TURN provider, and anything on a physical phone by us.

## New in 0.2.0

* Works with **no server**: public relays for encrypted messages and call setup, calls and files
  straight between the phones. Your own server remains optional.
* Group chats (up to 32) and group voice and video calls (8 and 4).
* Contact codes carry the chosen name.
* Fixed, from 0.1.0: call connection reports could be handled out of order, leaving a working call
  shown as "Reconnecting" until it was ended.

## What was verified

**Automated** (`./gradlew test`, 113 tests): wire format and relay event ids; the libsignal session layer; file
and call keys; the server against a real PostgreSQL; complete clients against the real server; and
complete clients with no server against an in-process relay: offline delivery, ordering, forged,
tampered, impersonated and replayed events, key reset, direct file transfer with resume, calls,
groups (membership rules, out-of-date changes, overtaken invitations) and group calls (per-pair keys,
recording consent, cutting off a removed member).

**On Android 16 emulators** with a test relay and a development call relay on the same computer:

| Checked (shrunk build, as released) | Result |
|---|---|
| Creating accounts with no server; adding by link | Worked |
| Messages both ways, read marks, delivery while the other app was closed | Worked |
| Voice call, with a matching security code | Worked; a relayed call ran 105 seconds without interruption |
| Video call | Connected |
| File of 5 MB straight from phone to phone, direct and through the call relay (0.2.0; files no longer use the call relay) | Arrived byte for byte |
| Group chat on two phones, leaving | Worked |
| Group voice call on three phones | Worked for several minutes; each pair showed matching codes, the three pairs different ones |
| Recording a group call: consent, withdrawal, saved recording | Worked |
| Group video call on three phones | Connected, but links kept dropping while the computer was at full load; **not judged** |
| Connection restarting after a simulated phone reboot | Worked (debug build) |

## What was not verified

* **The real public relays.** All tests used the test relay. Public relays could refuse or limit the
  event kinds the app uses.
* No physical phone. Real mobile networks, switching between mobile data and Wi-Fi, carrier NAT, and
  any real TURN provider.
* Sound and picture quality: the emulators ran without audio.
* Group video calls under normal load.
* Scanning QR codes with a camera, Bluetooth and wired headsets, screen sharing, picture-in-picture.
* Android 8 to 15, tablets, foldables, right-to-left layouts.
* How long ringing and delivery keep working on phones that restrict background apps.
* coturn, Docker Compose, Redis rate limiting, Prometheus and Grafana, the server on Linux or macOS.
* The CI pipeline (`ci/github-actions.yml`) is not switched on and has never run.

## Phases

| Phase | State |
|---|---|
| 1. Architecture, threat model, skeletons, device identity, two-device setup | Done, except passkeys |
| 2. Prekeys, hybrid sessions, encrypted text, local encryption, receipts, key verification | Done |
| 3. Encrypted media, thumbnails, resumable transfers, voice notes, local search | Done |
| 4. One-to-one calls, TURN, call notifications, adaptive quality, security binding | Done; coturn configuration provided but not run |
| 5. Groups, membership changes, group calls | Done without a server: pairwise encryption and a call mesh instead of sender keys and an SFU. **No** invite links, mentions or polls |
| 6. Consent recording, encrypted storage, retention, deletion | Done, **audio only**, including group calls |
| 7. Linked devices, backup, status updates, privacy and abuse controls | Partly: privacy, blocking, reporting and revocation (server). **No** linking, backup or status |
| 8. Performance, accessibility, security testing, audit preparation, staged rollout | **Not done**, apart from basic labels and the written test plan |

## First-release acceptance criteria

| # | Criterion | State |
|---|---|---|
| 1 | Passkey-protected accounts | **Not met as written.** Server accounts use a non-exportable Android Keystore key; accounts without a server are keys kept in the encrypted database. Optional screen lock. |
| 2 | Device-generated cryptographic identity | Met |
| 3 | Discovery by id, QR code or phone number | Code or link without a server; id and number need a server; camera scanning untested |
| 4 | Server cannot read messages | Met for server and relays; tests inspect what each stores |
| 5 | Encrypted text to an offline device | Met |
| 6 | Key changes shown clearly | Met in the engine and tests; the on-screen warning was not exercised on a device |
| 7 | Verification by QR code or safety number | Safety numbers checked on devices; QR scanning untested |
| 8 | Encrypted files pause and resume | Met in tests |
| 9 | Audio and video calls through TURN | Met on emulators with the development relay; real providers and coturn untested |
| 10 | No recording without consent | Met |
| 11 | Sign-out or revocation removes authorisation | Met in tests |
| 12 | Replay, corruption and downgrade rejected | Met in tests |
| 13 | No secrets in logs, source, push payloads or server plaintext | By design and tests; not independently audited. There is no push service. |

## Not built

Linked second devices, encrypted backup, status updates, group invite links, mentions, polls, link
previews, sharing contacts or location, chat wallpapers, SMS or voice verification, Firebase push,
S3 or MinIO storage, Android Telecom integration, sealed sender, channels, PSTN calling.

## Known limitations

* Without a server: both apps must be running to transfer a file over 2 MB; people are added by code or link
  only; reinstalling creates a new account; contacts must share at least one relay.
* Calls ring reliably only while the app is running, so keep **Stay connected in the background** on.
  Otherwise Kithline checks for messages about every 15 minutes.
* A group call cannot be joined after it has stopped ringing.
* libsignal 0.86.5 is the newest release on Maven Central; newer ones are published only on
  Signal's own repository and should be adopted.
* Losing the phone loses the account. There is no backup.
