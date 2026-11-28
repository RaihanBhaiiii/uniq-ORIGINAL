# Uniq GitHub OAuth Worker

This Worker only exchanges Uniq's short-lived GitHub authorization code. Bookmark, tab, history, settings, and vault sync continue to run directly between Uniq and GitHub's private Gist API.

## Deploy to the existing Worker

1. In Cloudflare, open **Workers & Pages** and select `uniq-github-oauth`.
2. Open **Settings → Variables and Secrets**. Add a **Secret** named `GITHUB_CLIENT_SECRET` using the client secret for the OAuth app whose client ID is `Ov23li6Z4OndP3Z85mEW`. Never put this value in this repository or the Android app.
3. In the Worker editor, replace the Hello World script with the contents of `src/index.js`, then deploy.
4. In GitHub, open the OAuth app settings and set **Authorization callback URL** to exactly `com.uniqbrowser://oauth/callback`.
5. Verify that a GET request to `https://uniq-github-oauth.tipuraihanff.workers.dev/exchange` returns HTTP 405 with a JSON error. A `200 text/plain` Hello World response means the starter script is still deployed.

The Android app sends only `code`, `redirect_uri`, and `code_verifier` to this Worker at `/exchange`. The Worker fixes the client ID and redirect URI in code and reads the client secret from its Cloudflare secret binding. It does not proxy ordinary sync traffic.

If using Wrangler instead of the dashboard, run `npx wrangler deploy` from this directory after authenticating Wrangler to the correct Cloudflare account. The Worker secret remains configured in Cloudflare and is not included in this repository.
