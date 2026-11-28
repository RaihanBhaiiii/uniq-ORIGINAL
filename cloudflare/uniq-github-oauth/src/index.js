const CLIENT_ID = "Ov23li6Z4OndP3Z85mEW";
const REDIRECT_URI = "com.uniqbrowser://oauth/callback";
const GITHUB_TOKEN_URL = "https://github.com/login/oauth/access_token";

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
