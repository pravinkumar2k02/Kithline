# Privacy model

* **No address book.** The app does not request contacts permission.
* **No phone number and no email.** Without a server an account is just a key made on the phone.
* **Names stay private.** Display names travel inside encrypted messages, and in the contact code
  the user chooses to show or send.
* **Relays are told little, but not nothing.** See the metadata inventory: they see IP addresses,
  timing, sizes and the recipient of each event.
* **Groups are invisible outside their members.** Neither relays nor a server learn that a group
  exists, its name or who is in it. Every member sees the others and can see their relay addresses.
* **Direct connections reveal IP addresses** to the person on the other end of a call or file
  transfer, and in a group call to everyone in it. **Always relay calls** (needs a TURN relay)
  prevents that: large files then go through the relay if the user allows it, and otherwise are not
  sent.
* **No third-party push, analytics or crash reporting.**
* **Reciprocal presence.** Online and last-seen are off by default; you see others' only if you
  share yours.
* **Local switches:** read receipts, typing indicators, notification content (default: name only),
  screen capture protection (default: on), app lock, relay-only calls, Wi-Fi-only transfers.
* **Photos:** photos taken with the camera, and large picked ones, are re-encoded, which drops all
  their metadata; location tags are removed from other picked JPEG, PNG and WebP images. Videos and other
  files are sent as they are and may contain location or author metadata.
* **Deletion:** delete for me; delete requests for everyone (honoured by honest clients);
  disappearing messages; view once; deleting the account erases the phone and tells the relays the
  account is gone (they may keep old events until they expire them). With a server it erases the
  server records, and data export gives you what the server holds.
* **Permissions** are requested at the moment of use: camera (scan, video, photos), microphone
  (voice notes, calls), notifications, Bluetooth (call audio), screen capture (system dialog each
  time). No SMS, call log, contacts, location, accessibility or device-admin permissions.
* **Link previews** are not generated, so opening a chat never contacts a third party.
