"use strict";

function applyAdminTheme(theme) {
  const light = theme === "light";
  document.documentElement.dataset.adminTheme = light ? "light" : "dark";
  const button = document.querySelector("[data-theme-toggle]");
  if (button instanceof HTMLButtonElement) {
    button.setAttribute("aria-pressed", String(light));
    button.hidden = false;
  }
}

function restoreAdminTheme() {
  let theme = "dark";
  try { theme = localStorage.getItem("autplay.admin.theme") || theme; } catch (_) { /* Optional preference. */ }
  applyAdminTheme(theme);
}

restoreAdminTheme();
document.addEventListener("click", (event) => {
  if (!(event.target instanceof Element) || !event.target.closest("[data-theme-toggle]")) return;
  const theme = document.documentElement.dataset.adminTheme === "light" ? "dark" : "light";
  applyAdminTheme(theme);
  try { localStorage.setItem("autplay.admin.theme", theme); } catch (_) { /* Optional preference. */ }
});

let invitationTimer;
function setInvitationVisibility(visible = false) {
  clearTimeout(invitationTimer);
  const input = document.getElementById("browser-invitation");
  const toggle = document.querySelector("[data-invitation-toggle]");
  if (!(input instanceof HTMLInputElement) || !(toggle instanceof HTMLButtonElement)) return;
  toggle.hidden = false;
  input.type = visible ? "text" : "password";
  toggle.textContent = visible ? toggle.dataset.hide : toggle.dataset.show;
  if (visible) invitationTimer = setTimeout(() => setInvitationVisibility(), 15000);
}

setInvitationVisibility();
document.addEventListener("click", (event) => {
  const toggle = event.target.closest?.("[data-invitation-toggle]");
  if (!toggle || toggle.form?.dataset.pending === "true") return;
  setInvitationVisibility(document.getElementById("browser-invitation")?.type === "password");
});
document.addEventListener("submit", () => setInvitationVisibility(), true);
document.addEventListener("visibilitychange", () => {
  if (document.hidden) setInvitationVisibility();
});
window.addEventListener("pagehide", () => setInvitationVisibility());
window.addEventListener("blur", () => setInvitationVisibility());

function syncBackupScheduleControls(root) {
  const mode = root.querySelector("#backup-schedule-mode");
  const automatic = root.querySelector("[data-backup-automatic-schedule]");
  if (!(mode instanceof HTMLSelectElement) || !(automatic instanceof HTMLElement)) return;
  automatic.hidden = mode.value !== "automatic";
  // The endpoint requires the complete schedule even for manual backups.
  const hour = automatic.querySelector("#backup-schedule-hour");
  if (automatic.hidden && hour && !hour.validity.valid) hour.value = hour.defaultValue;
}

syncBackupScheduleControls(document);
document.addEventListener("change", (event) => {
  if (event.target instanceof HTMLSelectElement && event.target.id === "backup-schedule-mode") {
    syncBackupScheduleControls(document);
  }
});

