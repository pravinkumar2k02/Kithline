# Kithline

Private messaging, file sharing and calls between Android phones, with **no server of your own**.
Messages, files and call media are end-to-end encrypted with Signal's libsignal (post-quantum PQXDH
and the Triple Ratchet). Free software under the GNU AGPL v3.

> **Early pre-release. Not audited.** No independent cryptographic review or security audit has been
> done. Do not rely on it where a failure would put someone at risk. See
> [status](docs/status.md) for exactly what works, what is untested and what is missing.

## What it does

* One-to-one and group chat (up to 32): text, replies, reactions, edits, delete for everyone,
  forwarding, read and delivery receipts, disappearing messages, view-once media, search, starred,
  pinned and archived chats.
* Encrypted photos (also straight from the camera), videos, documents and voice messages. Up to 2 MB
  they wait on the relays until collected; larger ones go straight from phone to phone.
* Voice and video calls, one-to-one or in a group (8 in audio, 4 in video), phone to phone, with a
  security code to compare. Screen sharing in one-to-one video calls.
* Call recording only after everyone agrees, with a permanent indicator and a spoken notice.
* Add people by QR code or link. Safety numbers and key-change warnings.
* App lock, screenshot protection, blocking.

Linked second devices, backups, status updates and push notifications through Google are **not**
included.

## How it works without a server

Free public relays (Nostr) carry encrypted messages, call setup and files up to 2 MB, and hold them
while the other phone is offline. Calls and larger files go directly between the phones over mobile
data or Wi-Fi. Relays cannot read anything, but they can see IP addresses, timing and sizes.

## Try it

1. Install the APK on both phones (`arm64-v8a` fits nearly all; `universal` fits any). Android 8 or
   newer.
2. On each: **Get started**, choose a name.
3. Add each other: one shows **My QR code**, the other scans it (or send the link).
4. Keep **Stay connected in the background** on (the default), and if messages arrive late, allow
   Kithline unrestricted battery use. Android shows a quiet notification for this; **Settings > Hide
   the connection notification** leads to its switch.

Some mobile and office networks block direct calls. If calls show "Reconnecting", open **Settings >
Connection** and switch on **Use a call relay**: ExpressTURN's own sign-up page opens in the app, and
after signing in one tap takes over your free credentials. Calls use it. To send files over 2 MB
across such networks too, switch on **Use the call relay for large files**; it spends the same
allowance.

### With your own server (optional)

Unzip `kithline-server-<version>.zip` on a computer with Java 17 or newer, run
`kithline-server/bin/kithline-server`, and choose **I run my own Kithline server** in the app. This
adds finding people by phone number, online status and account export. See
[deployment](docs/deployment.md).

## Build

JDK 21, Android SDK 36.

```sh
cp local.properties.example local.properties   # set sdk.dir
./gradlew test                                  # unit and end-to-end tests
./gradlew :app:assembleDebug                    # APKs
./gradlew :server:distZip                       # server package
```

To try the app on emulators without touching public relays: run `./gradlew
:core-testing:testRelayClasspath`, start `java -cp <that output>
app.kithline.testing.TestRelayMainKt 7447`, install the `debug` or `minifiedTest` build and set the
relay to `ws://10.0.2.2:7447/`. `scripts/dev-turn` is a call relay for the same purpose.

## Documentation

[Status](docs/status.md) · [Architecture and decisions](docs/architecture.md) ·
[Cryptographic design](docs/crypto-design.md) · [Protocol](docs/protocol.md) ·
[Threat model](docs/threat-model.md) · [Data flows](docs/data-flow-diagram.md) ·
[Metadata inventory](docs/metadata-inventory.md) · [Privacy model](docs/privacy-model.md) ·
[Keys and recovery](docs/key-recovery.md) · [Deployment](docs/deployment.md) ·
[Security test plan](docs/security-test-plan.md) · [Incident response](docs/incident-response.md) ·
[Third-party notices](THIRD_PARTY_NOTICES.md)

Kithline is an independent project, not affiliated with Signal, WhatsApp or any other service.
