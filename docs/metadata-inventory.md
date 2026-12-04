# Metadata inventory

## Without a server

| Who | Can see |
|---|---|
| Public relay | IP addresses that connect; for each stored event its recipient's key, time, size and expiry; which account keys publish and fetch public keys; which account listens for its messages. Messages are posted under one-time keys on separate connections, but a relay that records IP addresses can still work out **who writes to whom**. |
| Anyone who asks a relay | The published public keys of an account whose relay key they know, and when they changed |
| Public relay, for files up to 2 MB | Encrypted pieces, their size and expiry, and the IP addresses that leave and collect them |
| ExpressTURN, if the user signs up | The email address and password the user gives them, and their own usage records |
| STUN servers (Google and Cloudflare by default) | IP addresses and times when a call or direct file transfer starts |
| TURN relay the user adds | IP addresses, times and volume of calls, and of large files if the user lets them use it |
| The other person | Your IP address during a call or file transfer, unless **Always relay calls** is on |
| Group members | The group's name and every member's account id, relay key and chosen name |

How long relays keep events is up to each relay.

## With a server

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
