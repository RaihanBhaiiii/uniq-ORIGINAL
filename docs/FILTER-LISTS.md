# Filter-list attribution

This build uses Brave-maintained filter data from `brave/adblock-rust` at commit `1108c61472dd5a29ae56388ee936048c4fe5a69f` (snapshot date 2026-11-22):

- `data/brave/brave-main-list.txt` — Brave's combined default ad-block and privacy rules.
- `data/brave/brave-unbreak.txt` — Brave compatibility exceptions.
- `data/brave/coin-miners.txt` — Brave coin-mining protection rules.
- `data/brave/brave-resources.json` — Brave redirect/scriptlet resource data.

The network rules are combined into `app/src/main/assets/filters.txt`; resource data remains in `app/src/main/assets/brave-resources.json`. No uBlock Origin engine or filter-list snapshots are included. All bundled filter and resource files are sourced from Brave's repository. Brave adblock-rust is MPL-2.0; its license is included in `THIRD_PARTY_NOTICES.md`. The bundled text is a snapshot from the Brave repository. It is the fallback: the app can also replace it at runtime through the update channel below.

## Update channel

The rules are checked weekly, over Wi-Fi only, against a manifest served by the project's Cloudflare Worker:

- `GET /filters/manifest.json` — `{ version, released, source, rules: { url, sha256, bytes }, resources: { url, sha256, bytes } }`
- `GET /filters/filters.txt` — the three Brave lists concatenated from the pinned commit
- `GET /filters/brave-resources.json` — the resource data from the same commit

The Worker (`cloudflare/uniq-github-oauth`) fetches from `FILTER_COMMIT`, hashes the result with SHA-256, and caches both the manifest and the files at the edge for six hours. Because the commit is pinned, the content behind a given `version` never changes.

The app (`FilterUpdater.kt`) accepts rules only from that Worker host over HTTPS, rejects anything whose hash or byte length disagrees with the manifest, refuses files over 16 MB of rules or 4 MB of resources, and calls `nativeInit` before writing anything to disk. The native engine swaps atomically, so live pages keep the previous rules during an update. If a download, hash check or engine load fails, the bundled copy stays in use and nothing is deleted.

To publish new rules, bump `FILTER_COMMIT`, `FILTER_SNAPSHOT_DATE` and `FILTER_VERSION` in the Worker, then redeploy it. Devices pick up the change on their next weekly check, or immediately from **Settings → Ad blocking → Filter rules → Check now**.

**Settings → Ad blocking → Filter rules** also shows the active version and last check time, and offers **Use bundled** to roll back to the copy in the APK.

Upstream source: [Brave adblock-rust](https://github.com/brave/adblock-rust), [Brave list update script](https://github.com/brave/adblock-rust/blob/master/data/update-lists.js).
