# XVault

Encrypted, serverless media vault and player for Windows and Android. Drop photos and videos into an **inbox folder**; XVault encrypts them into the vault, verifies the copy, and deletes the original. On Windows the inbox works while the vault is **locked** — encryption needs only the vault's public key; viewing needs the password. On Android the inbox is taken in only while unlocked. Format: [SPEC.md](SPEC.md).

Each device has its own vault and inbox (no sync). The format is the same on both, so a vault folder copied between devices opens on either.

## Windows (`windows/`)

.NET 8 WPF + LibVLC.

```powershell
dotnet run --project windows\XVault.App -c Release
```

```powershell
dotnet publish windows\XVault.App -c Release -o dist\XVault-win
```

- First start: choose vault folder, inbox folder (defaults `%USERPROFILE%\XVault\Vault` and `...\Inbox`) and password.
- Inbox watched recursively; files are taken once their size is unchanged for 2 s and no other program holds them open. Non-media files are left alone. Empty subfolders are removed.
- Duplicates: while unlocked, a file whose content is already in the vault (same SHA-256, any name) is not added; its original is removed. Copies that arrive while locked are ingested and removed at the next unlock (the older item is kept). Only same-size items are compared; hashes are kept encrypted in `hashes.xvi`, shared format with Android.
- Closing the window hides to the tray and locks; the inbox keeps working. Exit from the tray menu. Optional *Start with Windows* (tray only).
- Auto-lock after N idle minutes (not while a video plays) and on minimize.
- Viewer: ←/→ previous/next photo or ±10 s in video, PgUp/PgDn previous/next, Space play/pause or next, ↑/↓ volume, F / double-click fullscreen, Esc close.
- Right-click: *Export decrypted copy…*, *Delete from vault*.
- Self-test of the format: `dotnet run --project windows\XVault.Check`.
- `XVAULT_HOME=<dir>` redirects settings and default folders (for testing); a debug log is written there only.

## Android (`android/`)

Kotlin, Compose, Media3 ExoPlayer, WorkManager. minSdk 29.

```powershell
cd android; .\gradlew.bat assembleDebug
```

APK: `android/app/build/outputs/apk/debug/app-debug.apk`.

**Updates from GitHub.** Every push to `main` that touches `android/` runs [.github/workflows/android.yml](.github/workflows/android.yml): it builds a signed APK and publishes it as release `android-v<run number>`. On startup the app checks the releases of this repo and offers any newer build (also *⋮ → Check for updates*). The first update asks you to allow XVault to install apps. The vault survives updates.

Signing: every build, local and CI, uses the same key, or Android refuses the update — and the only way out would be an uninstall, which deletes the vault. The key lives in `android/keystore/` (not in git: `xvault.jks` + `keystore.properties`) and in the repo secrets `XVAULT_KEYSTORE_B64`, `XVAULT_KEYSTORE_PASSWORD`, `XVAULT_KEY_ALIAS`. **Back up `android/keystore/`**; losing it means no further updates for installed copies.

- First start: password, then *Choose inbox folder*. Android does not allow `Download` itself: create a subfolder in the picker (e.g. `Download/XVault Inbox`). Android only allows deleting the originals in a folder you grant this way.
- The inbox is checked only while the vault is unlocked: on unlock and every 20 s while the app is open (*⋮ → Check inbox now* forces it). A run that has started keeps going, with a notification, until the inbox is empty, even if you lock or leave the app.
- Duplicates: a file whose content is already in the vault (same SHA-256, any name) is not added again; its original is removed. Only same-size items are compared, so this costs nothing for unique files. The hashes are kept encrypted in `hashes.xvi`.
- **+ Add** (or *⋮ → Add files…*) picks any files from the phone; they are encrypted like inbox files and the originals deleted where the source allows it (otherwise XVault says so).
- Feed: swipe along the media to page, across it to scrub a video; the timeline shows only while scrubbing.
- Fingerprint/face unlock (offered after the first unlock, toggle in ⋮): the vault key is sealed by a hardware-keystore key that needs a strong biometric. Enrolling a new fingerprint turns it off; the password always works.
- Screenshots and the recent-apps preview are blocked; the app locks when you leave it (toggle in ⋮).
- Bottom bar: **Photos, Videos, Audio, Docs, Notes.** Inbox accepts audio (mp3, m4a, flac, wav, ogg, opus, …) and documents (pdf, txt, md, csv, json, docx, xlsx, pptx, odt, epub, …).
- Photos and videos open in a full-screen feed: swipe up for the next, down for the previous; the next two videos are buffered in the background. Double-tap or tap the heart to like or unlike (stored encrypted in `likes.xvi`); *♡ All / ♥ Liked* in the top bar filters the gallery. Tap pauses a video.
- ⌕ in the top bar filters every section by name (case-insensitive); the counts in the bottom bar follow it, and the feed shows only the matches. ✕ or Back closes it.
- The app stays portrait. Landscape photos and videos are shown turned for holding the phone **turned left** (counter-clockwise); on those, swipe sideways — "up" as seen from that position.
- Audio plays in the app. PDFs render page by page from memory (Android 11+). Text formats show as text. Word, Excel and similar have no in-app viewer: *Export decrypted copy* (long-press any tile) saves a plain copy to open elsewhere.
- Notes: *+ Note* in Notes; saved encrypted. Tap to edit.

## Known limits and risks

- **No password recovery.** Forgotten password = vault lost.
- **Android: uninstalling the app deletes the vault** (it lives in app-private storage). Cloud backup is disabled on purpose.
- Deleted originals are ordinary deletes: on HDDs and some USB sticks they stay recoverable with forensic tools until overwritten. On SSDs with TRIM recovery is unlikely but not guaranteed.
- Files are unencrypted while they sit in the inbox. Windows Explorer may cache thumbnails of them if you browse the inbox in thumbnail view; XVault itself never uses the Windows thumbnail cache.
- *Export decrypted copy* writes plain files.
- Android background ingest of very large videos can be cut off by the 10-minute WorkManager limit; the partial blob is discarded and the file is retried next run.
- HEIC on Windows needs the *HEIF Image Extensions* from the Microsoft Store for thumbnails and viewing.
