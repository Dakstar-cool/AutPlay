"use strict";

(() => {
  let dispose = () => {};

  function mount() {
    dispose();
    const card = document.getElementById("game-mode");
    if (!card) return;

    const text = card.dataset;
    const find = (selector) => card.querySelector(selector);
    const form = find("form");
    const button = find("[type=submit]");
    const presets = find("[data-presets]");
    const custom = form.elements.namedItem("minutes");
    const operation = form.elements.namedItem("operation_id");
    const feedback = find("[data-feedback]");
    const refresh = find("[data-refresh]");
    const clock = find("[role=timer]");
    const page = card.closest(".acquisition-page");
    const liveControl = page.querySelector("[data-live-control]");
    const liveToggle = liveControl.querySelector("button");
    const paused = page.querySelector("[data-refresh-paused]");
    let live = liveToggle.dataset.active === "true";
    let state = JSON.parse(text.state);
    let ends = Date.now() + state.remaining_ms;
    let sending = false;
    let expected = null;
    let stale = false;
    let restoreFocus = false;
    let polling = null;
    let disposed = false;
    let timer;
    let liveTimer;

    function announce(value, error = false) {
      feedback.classList.toggle("is-error", error);
      if (feedback.textContent !== value) feedback.textContent = value;
    }

    function tick() {
      if (!state.available || state.remaining_ms <= 0 || stale) return;
      const seconds = Math.max(0, Math.ceil((ends - Date.now()) / 1000));
      clock.textContent = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
        .map(n => String(n).padStart(2, "0")).join(":");
      if (seconds === 0 && !sending && !polling && !document.hidden) {
        button.disabled = true;
        read();
      }
    }

    function draw() {
      const available = !stale && state.available;
      const active = available && state.remaining_ms > 0;
      const pending = sending || state.pending || expected !== null;
      const badge = available ? (active ? text.on : text.off) : text.unavailable;
      if (find("[data-badge]").textContent !== badge) find("[data-badge]").textContent = badge;
      card.classList.toggle("is-active", active);
      find("[data-summary]").textContent = stale ? text.stale :
        !available ? text.none : active ? text.limited : text.info;
      find("[data-rate]").textContent = !available ? "" : active ? text.restore :
        state.base_kib_s === 2048 ? text.night : text.day;
      form.hidden = !available;
      refresh.hidden = available;
      find("[data-duration]").hidden = active;
      find("[data-custom]").hidden = active || presets.value !== "custom";
      find(".game-clock").hidden = !active;
      presets.disabled = pending || active;
      custom.disabled = pending || active || presets.value !== "custom";
      operation.value = state.operation_id;
      button.textContent = active ? text.stop : text.start;
      button.classList.toggle("secondary", active);
      button.disabled = pending || !available;
      button.setAttribute("aria-busy", String(pending));
      if (!pending && restoreFocus) {
        if (document.activeElement === document.body || card.contains(document.activeElement)) {
          (available ? button : refresh).focus({preventScroll: true});
        }
        restoreFocus = false;
      }
    }

    function schedule(delay) {
      clearTimeout(timer);
      if (!disposed && !document.hidden) timer = setTimeout(read, delay);
    }

    function update(value) {
      if (typeof value.available !== "boolean" || typeof value.pending !== "boolean" ||
          !Number.isInteger(value.remaining_ms) || value.remaining_ms < 0 ||
          value.remaining_ms > 86400000 || typeof value.operation_id !== "string" ||
          (value.available && ![1024, 2048].includes(value.base_kib_s))) throw new Error();
      const pendingBefore = state.pending;
      state = value;
      ends = Date.now() + state.remaining_ms;
      stale = false;
      if (expected && state.last_operation_id === expected.id && !state.pending) {
        expected = null;
        const ok = state.result === "applied";
        announce(ok ? "" : text.error, !ok);
      } else if (expected && Date.now() > expected.deadline) {
        expected = null;
        announce(text.unconfirmed, true);
      } else if (state.pending) {
        announce(text.pending);
      } else if (pendingBefore && !expected) {
        const failed = state.result === "rejected";
        announce(failed ? text.error : "", failed);
      }
      draw();
      tick();
      schedule(state.pending || expected ? 1800 : 15000);
    }

    async function read() {
      if (sending || polling || !card.isConnected) return;
      clearTimeout(timer);
      const controller = new AbortController();
      polling = controller;
      refresh.disabled = true;
      try {
        const response = await fetch(form.action, {
          credentials: "same-origin", mode: "same-origin", cache: "no-store", redirect: "error",
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(8000)]),
        });
        if (response.status === 401 || response.status === 403) {
          stale = true;
          draw();
          announce(text.signin, true);
          return;
        }
        if (!response.ok) throw new Error();
        const value = await response.json();
        if (!controller.signal.aborted) update(value);
      } catch {
        if (controller.signal.aborted) return;
        stale = true;
        draw();
        schedule(10000);
      } finally {
        if (polling === controller) polling = null;
        refresh.disabled = false;
      }
    }

    // The global admin handler expects HTML. Only this form consumes a JSON receipt.
    form.addEventListener("submit", async event => {
      event.preventDefault();
      event.stopPropagation();
      if (button.disabled || sending || !form.reportValidity()) return;
      const active = state.remaining_ms > 0;
      const id = operation.value;
      const data = new URLSearchParams({
        csrf_token: form.elements.namedItem("csrf_token").value,
        operation_id: id, action: active ? "resume" : "game",
      });
      if (!active) data.set("minutes", presets.value === "custom" ? String(custom.valueAsNumber) : presets.value);
      clearTimeout(timer);
      polling?.abort();
      sending = true;
      restoreFocus = true;
      announce("");
      draw();
      const waiting = setTimeout(() => announce(document.body.dataset.actionPending), 350);
      try {
        const response = await fetch(form.action, {
          method: "POST", mode: "cors", credentials: "same-origin", redirect: "error",
          body: data, signal: AbortSignal.timeout(10000),
        });
        if (disposed) return;
        if (response.status !== 202) {
          if (response.status >= 500) throw new Error();
          announce(response.status === 409 ? text.conflict : document.body.dataset.actionError, true);
          stale = true;
          schedule(100);
          return;
        }
        expected = {id, deadline: Date.now() + 35000};
        update(await response.json());
      } catch {
        // A lost response may follow a successful write. Reconcile only with GET.
        expected = {id, deadline: Date.now() + 35000};
        announce(text.uncertain, true);
        schedule(100);
      } finally {
        clearTimeout(waiting);
        sending = false;
        draw();
      }
    });

    presets.addEventListener("change", () => {
      draw();
      if (!custom.disabled) custom.focus();
    });
    refresh.addEventListener("click", read);
    function visible() {
      if (document.hidden) clearTimeout(timer);
      else read();
    }
    function editing() {
      // Include unfocused drafts, selected files and changes in collapsed queue settings.
      if (page.querySelector("form:focus-within, form[data-pending], .acquisition-results")) return true;
      return [...page.querySelectorAll("input:not([type=hidden]), textarea, select")].some(field => {
        if (field.type === "checkbox") return field.checked;
        if (field instanceof HTMLSelectElement) return !field.selectedOptions[0]?.defaultSelected;
        return field.value !== "" || field.defaultValue !== "";
      });
    }
    function liveRefresh() {
      const dirty = editing();
      paused.hidden = !dirty;
      if (document.hidden || sending || expected || state.pending || card.contains(document.activeElement) || dirty) {
        liveTimer = setTimeout(liveRefresh, 10000);
      } else {
        location.replace(page.dataset.refreshUrl);
      }
    }
    liveControl.hidden = false;
    liveToggle.addEventListener("click", () => {
      live = !live;
      clearTimeout(liveTimer);
      liveToggle.textContent = live ? liveToggle.dataset.stop : liveToggle.dataset.start;
      paused.hidden = !live || !editing();
      const url = new URL(location.href);
      if (live) {
        url.searchParams.set("live", "1");
        liveTimer = setTimeout(liveRefresh, 10000);
      } else {
        url.searchParams.delete("live");
      }
      history.replaceState(null, "", url);
    });
    document.addEventListener("visibilitychange", visible);
    if (live) liveTimer = setTimeout(liveRefresh, 10000);
    const interval = setInterval(tick, 1000);
    update(state);
    dispose = () => {
      disposed = true;
      polling?.abort();
      clearTimeout(timer);
      clearTimeout(liveTimer);
      clearInterval(interval);
      document.removeEventListener("visibilitychange", visible);
    };
  }

  mount();
  // Search actions may replace the document element without a navigation.
  new MutationObserver(mount).observe(document, {childList: true});
})();
