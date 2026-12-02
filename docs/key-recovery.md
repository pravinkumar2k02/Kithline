# Keys and recovery

| Key | Created | Stored | If lost |
|---|---|---|---|
| Device login key (P-256) | at registration | Android Keystore, non-exportable | Account cannot be accessed |
| Identity key | at registration or reset | SQLCipher database | New identity; contacts are warned |
| Prekeys, sessions, ratchet state | continuously | SQLCipher database | Sessions restart; queued messages unreadable |
| Database key | first launch | Wrapped by a Keystore key | All local data unreadable |
| File keys | per file | Inside messages in the database | File unreadable |
| Recording keys | per recording | Database | Recording unreadable |
| Server TLS key | first server start | `tls.p12` in the data directory | New fingerprint; users must set up again |
| Phone pepper | first server start | `phone.pepper` | Number lookup stops matching |

**There is no recovery.** No cloud backup, no recovery key, no account reset. Uninstalling, clearing
data or losing the phone loses the account. The app says so before the account is used. This is a
deliberate absence, not a bypass-free recovery system: encrypted backup (client-side, with a
user-held recovery key, disabled by default) is planned and not built.
