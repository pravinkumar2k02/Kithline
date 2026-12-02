# Kithline

Private messaging, file sharing and calls for Android, through a server you run yourself. Messages,
files and call media are end-to-end encrypted with Signal's libsignal (post-quantum PQXDH and the
Triple Ratchet). Free software under the GNU AGPL v3.

> **Early pre-release. Not audited.** No independent cryptographic review or security audit has been
> done. Do not rely on it where a failure would put someone at risk. See
> [status](docs/status.md) for exactly what works, what is untested and what is missing.

## What it does

* One-to-one encrypted chat: text, replies, reactions, edits, delete for everyone, forwarding,
  read and delivery receipts, typing, disappearing messages, view-once media, search, starred,
  pinned and archived chats.
* Encrypted photos, videos, documents and voice notes, with resumable upload and download.
* Audio and video calls over WebRTC with an extra layer of frame encryption, screen sharing, and a
  security code to compare.
* Call recording only after the other person agrees, with a permanent indicator and a spoken notice.
* Find people by Kithline ID, QR code or phone number (shown as unverified unless the server
  operator vouches for it). Safety numbers and key-change warnings.
* App lock, screenshot protection, blocking, reporting, device revocation, account export and
  deletion.

Group chats and group calls, linked second devices, backups, status updates and push notifications
through Google are **not** included.

## Try it

1. **Run the server** on a computer with Java 17 or newer: unzip `kithline-server-<version>.zip` from
   the release and run `kithline-server/bin/kithline-server` (`kithline-server\bin\kithline-server.bat`
   on Windows, from a normal, non-administrator prompt). It prints a QR code and
   `kithline://server?...` lines. Allow port 8443 through the firewall.
2. **Install the app** from the release (the `arm64-v8a` APK fits nearly all phones; `universal`
   fits any). Android 8 or newer.
3. In the app, scan the server's QR code, choose a name, and add each other by QR code or ID.

Phones must be able to reach the server, for example on the same Wi-Fi or hotspot. Calls between
networks also need a TURN relay; see [deployment](docs/deployment.md).

## Build

JDK 21, Android SDK 36.

```sh
cp local.properties.example local.properties   # set sdk.dir
./gradlew test                                  # unit and end-to-end tests
./gradlew :app:assembleDebug                    # APKs
./gradlew :server:distZip                       # server package
```

## Documentation

[Status](docs/status.md) · [Architecture and decisions](docs/architecture.md) ·
[Cryptographic design](docs/crypto-design.md) · [Protocol](docs/protocol.md) ·
[Threat model](docs/threat-model.md) · [Data flows](docs/data-flow-diagram.md) ·
[Metadata inventory](docs/metadata-inventory.md) · [Privacy model](docs/privacy-model.md) ·
[Keys and recovery](docs/key-recovery.md) · [Deployment](docs/deployment.md) ·
[Security test plan](docs/security-test-plan.md) · [Incident response](docs/incident-response.md) ·
[Third-party notices](THIRD_PARTY_NOTICES.md)

Kithline is an independent project, not affiliated with Signal, WhatsApp or any other service.
