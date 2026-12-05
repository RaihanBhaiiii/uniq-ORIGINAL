# Real Gist sync — Uniq 1.5.0

> Note (1.6.0): the Sync Passphrase described below has been removed. The AES key
> is generated on the first sync, sealed with the Android Keystore, and stored in
> the account's sync manifest, so GitHub sign-in alone unlocks sync on any device.
> The file format and merge rules are unchanged.

Sync in 1.5 is real two-way sync with end-to-end encryption, running in the
background. It uses **only a private GitHub Gist** as transport. There is no
Google service anywhere in sync, and no server or VPS to run: GitHub stores
opaque ciphertext, and the app does the rest.

## What syncs

| Collection | Gist file | Source of truth on device |
|---|---|---|
| Bookmarks | `bookmarks.enc` | `BookmarkStore` (SQLite) |
| History | `history.enc` | `HistoryStore` (SQLite) |
| Open tabs + tabs sent to a device | `tabs.enc` | `open_tabs` prefs + `sync_shared_tabs` prefs |
| Settings (theme, homepage, search engine, ad blocking, flags) | `settings.enc` | profile prefs |
| Passwords + autofill | `passwords.enc` | `saved_passwords` prefs (Keystore-sealed) |

Plus one plaintext file:

| File | Contents — and what it never contains |
|---|---|
| `uniq-sync-manifest.json` | schema version, this device's id, per-collection `updatedAt`, device registry (id, name, platform, last active, removal tombstones), and the recovery wrapper (ciphertext under the user's recovery code). **No URLs, no titles, no browsing data of any kind.** |

## Encryption

- Every collection file is one `SyncCrypto` blob: PBKDF2 (210,000 iterations,
  per-file random 16-byte salt) + AES-256-GCM, Base64 of
  `salt || iv || ciphertext`. The same construction already protected the
  password vault in 1.4; 1.5 extends it to every collection.
- The key comes from the **sync passphrase**, chosen by the user in
  Settings → Sync. The passphrase is never stored in plaintext and never
  uploaded. A device without it can download the gist files but cannot read
  anything in them.
- **If the passphrase is lost, the synced data is unrecoverable.** There is
  no reset. The app says so in the passphrase dialog, and a recovery code
  (Settings → Sync → Sync health & recovery) can wrap the passphrase for
  later recovery — set one up before you need it.
- Background sync needs the passphrase after a restart, so the app keeps a
  copy sealed with the Android Keystore key (the same mechanism that already
  seals the GitHub token). Locking the vault (or signing out) deletes that
  sealed copy, and background sync stops until the passphrase is entered again.

## First sync and conflicts

- **First sync uploads local data.** When the account's gist is empty, the
  first push sends this device's bookmarks, history, tabs, settings and
  passwords. Sync never wipes or overwrites local data on first run.
- **Conflicts merge per record, never per collection.** Bookmarks merge by
  `id` + `updatedAt` (last write wins per bookmark, deletions travel as
  tombstones). History merges by URL (newest visit wins). Passwords merge by
  origin (newest `updatedAt` wins, deletions travel as tombstones). Settings
  merge as a whole only when the remote copy is newer. Shared tabs merge by
  id. Turning a category **off** does not delete anything: the remote
  ciphertext for that category is carried forward untouched on the next push.
- **Wrong passphrase is detected before anything merges.** A pull decrypts
  every enabled collection first; if any file fails to open, the whole pull
  aborts, local data is left exactly as it was, and Settings shows
  "Wrong passphrase — sync is paused. Enter the right passphrase to resume."
- Sync runs on a 45-second pull while the app is open and on a WorkManager
  periodic worker (every 15 minutes, network required) while it is not, plus
  a debounced push a few seconds after any local change, plus the
  "Sync now" button on the Sync screen.

## Migrating from the 1.4 gist

1.4 stored one file, `browser-sync-v1.json`, with bookmarks, history, tabs
and settings in **plaintext** (only the password vault was encrypted). 1.5
migrates it automatically:

1. On the first pull after the update, the app reads the v1 file and merges
   it into local data exactly like a normal pull (merge, never overwrite).
2. On the next push — after a sync passphrase is set — it writes the v2
   encrypted files and **deletes `browser-sync-v1.json` from the gist**, so
   no plaintext browsing data remains on GitHub.
3. Until a passphrase is set, the app does not push at all and Settings
   shows "Set a sync passphrase to start encrypted sync." Nothing is
   uploaded in plaintext, and nothing is deleted.

## Devices

Each device registers itself in the manifest (name = Android device model).
Settings → Sync shows the account and last-synced time; the Devices panel
shows the other devices and their open tabs. Removing a device writes a
tombstone: other devices drop it from the list, and the removed device
signs itself out on its next pull. Removing a device never deletes anyone's
local data. Signing out pushes a final update carrying the tombstone, then
clears the account from the device.

## UI — one Sync entry, one place

There is exactly one way into sync settings: **Settings → Sync**, directly
under Account at the top of the Settings panel. The Sync screen holds
everything together: status line (on/off, last synced), the on/off and
category switches, the sync passphrase row, Sync now, the link to the
private gist, sync health & recovery, devices, and turn-off. The account
page, the profile popover and the page menu do not duplicate any of it.

## What is NOT in 1.5

- **Open tabs still live in SharedPreferences** (`open_tabs`). The
  `TabSessionStore` from 1.4 covers saved tab groups and recently closed
  tabs, not open tabs, so there was no store to switch tabs to. Sync reads
  and writes the prefs key, unchanged from 1.4.
- **Passwords still live in SharedPreferences** (`saved_passwords`), sealed
  with the Keystore. Only their sync transport changed (from the v1 vault
  blob inside the plaintext payload to the encrypted `passwords.enc` file).
- **No real-time push.** Sync is poll-based (45 s in the foreground, 15 min
  in the background). A tab sent to another device can take up to a pull
  interval to arrive.
- **No conflict UI.** Last-write-wins per record is silent by design; a
  merge never asks the user to choose. If two devices edit the same
  bookmark, the newer `updatedAt` wins.
- **The OAuth code-exchange step still uses the existing Cloudflare Worker**
  (`uniq-github-oauth`), exactly as in 1.4, because GitHub's web OAuth flow
  needs a client secret somewhere. The device-code sign-in path
  ("sign in with a code") never touches the Worker, and the sync transport
  itself is Gist only. No Google service is involved in either path.
- **Gist limits apply.** GitHub gists are not built for heavy sync: very
  large histories are capped at 1,000 entries, and the gist API can truncate
  very large files (the app re-fetches truncated files from their raw URL).
