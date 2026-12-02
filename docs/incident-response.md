# Incident response

For the person who runs a server.

## Suspected server or database compromise

1. Take the server off the network; keep a copy of its disk and logs.
2. Rebuild from a clean system and current release.
3. Rotate: database password, TURN secret (backend and coturn together), metrics and admin tokens,
   TLS key (delete `tls.p12`; users must set the server up again with the new fingerprint).
4. End all sessions: `delete from sessions;` Devices sign in again with their device keys.
5. Treat the phone pepper as exposed if the data directory was: replacing it means every user must
   set their number again (`update accounts set phone_token = null, phone_verified = false;`).
6. Tell users what an attacker could have seen (see `metadata-inventory.md`) and ask them to compare
   safety numbers: an attacker in control of the server could have substituted keys for new
   conversations.

## Lost or stolen phone

The server operator can remove the account's device:
`delete from devices where account_id = '<id>';` The phone loses access and erases its data when it
next reaches the server. A user with access to a second device could do this themselves once linking
exists.

## Suspected compromise of a phone

Update or wipe the phone first. Then reset encryption keys (Settings) or delete the account and
create a new one, and verify contacts again.

## Reports and abuse

Reports are rows in `reports`, without message content. `delete from accounts where id = '<id>';`
removes an account.

## Vulnerabilities in Kithline

Report privately to the repository owner. Do not include message contents or keys in reports.