// CORS-mode fetch supplies the exact Origin even under Referrer-Policy: no-referrer.
// Delegate on document so server-rendered POST results keep working without inline scripts.
document.addEventListener("submit", async (event) => {
  const form = event.target;
  if (!(form instanceof HTMLFormElement) || form.method.toLowerCase() !== "post" || form.hasAttribute("data-passkey")) return;
  event.preventDefault();
  const submitter = event.submitter;
  const action = new URL(submitter?.hasAttribute("formaction") ? submitter.formAction : (form.getAttribute("action") || location.href), document.baseURI);
  if (action.origin !== location.origin || !action.pathname.startsWith("/admin/")) return;
  if (form.dataset.pending === "true") return;
  if (!form.noValidate && !submitter?.formNoValidate && !form.reportValidity()) return;
  form.dataset.pending = "true";
  const buttons = [...form.elements].filter((control) =>
    control.type === "submit" && !control.matches(":disabled"));
  const data = new FormData(form, event.submitter);
  const lookup = form.querySelector("[data-operation-lookup]");
  const restoreFocus = document.activeElement === event.submitter;
  buttons.forEach((button) => { button.disabled = true; });
  event.submitter?.setAttribute("aria-busy", "true");
  let status = form.querySelector("[data-form-status]");
  if (!status) {
    status = document.createElement("p");
    status.dataset.formStatus = "";
    status.setAttribute("role", "status");
    form.append(status);
  }
  status.textContent = "";
  // Keep the live region outside the busy control so assistive tech can announce it.
  const waiting = setTimeout(() => {
    status.textContent = document.body.dataset.actionPending;
  }, 350);
  try {
    const multipart = form.enctype === "multipart/form-data";
    const response = await fetch(action.href, {
      method: "POST", mode: "cors", credentials: "same-origin", redirect: "follow",
      ...(multipart ? {} : {headers: {"Content-Type": "application/x-www-form-urlencoded"}}),
      body: multipart ? data : new URLSearchParams([...data].map(([key, value]) => [key, String(value)])),
      signal: AbortSignal.timeout(30000),
    });
    const destination = new URL(response.url);
    if (destination.origin !== location.origin || !destination.pathname.startsWith("/admin/")) throw new Error("ADMIN_ACTION_FAILED");
    if (response.redirected) {
      status.textContent = "";
      location.assign(destination.href);
      return;
    }
    if (!response.headers.get("content-type")?.startsWith("text/html")) throw new Error("ADMIN_ACTION_FAILED");
    const result = new DOMParser().parseFromString(await response.text(), "text/html");
    document.replaceChild(document.importNode(result.documentElement, true), document.documentElement);
    restoreAdminTheme();
    setInvitationVisibility();
    syncBackupScheduleControls(document);
    document.getElementById("main")?.focus();
  } catch {
    status.textContent = form.dataset.error || document.body.dataset.actionError;
    if (lookup) {
      lookup.hidden = false;
      if (restoreFocus) lookup.focus({preventScroll: true});
    }
  } finally {
    clearTimeout(waiting);
    if (!lookup || lookup.hidden) {
      delete form.dataset.pending;
      buttons.forEach((button) => { button.disabled = false; });
    }
    event.submitter?.removeAttribute("aria-busy");
    if (restoreFocus && form.isConnected && document.activeElement === document.body) {
      event.submitter.focus({preventScroll: true});
    }
  }
});

// Follow only the submitted operation. A refresh never repeats the command.
const vaultPanel = document.querySelector("[data-vault-live]");
async function refreshVault() {
  if (!vaultPanel?.isConnected) return;
  if (!document.hidden) {
    try {
      const url = new URL(vaultPanel.dataset.vaultLive, location.href);
      if (url.origin !== location.origin || url.pathname !== "/admin/vault/integrity") throw new Error();
      const response = await fetch(url, {
        credentials: "same-origin", redirect: "error", cache: "no-store", signal: AbortSignal.timeout(10000),
      });
      if (!response.ok || !response.headers.get("content-type")?.startsWith("text/html")) throw new Error();
      const next = new DOMParser().parseFromString(await response.text(), "text/html").querySelector("[data-vault-result]");
      if (!next) throw new Error();
      if (!next.hasAttribute("data-vault-live")) {
        location.replace(url.href);
        return;
      }
      if (next.dataset.vaultLive !== vaultPanel.dataset.vaultLive) throw new Error();
      const current = vaultPanel.querySelector("[data-vault-progress]");
      const updated = next.querySelector("[data-vault-progress]");
      if (!current.isEqualNode(updated)) current.replaceWith(updated);
      if (!next.querySelector("[data-vault-stop]")) vaultPanel.querySelector("[data-vault-stop]")?.remove();
      vaultPanel.dataset.state = next.dataset.state;
    } catch {
      vaultPanel.querySelector("[data-vault-announcement]").textContent = vaultPanel.dataset.lost;
      return;
    }
  }
  setTimeout(refreshVault, 5000);
}
if (vaultPanel) setTimeout(refreshVault, 5000);

// A lost response only enables lookup of the original operation.
const servicePanel = document.querySelector("[data-service-live]");
async function refreshService() {
  if (!servicePanel?.isConnected) return;
  if (!document.hidden) {
    try {
      const url = new URL(servicePanel.dataset.serviceLive, location.href);
      if (url.origin !== location.origin || url.pathname !== location.pathname) throw new Error();
      const response = await fetch(url, {
        credentials: "same-origin", cache: "no-store", redirect: "error", signal: AbortSignal.timeout(12000),
      });
      if (!response.ok || !response.headers.get("content-type")?.startsWith("text/html")) throw new Error();
      const result = new DOMParser().parseFromString(await response.text(), "text/html").querySelector("[data-service-result]");
      if (!result) throw new Error();
      if (result.dataset.state !== "running") {
        location.replace(url.href);
        return;
      }
    } catch {
      servicePanel.querySelector("[data-service-announcement]").textContent = servicePanel.dataset.lost;
      return;
    }
  }
  setTimeout(refreshService, 5000);
}
if (servicePanel) setTimeout(refreshService, 5000);
