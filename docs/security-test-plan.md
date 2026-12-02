# Security test plan

## Automated (run by `./gradlew test`)

| Area | Where |
|---|---|
| Session protocol, replay, corruption, fuzzing, downgrade, key change | `core-crypto` `SessionProtocolTest` |
| File and recording format, truncation, wrong key, vectors | `core-crypto` `FileAndCallCryptoTest` |
| Server authentication, signatures, challenge reuse, revocation | `server` `ServerApiTest` |
| Number impersonation, lookup throttling, blocked users, suite downgrade, TLS | `server` `ServerApiTest` |
| Server cannot read content; corrupted, re-attributed, replayed or downgraded envelopes; substituted keys | `core-engine` `MessagingTest` |
| Resumable upload and download, corrupted part, view once, file names | `core-engine` `TransferTest` |
| Call replay, stale and downgraded offers, foreign signals, consent and revocation | `core-engine` `CallTest` |
| Parser fuzzing (phone numbers, ciphertext) | `core-common`, `core-crypto` |

## Not yet automated

* Database migration tests (there is only schema version 1).
* UI tests.
* Network-change and TURN-fallback tests on devices.
* Fuzzing of server request bodies beyond malformed-input cases.
* Multi-device and group tests (features absent).
* Backup and restore tests (feature absent).

## Manual checks before a release

1. Two devices: register, add by QR, compare safety numbers, message while one is offline.
2. Call with "always relay" on, then confirm "Relayed" is shown.
3. Recording: refuse, allow, revoke; indicator and announcements on both.
4. Revoke a device and confirm it erases itself.
5. Inspect the server database and logs for plaintext, numbers or tokens.
6. Confirm the release APK contains no test libraries or debug flags and is signed with the release key.

## Needed before any claim of production security

* Independent review of the protocol composition and key handling.
* Penetration test of the server and deployment.
* Android application security assessment (storage, IPC, notifications, WebView-free surfaces).
* Dependency update and vulnerability process with an owner.
