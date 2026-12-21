const CLIENT_ID = "Ov23li6Z4OndP3Z85mEW";
const REDIRECT_URI = "com.uniqbrowser://oauth/callback";
const GITHUB_TOKEN_URL = "https://github.com/login/oauth/access_token";

// Bumping the filter snapshot is a one-line change here plus a redeploy: the app only accepts
// rules from this host, verifies them against the SHA-256 the manifest reports, and keeps using
// the copy bundled in the APK until a verified download has been accepted by the engine.
const FILTER_COMMIT = "1108c61472dd5a29ae56388ee936048c4fe5a69f";
const FILTER_SNAPSHOT_DATE = "2026-11-22";
const FILTER_VERSION = 1;
const FILTER_BASE = `https://raw.githubusercontent.com/brave/adblock-rust/${FILTER_COMMIT}/data/brave`;
const FILTER_SOURCES = ["brave-main-list.txt", "brave-unbreak.txt", "coin-miners.txt"];
const FILTER_CACHE_SECONDS = 6 * 60 * 60;

async function fetchText(url) {
  const response = await fetch(url, {
    headers: { "User-Agent": "UniqBrowser-Filter-Proxy" },
  });
  if (!response.ok) {
    throw new Error(`Filter source returned ${response.status}`);
  }
  return await response.text();
}

async function sha256Hex(text) {
  const bytes = new TextEncoder().encode(text);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  const hex = [...new Uint8Array(digest)]
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
  return { hex, bytes: bytes.length };
}

async function buildRulesText() {
  const parts = await Promise.all(
    FILTER_SOURCES.map((name) => fetchText(`${FILTER_BASE}/${name}`))
  );
  return parts.join("\n");
}

function filterResponse(body, contentType) {
  return new Response(body, {
    status: 200,
    headers: {
      "Content-Type": contentType,
      "Cache-Control": `public, max-age=${FILTER_CACHE_SECONDS}`,
      "X-Content-Type-Options": "nosniff",
    },
  });
}

// Edge-cached for six hours: the upstream pin cannot change, so a cached copy is never stale.
async function cached(request, build) {
  const key = new Request(request.url, { method: "GET" });
  const hit = await caches.default.match(key);
  if (hit) return hit;
  const fresh = await build();
  if (fresh.status === 200) {
    try {
      await caches.default.put(key, fresh.clone());
    } catch {
      // A cache failure must not fail the download.
    }
  }
  return fresh;
}

async function handleFilters(request, url) {
  if (request.method !== "GET" && request.method !== "HEAD") {
    return jsonResponse({ error: "Method not allowed." }, 405);
  }
  try {
    if (url.pathname === "/filters/manifest.json") {
      return await cached(request, async () => {
        const [rules, resources] = await Promise.all([
          buildRulesText(),
          fetchText(`${FILTER_BASE}/brave-resources.json`),
        ]);
        const rulesHash = await sha256Hex(rules);
        const resourcesHash = await sha256Hex(resources);
        const body = {
          version: FILTER_VERSION,
          released: FILTER_SNAPSHOT_DATE,
          source: `brave/adblock-rust@${FILTER_COMMIT.slice(0, 7)}`,
          rules: {
            url: `${url.origin}/filters/filters.txt`,
            sha256: rulesHash.hex,
            bytes: rulesHash.bytes,
          },
          resources: {
            url: `${url.origin}/filters/brave-resources.json`,
            sha256: resourcesHash.hex,
            bytes: resourcesHash.bytes,
          },
        };
        return filterResponse(JSON.stringify(body), "application/json; charset=utf-8");
      });
    }
    if (url.pathname === "/filters/filters.txt") {
      return await cached(request, async () =>
        filterResponse(await buildRulesText(), "text/plain; charset=utf-8")
      );
    }
    if (url.pathname === "/filters/brave-resources.json") {
      return await cached(request, async () =>
        filterResponse(
          await fetchText(`${FILTER_BASE}/brave-resources.json`),
          "application/json; charset=utf-8"
        )
      );
    }
    return jsonResponse({ error: "Not found." }, 404);
  } catch {
    return jsonResponse({ error: "Filter source is unavailable." }, 503);
  }
}

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store, max-age=0",
      Pragma: "no-cache",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname.startsWith("/filters/")) {
      return await handleFilters(request, url);
    }

    if (url.pathname !== "/exchange") {
      return jsonResponse({ error: "Not found." }, 404);
    }
    if (request.method !== "POST") {
      return jsonResponse({ error: "Method not allowed." }, 405);
    }
    if (!request.headers.get("content-type")?.toLowerCase().includes("application/json")) {
      return jsonResponse({ error: "Expected a JSON request." }, 415);
    }
    if (!env.GITHUB_CLIENT_SECRET) {
      return jsonResponse({ error: "OAuth is not configured on the Worker." }, 503);
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return jsonResponse({ error: "Invalid JSON." }, 400);
    }
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return jsonResponse({ error: "Expected a JSON object." }, 400);
    }

    const code = typeof body.code === "string" ? body.code : "";
    const redirectUri = typeof body.redirect_uri === "string" ? body.redirect_uri : "";
    const verifier = typeof body.code_verifier === "string" ? body.code_verifier : "";

    if (!code || code.length > 2048) {
      return jsonResponse({ error: "Missing or invalid authorization code." }, 400);
    }
    if (redirectUri !== REDIRECT_URI) {
      return jsonResponse({ error: "Unexpected OAuth redirect URI." }, 400);
    }
    if (verifier.length < 43 || verifier.length > 128 || !/^[A-Za-z0-9._~-]+$/.test(verifier)) {
      return jsonResponse({ error: "Missing or invalid PKCE verifier." }, 400);
    }

    try {
      const githubResponse = await fetch(GITHUB_TOKEN_URL, {
        method: "POST",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/json",
          "User-Agent": "UniqBrowser-OAuth-Exchange",
        },
        body: JSON.stringify({
          client_id: CLIENT_ID,
          client_secret: env.GITHUB_CLIENT_SECRET,
          code,
          redirect_uri: REDIRECT_URI,
          code_verifier: verifier,
        }),
      });

      const result = await githubResponse.json().catch(() => ({}));
      if (!githubResponse.ok || typeof result.access_token !== "string" || !result.access_token) {
        const reason = typeof result.error_description === "string"
          ? result.error_description
          : typeof result.error === "string"
            ? result.error
            : "GitHub rejected the authorization code.";
        return jsonResponse({ error: reason }, 400);
      }

      return jsonResponse({ access_token: result.access_token });
    } catch {
      return jsonResponse({ error: "Could not reach GitHub. Try signing in again." }, 502);
    }
  },
};
