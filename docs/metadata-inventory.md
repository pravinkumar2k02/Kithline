# Metadata inventory

What a server operator can see or the server stores.

| Data | Where | Kept |
|---|---|---|
| Account id, creation time | `accounts` | Until account deletion |
| Device name and platform string, creation and last-seen time | `devices` | Until device removal |
| Public keys, registration id | `devices`, prekey tables | Until used or removed |
| Keyed hash of phone number, verified and discoverable flags | `accounts` | Until changed or deleted |
| The number itself | memory during set or lookup | Not stored or logged |
| Privacy switches | `accounts` | Until changed |
| Envelope: sender, recipient, device ids, type, suite, size, time, urgent flag, message id | `envelopes` | Until acknowledged, at most 30 days |
| Sender, message id, recipient, time (retry protection) | `sent_messages` | 7 days |
| Block list | `blocks` | Until removed |
| Reports: reporter, reported, reason, optional note | `reports` | Until the operator deletes them |
| Session token hashes | `sessions` | 24 hours or until revocation |
| Attachment id, owner, ciphertext size, part hashes, times | `attachments` | 30 days by default |
| IP addresses | rate-limit counters (memory or Redis) | One hour or one day; not in the database or logs |
| Metrics: counts, connection gauge, delivery latency, route timings | `/metrics` | As long as the operator's Prometheus keeps them; no account labels |
| TURN: client addresses, random expiring username, traffic volume | coturn | Per its logging settings |

Who talks to whom, when, how often and roughly how much is visible to the server. Sealed sender is
not implemented.

The app sends no analytics or crash reports anywhere.
