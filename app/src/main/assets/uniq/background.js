// Uniq Browser integration.
//
// Every blocking decision comes from the Brave adblock-rust engine running inside the app
// (native-adblock), reached over native messaging. This file only bridges Gecko's webRequest
// API to that engine, so the list never has to be parsed twice and nothing here depends on
// reading bundled asset files.

const NATIVE_APP = "uniq";

// Gecko's webRequest resource types mapped to the names adblock-rust understands.
const REQUEST_TYPES = {
  main_frame: "document",
  sub_frame: "subdocument",
  stylesheet: "stylesheet",
  script: "script",
  image: "image",
  font: "font",
  media: "media",
  object: "object",
  object_subrequest: "object_subrequest",
  xmlhttprequest: "xhr",
  websocket: "websocket",
  ping: "ping",
  csp_report: "csp_report",
  other: "other"
};

const MAX_CACHED_DECISIONS = 4000;
const decisions = new Map();
let webRequestReady = false;
let nativeReady = false;

function nativeType(type) {
  return REQUEST_TYPES[type] || "other";
}

function documentOrigin(details) {
  try {
    return new URL(details.documentUrl || details.originUrl || "").origin;
  } catch (_) {
    return "";
  }
}

function cacheKey(details, type) {
  return type + " " + documentOrigin(details) + " " + details.url;
}

function remember(key, blocked) {
  if (decisions.size >= MAX_CACHED_DECISIONS) decisions.clear();
  decisions.set(key, blocked);
  return blocked;
}

// Asking the app on every hit is fast, but ad and tracker endpoints repeat within a page, so
// the same decision is reused instead of crossing the native bridge again.
function decide(details) {
  const type = nativeType(details.type);
  const key = cacheKey(details, type);
  const cached = decisions.get(key);
  if (cached !== undefined) return Promise.resolve(cached);
  return browser.runtime
    .sendNativeMessage(NATIVE_APP, {
      type: "block",
      url: details.url,
      documentUrl: details.documentUrl || details.originUrl || "",
      requestType: type,
      method: details.method || "GET"
    })
    .then((response) => remember(key, !!(response && response.block === true)))
    .catch(() => false);
}

try {
  browser.webRequest.onBeforeRequest.addListener(
    (details) => {
      // Blocking listeners can resolve asynchronously in Gecko, so the app decides and the
      // request is cancelled only when the filter engine says so.
      if (!/^https?:/i.test(details.url)) return {};
      return decide(details).then((blocked) => (blocked ? { cancel: true } : {}));
    },
    { urls: ["http://*/*", "https://*/*"] },
    ["blocking"]
  );
  webRequestReady = true;
} catch (error) {
  console.error("Uniq could not register request blocking", error);
}

function reportReady() {
  browser.runtime
    .sendNativeMessage(NATIVE_APP, {
      type: "filters-ready",
      ready: webRequestReady && nativeReady,
      reason: webRequestReady ? (nativeReady ? "ready" : "engine-not-ready") : "webrequest-unavailable"
    })
    .catch(() => {});
}

// The app registers its message delegate right after installing this extension, so the first
// settings request can land before anyone answers. Retry instead of giving up on startup.
async function loadSettings() {
  for (let attempt = 0; attempt < 10; attempt++) {
    try {
      const settings = await browser.runtime.sendNativeMessage(NATIVE_APP, { type: "settings" });
      if (settings && typeof settings === "object") {
        nativeReady = settings.ready === true;
        return;
      }
    } catch (_) {}
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
}

loadSettings().then(reportReady);
