/* Refresh only authenticated health cards; expire readings after loss of contact. */
"use strict";
(() => {
  const grid = document.querySelector("[data-health-refresh]");
  if (!grid) return;
  const staleNotice = grid.parentElement.querySelector("[data-health-stale]");
  let stopped = false;
  let lastSuccess = performance.now();
  let expiration = null;
  let expiresAt = null;
  function scheduleExpiry() {
    clearTimeout(expiration);
    const card = grid.querySelector('[data-component="component_worker"]');
    const ttl = Number(card?.dataset.validFor);
    expiresAt = card?.hasAttribute("data-valid-for") && Number.isFinite(ttl)
      ? performance.now() + Math.max(0, ttl) * 1000 : null;
    if (expiresAt !== null) expiration = setTimeout(expire, Math.max(0, ttl) * 1000);
  }
  function expire() {
    const card = grid.querySelector('[data-component="component_worker"]');
    if (!card) return;
    const badge = card.querySelector(".pill");
    badge.textContent = grid.dataset.staleLabel;
    badge.className = "pill pill-warn";
    card.dataset.tone = "warn";
    card.querySelector(".health-detail").textContent = grid.dataset.staleDetail;
    card.querySelector(".health-metrics")?.remove();
  }
  async function refresh() {
    if (stopped) return;
    if (document.hidden) { setTimeout(refresh, 10000); return; }
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 4000);
    try {
      const result = await fetch(grid.dataset.healthRefresh, {
        credentials: "same-origin", cache: "no-store", signal: controller.signal,
      });
      if (result.redirected || result.status === 401 || result.status === 403) {
        expire();
        staleNotice.hidden = false;
        stopped = true;
        return;
      }
      if (!result.ok) throw new Error("health response unavailable");
      const documentValue = new DOMParser().parseFromString(await result.text(), "text/html");
      const currentCards = new Map([...grid.querySelectorAll("[data-component]")]
        .map((card) => [card.dataset.component, card]));
      const updated = [...documentValue.querySelectorAll("[data-component]")];
      const keys = new Set(updated.map((card) => card.dataset.component));
      if (updated.length !== currentCards.size || keys.size !== currentCards.size
          || updated.some((card) => !currentCards.has(card.dataset.component))) {
        throw new Error("health response unavailable");
      }
      for (const card of updated) {
        const current = currentCards.get(card.dataset.component);
        const currentDetails = current.querySelector("[data-queue-details]");
        const nextDetails = card.querySelector("[data-queue-details]");
        const focusedSummary = currentDetails?.querySelector("summary") === document.activeElement;
        if (!current.contains(document.activeElement) || (focusedSummary && nextDetails)) {
          if (currentDetails && nextDetails) nextDetails.open = currentDetails.open;
          current.replaceWith(card);
          if (focusedSummary) nextDetails?.querySelector("summary").focus({preventScroll: true});
        }
      }
      const currentTraffic = document.querySelector("[data-api-traffic]");
      const updatedTraffic = documentValue.querySelector("[data-api-traffic]");
      if (currentTraffic && updatedTraffic) {
        if (!currentTraffic.contains(document.activeElement) && !currentTraffic.querySelector("details[open]")) {
          currentTraffic.replaceWith(updatedTraffic);
        } else {
          // Keep the open table and keyboard focus while refreshing independent warnings.
          const alerts = currentTraffic.querySelector("[data-diagnostic-alerts]");
          const next = updatedTraffic.querySelector("[data-diagnostic-alerts]");
          if (alerts && next && !alerts.contains(document.activeElement) && !alerts.isEqualNode(next)) {
            alerts.replaceChildren(...next.childNodes);
          }
        }
      }
      staleNotice.hidden = true;
      lastSuccess = performance.now();
      scheduleExpiry();
    } catch (_) {
      if (performance.now() - lastSuccess >= 30000) {
        expire();
        staleNotice.hidden = false;
      }
    } finally {
      clearTimeout(timeout);
      if (!stopped) setTimeout(refresh, 10000);
    }
  }
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && expiresAt !== null && performance.now() >= expiresAt) expire();
  });
  window.addEventListener("pagehide", () => { stopped = true; clearTimeout(expiration); });
  scheduleExpiry();
  setTimeout(refresh, 10000);
})();
