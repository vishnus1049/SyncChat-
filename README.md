# Sync

End-to-end encrypted chat for Android, built on the [Signal Protocol](https://github.com/signalapp/libsignal)
(PQXDH key agreement + Double Ratchet). Firebase only relays ciphertext.

## v0.1
- 1:1 text chat, found by email (email must be verified to be findable)
- Encrypted photos and files up to 15 MB (AES-256-GCM, key sent inside the Signal message)
- Disappearing messages per chat (30 s – 1 week), synced to both sides
- Safety numbers (60 digits) with "mark as verified" and key-change warnings
- Screenshot blocking, no cloud backup of keys or messages
- Background check every ~15 min with a content-free notification (no push server yet)

## How it works
| Firestore path | Holds | Who can read |
|---|---|---|
| `users/{uid}` | name, email, public identity / signed / Kyber prekeys | any signed-in user (get only) |
| `users/{uid}/prekeys/*` | one-time prekeys, deleted when claimed | any signed-in user |
| `directory/{sha256(email)}` | uid | any signed-in user (get only) |
| `inbox/{uid}/messages/*` | Signal ciphertext, deleted after decrypting | recipient only |
| `blobs/*` | encrypted attachment chunks, deleted after download | recipient only |

The server can see who messages whom and when, and ciphertext sizes; not content.
Private keys are kept in app storage, sealed with an Android Keystore key.

## Build
GitHub Actions builds the debug APK on every push (artifact `sync-debug-apk`).
Firebase config comes from the `GOOGLE_SERVICES_JSON` secret.

## Firebase setup
1. New Firebase project → add Android app `app.syncchat` with the SHA-1/SHA-256 shown in the CI run summary.
2. Authentication: enable Email/Password and Google.
3. Firestore (asia-south1) → publish `firestore.rules`.
4. Download `google-services.json` → repo secret `GOOGLE_SERVICES_JSON` → re-run CI.

## License
AGPL-3.0 (required by libsignal).
