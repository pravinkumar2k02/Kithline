# Privacy model

* **No address book.** The app does not request contacts permission. Numbers are looked up one at a
  time, when the user types them.
* **No names on the server.** Display names travel only inside encrypted messages.
* **No third-party push, analytics or crash reporting.**
* **Reciprocal presence.** Online and last-seen are off by default; you see others' only if you
  share yours.
* **Local switches:** read receipts, typing indicators, notification content (default: name only),
  screen capture protection (default: on), app lock, relay-only calls, Wi-Fi-only transfers.
* **Photos:** location tags are removed from picked JPEG, PNG and WebP images. Videos and other
  files are sent as they are and may contain location or author metadata.
* **Deletion:** delete for me; delete requests for everyone (honoured by honest clients);
  disappearing messages; view once; sign out erases the device; account deletion erases the server
  records; data export gives you what the server holds.
* **Permissions** are requested at the moment of use: camera (scan, video, photos), microphone
  (voice notes, calls), notifications, Bluetooth (call audio), screen capture (system dialog each
  time). No SMS, call log, contacts, location, accessibility or device-admin permissions.
* **Link previews** are not generated, so opening a chat never contacts a third party.
