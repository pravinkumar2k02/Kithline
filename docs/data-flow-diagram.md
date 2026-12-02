# Data flows

## Message

```mermaid
sequenceDiagram
  participant A as Alice's app
  participant S as Server
  participant B as Bob's app
  A->>S: GET prekeys of Bob (first time)
  S-->>A: identity, signed, one-time and Kyber prekeys
  A->>A: PQXDH, ratchet, pad, encrypt; store
  A->>S: POST envelopes (ciphertext per device)
  Note over S: queued until acknowledged, at most 30 days
  B->>S: connect WebSocket
  S-->>B: envelope
  B->>B: decrypt and store in one transaction
  B->>S: ack (server deletes)
  B->>S: encrypted "delivered" receipt for Alice
```

## Attachment

```mermaid
flowchart LR
  F[Picked file] --> E["Encrypt on device (Tink streaming)"]
  E --> U["Upload ciphertext parts, resumable"]
  U --> S[(Server storage)]
  E --> P["Pointer: id, key, hashes, thumbnail"]
  P -- inside an encrypted message --> R[Recipient]
  S -- ranged download --> R
  R --> V["Verify hash, keep ciphertext, decrypt to a temporary file to view"]
```

## Call

```mermaid
sequenceDiagram
  participant A as Caller
  participant S as Server
  participant B as Callee
  participant T as TURN
  A->>S: GET ICE servers and temporary credentials
  A->>S: encrypted offer (SDP, secret A)
  S-->>B: envelope
  B->>S: encrypted answer (SDP, secret B)
  S-->>A: envelope
  A->>A: frame key from both secrets and identities
  B->>B: same key
  A->>T: encrypted media
  T->>B: encrypted media (or directly)
```

## What never leaves the device

Identity and session private keys, the database key, message plaintext, attachment plaintext,
the address book (never read), call recordings, search queries, drafts.
