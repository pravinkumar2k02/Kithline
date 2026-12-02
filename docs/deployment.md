# Deployment and local development

## A server on your own computer (no Docker)

Needs Java 17 or newer.

* From a release: unzip `kithline-server-<version>.zip` and run
  `kithline-server\bin\kithline-server.bat` (Windows) or `kithline-server/bin/kithline-server`.
* From source: `scripts\start-server.ps1` or `scripts/start-server.sh`.

On first start it creates a PostgreSQL database, a TLS certificate and secrets in `kithline-data`,
then prints a QR code and `kithline://server?...` lines. Phones must be able to reach port 8443:
same Wi-Fi or hotspot, and allowed through the computer's firewall (Windows asks on first run).
**Back up `kithline-data`**: losing `tls.p12` or `phone.pepper` breaks existing installations.

Run the Windows server from a normal (not administrator) prompt: PostgreSQL refuses to run as an
administrator.

## Docker Compose

```sh
cd infra
cp .env.example .env       # then set PUBLIC_HOST and generate every secret
docker compose up -d --build
docker compose logs backend   # prints the certificate fingerprint and connect lines
docker compose down
```

Open 8443/tcp, 3478/tcp+udp and 49160-49200/udp. Observability:
`echo "$METRICS_TOKEN" > prometheus/metrics.token && docker compose --profile observability up -d`.
The compose setup has not been run by the project yet; treat it as untested.

## Settings

| Variable | Meaning | Default |
|---|---|---|
| `KITHLINE_DATA_DIR` | Data directory | `kithline-data` |
| `KITHLINE_HTTPS_PORT` / `KITHLINE_HTTP_PORT` | Ports; `off` disables | 8443 / off |
| `KITHLINE_DB_URL`, `_USER`, `_PASSWORD` | External PostgreSQL | bundled |
| `KITHLINE_REDIS_URL` | Shared rate limits | in memory |
| `KITHLINE_TLS_HOSTS` | Extra names or addresses for the generated certificate | |
| `KITHLINE_STUN_URLS`, `KITHLINE_TURN_URLS`, `KITHLINE_TURN_SECRET` | Call relay | none |
| `KITHLINE_MAX_ATTACHMENT_BYTES` | Per-file limit | 2 GiB |
| `KITHLINE_ATTACHMENT_RETENTION_DAYS` | Server keeps files for | 30 |
| `KITHLINE_PHONE_PEPPER` | Key for number hashes (base64, 32+ bytes) | generated file |
| `KITHLINE_METRICS_TOKEN` | Enables `/metrics` | disabled |
| `KITHLINE_ADMIN_TOKEN` | Operator endpoints | generated file |
| `KITHLINE_TRUST_FORWARDED_FOR` | `true` only behind a proxy that overwrites the header | false |
| `KITHLINE_REGISTRATIONS_PER_HOUR` | Per address | 20 |

Behind a reverse proxy with a public certificate, set `KITHLINE_HTTPS_PORT=off`,
`KITHLINE_HTTP_PORT=8080` bound to the proxy only, and give users the `https://` address without a
fingerprint.

## Calls

Two phones on one Wi-Fi network usually connect directly. Across networks, or behind strict NAT, a
TURN relay is required: coturn from Compose, or for testing `scripts/dev-turn`:

```sh
cd scripts/dev-turn && npm install
TURN_SECRET=<secret> npm start        # PowerShell: $env:TURN_SECRET='<secret>'; npm start
```

and start the server with the same secret and relay address.

## Android emulator networking

The emulator reaches the host computer at `10.0.2.2`. Use the printed
"Android emulator on this computer" line. Two emulators cannot reach each other directly, so calls
between them need a relay at `10.0.2.2`.

## Accounts for testing

There are no seeded accounts: every account needs keys generated on a device. Use obviously
synthetic names ("Test Alice") and numbers from ranges reserved for fiction.

## Reproducible builds

Versions are pinned in `gradle/libs.versions.toml` and the Gradle distribution is pinned by
checksum. Build with JDK 21. Byte-for-byte reproducibility has not been verified.

## Release signing

Release builds are signed when `local.properties` points at a keystore kept outside the repository
(see `local.properties.example`). Losing it means existing installations cannot be updated.
