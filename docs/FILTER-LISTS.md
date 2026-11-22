# Filter-list attribution

This build uses Brave-maintained filter data from `brave/adblock-rust` at commit `1108c61472dd5a29ae56388ee936048c4fe5a69f` (snapshot date 2026-11-22):

- `data/brave/brave-main-list.txt` — Brave's combined default ad-block and privacy rules.
- `data/brave/brave-unbreak.txt` — Brave compatibility exceptions.
- `data/brave/coin-miners.txt` — Brave coin-mining protection rules.
- `data/brave/brave-resources.json` — Brave redirect/scriptlet resource data.

The network rules are combined into `app/src/main/assets/filters.txt`; resource data remains in `app/src/main/assets/brave-resources.json`. No uBlock Origin engine or filter-list snapshots are included. All bundled filter and resource files are sourced from Brave's repository. Brave adblock-rust is MPL-2.0; its license is included in `THIRD_PARTY_NOTICES.md`. The filter text is a snapshot from the Brave repository and is not automatically updated in this first release.

Upstream source: [Brave adblock-rust](https://github.com/brave/adblock-rust), [Brave list update script](https://github.com/brave/adblock-rust/blob/master/data/update-lists.js).
