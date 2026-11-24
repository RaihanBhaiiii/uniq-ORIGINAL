(() => {
  const nativeApp = "uniq";
  const bridgeMarker = "__uniqBrowserBridge";

  // The main-world script posts only browser actions to this isolated content script.
  window.addEventListener("message", (event) => {
    if (event.source !== window) return;
    const data = event.data;
    if (!data || data[bridgeMarker] !== true || typeof data.type !== "string") return;
    browser.runtime.sendNativeMessage(nativeApp, data).catch(() => {});
  });

  browser.runtime.sendNativeMessage(nativeApp, {
    type: "page",
    url: location.href
  }).then((response) => {
    if (!response) return;
    browser.runtime.sendMessage({
      type: "uniq-config",
      blocking: response.blocking === true
    }).catch(() => {});
    if (typeof response.script !== "string" || response.script.length === 0) return;

    // GeckoView content scripts run in an isolated world. Firefox's wrappedJSObject
    // exposes the page global so browser shims and userscripts run with page semantics.
    try {
      window.wrappedJSObject.eval(response.script);
    } catch (error) {
      console.warn("Uniq page integration could not be injected", error);
    }
  }).catch(() => {});
})();
