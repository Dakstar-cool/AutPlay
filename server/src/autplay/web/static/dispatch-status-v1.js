/* Never replace forms or claim that old quotas are still in effect. */
"use strict";
(() => {
  const box = document.querySelector("[data-dispatch-refresh]");
  if (!box) return;
  const notice = box.querySelector("[data-dispatch-notice]");
  const panel = box.querySelector("[data-dispatch-readings]");
  let expiry, poll;
  let active;
  let stopped = false;

  function clear(message = box.dataset.stale) {
    clearTimeout(expiry);
    panel.replaceChildren();
    notice.textContent = message;
    notice.hidden = false;
  }

  function display(root, started) {
    const ttl = Number(root?.dataset.dispatchTtl);
    const remaining = ttl - (performance.now() - started);
    if (!Number.isFinite(ttl) || ttl > 15000 || remaining <= 0) {
      clear();
      return;
    }
    clearTimeout(expiry);
    if (!panel.contains(root)) panel.replaceChildren(root);
    notice.hidden = true;
    expiry = setTimeout(clear, remaining);
  }

  async function refresh() {
    clearTimeout(poll);
    if (stopped || active || document.hidden || !box.isConnected) return;
    const controller = new AbortController();
    active = controller;
    const timeout = setTimeout(() => controller.abort(), 4000);
    const started = performance.now();
    try {
      const result = await fetch(box.dataset.dispatchRefresh, {
        signal: controller.signal, credentials: "same-origin", cache: "no-store",
        mode: "same-origin", redirect: "manual",
      });
      if (result.type === "opaqueredirect" || result.status === 401 || result.status === 403) {
        clear(box.dataset.reopen);
        stopped = true;
        return;
      }
      if (!result.ok || !result.headers.get("Content-Type")?.startsWith("text/html")) {
        throw new Error("dispatch unavailable");
      }
      const next = new DOMParser().parseFromString(await result.text(), "text/html");
      if (active !== controller || document.hidden || !box.isConnected) return;
      display(next.querySelector("[data-dispatch-ttl]"), started);
    } catch {
      if (active === controller) clear();
    } finally {
      clearTimeout(timeout);
      if (active === controller) {
        active = undefined;
        if (!stopped && !document.hidden) poll = setTimeout(refresh, 5000);
      }
    }
  }

  function pause() {
    clearTimeout(poll);
    active?.abort();
    active = undefined;
    clear();
  }
  document.addEventListener("visibilitychange", () => document.hidden ? pause() : refresh());
  window.addEventListener("pagehide", pause);
  window.addEventListener("pageshow", event => { if (event.persisted) refresh(); });
  const start = performance.getEntriesByType("navigation")[0]?.requestStart ?? 0;
  display(panel.querySelector("[data-dispatch-ttl]"), start);
  poll = setTimeout(refresh, 5000);
})();
