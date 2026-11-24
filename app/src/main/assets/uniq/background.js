const TYPE_ALIASES = {
  document: "main_frame",
  subdocument: "sub_frame",
  stylesheet: "stylesheet",
  script: "script",
  image: "image",
  font: "font",
  media: "media",
  object: "object",
  xmlhttprequest: "xmlhttprequest",
  websocket: "websocket",
  ping: "ping",
  other: "other"
};
const MAX_RULES = 16000;
let blockingEnabled = true;
let rulesReady = false;
let blockRules = new Map();
let exceptionRules = new Map();
let ruleCount = 0;
let webRequestReady = false;

const settingsReady = browser.runtime.sendNativeMessage("uniq", { type: "settings" })
  .then((settings) => {
    if (settings && typeof settings.blocking === "boolean") {
      blockingEnabled = settings.blocking;
    }
  })
  .catch(() => {});

function escapeRegex(value) {
  return value.replace(/[.+?${}()|[\]\\]/g, "\\$&");
}

function filterRegex(pattern) {
  let value = pattern;
  let prefix = "";
  let suffix = "";
  if (value.startsWith("||")) {
    value = value.slice(2);
    prefix = "^[a-z][a-z0-9+.-]*:\\/\\/(?:[^/?#]*\\.)?";
  } else if (value.startsWith("|")) {
    value = value.slice(1);
    prefix = "^";
  }
  if (value.endsWith("|")) {
    value = value.slice(0, -1);
    suffix = "$";
  }
  let source = "";
  for (const char of value) {
    if (char === "*") source += ".*";
    else if (char === "^") source += "(?:[^A-Za-z0-9_.%-]|$)";
    else source += escapeRegex(char);
  }
  try {
    return new RegExp(prefix + source + suffix, "i");
  } catch (_) {
    return null;
  }
}

function compileRule(line) {
  const exception = line.startsWith("@@");
  const rule = exception ? line.slice(2) : line;
  const separator = rule.indexOf("$");
  const pattern = separator < 0 ? rule : rule.slice(0, separator);
  const optionText = separator < 0 ? "" : rule.slice(separator + 1);
  if (!pattern.startsWith("||")) return null;
  const domain = pattern.slice(2).split(/[\/^*|]/, 1)[0].toLowerCase();
  if (!domain || !/^[a-z0-9.-]+$/.test(domain)) return null;
  const regex = filterRegex(pattern);
  if (!regex) return null;
  const options = optionText.split(",").filter(Boolean);
  const positiveTypes = new Set();
  const excludedTypes = new Set();
  const sourceDomains = [];
  let thirdParty = null;
  for (let option of options) {
    if (option.startsWith("domain=")) {
      sourceDomains.push(...option.slice(7).split("|"));
      continue;
    }
    if (option === "third-party") { thirdParty = true; continue; }
    if (option === "~third-party") { thirdParty = false; continue; }
    if (option.startsWith("~")) {
      const type = TYPE_ALIASES[option.slice(1)];
      if (type) excludedTypes.add(type);
    } else {
      const type = TYPE_ALIASES[option];
      if (type) positiveTypes.add(type);
    }
  }
  return { domain, regex, exception, positiveTypes, excludedTypes, sourceDomains, thirdParty };
}

function addRule(line) {
  const parsed = compileRule(line.trim());
  if (!parsed) return false;
  const target = parsed.exception ? exceptionRules : blockRules;
  const bucket = target.get(parsed.domain) || [];
  bucket.push(parsed);
  target.set(parsed.domain, bucket);
  ruleCount++;
  return true;
}

function candidateRules(map, hostname) {
  const result = [];
  const labels = hostname.toLowerCase().split(".");
  for (let i = 0; i < labels.length; i++) {
    const bucket = map.get(labels.slice(i).join("."));
    if (bucket) result.push(...bucket);
  }
  return result;
}

function ruleMatches(rule, details, url, sourceHost) {
  if (!rule.regex.test(url)) return false;
  if (rule.positiveTypes.size && !rule.positiveTypes.has(details.type)) return false;
  if (rule.excludedTypes.has(details.type)) return false;
  if (rule.thirdParty !== null && rule.thirdParty === (sourceHost === url.hostname)) return false;
  if (rule.sourceDomains.length) {
    let allowed = false;
    let excluded = false;
    for (const item of rule.sourceDomains) {
      if (!item) continue;
      if (item.startsWith("~")) {
        const domain = item.slice(1).toLowerCase();
        if (sourceHost === domain || sourceHost.endsWith("." + domain)) excluded = true;
      } else {
        const domain = item.toLowerCase();
        if (sourceHost === domain || sourceHost.endsWith("." + domain)) allowed = true;
      }
    }
    if (excluded || (!allowed && rule.sourceDomains.some((item) => item && !item.startsWith("~")))) return false;
  }
  return true;
}

function shouldBlock(details) {
  if (!blockingEnabled || !rulesReady || details.url.startsWith("resource:")) return false;
  let url;
  try { url = new URL(details.url); } catch (_) { return false; }
  if (url.protocol !== "http:" && url.protocol !== "https:") return false;
  let sourceHost = "";
  try {
    sourceHost = new URL(details.documentUrl || details.originUrl || "").hostname.toLowerCase();
  } catch (_) {}
  const exceptions = candidateRules(exceptionRules, url.hostname);
  if (exceptions.some((rule) => ruleMatches(rule, details, url, sourceHost))) return false;
  const rules = candidateRules(blockRules, url.hostname);
  return rules.some((rule) => ruleMatches(rule, details, url, sourceHost));
}

browser.runtime.onMessage.addListener((message) => {
  if (message && message.type === "uniq-config") {
    blockingEnabled = message.blocking === true;
  }
});

try {
  browser.webRequest.onBeforeRequest.addListener(
    (details) => {
      try { return shouldBlock(details) ? { cancel: true } : {}; }
      catch (_) { return {}; }
    },
    { urls: ["http://*/*", "https://*/*"] },
    ["blocking"]
  );
  webRequestReady = true;
} catch (error) {
  console.warn("Uniq network request blocking is unavailable", error);
}

(async () => {
  let filtersLoaded = false;
  try {
    await settingsReady;
    const response = await fetch("resource://android/assets/filters.txt");
    if (!response.ok) throw new Error("Bundled filter list unavailable");
    const text = await response.text();
    for (const line of text.split(/\r?\n/)) {
      if (!line || line.startsWith("!") || line.startsWith("[") || line.includes("##") || line.includes("#@#")) continue;
      if (addRule(line) && ruleCount >= MAX_RULES) break;
    }
    filtersLoaded = ruleCount > 0;
  } catch (error) {
    console.warn("Uniq network filter list could not be loaded", error);
  } finally {
    rulesReady = filtersLoaded && webRequestReady;
    browser.runtime.sendNativeMessage("uniq", {
      type: "filters-ready",
      ready: rulesReady,
      ruleCount
    }).catch(() => {});
  }
})();
