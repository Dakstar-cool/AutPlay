"use strict";

(() => {
  function mount() {
    const archive = document.getElementById("preservation");
    if (!archive?.querySelector(".archive-menu")) return;
    // The global POST handler uses fetch. Its redirect URL omits the fragment.
    const url = new URL(location.href);
    if (url.searchParams.has("archive_action")) {
      url.hash = url.searchParams.get("archive_action") === "source" ? "archive-services" : "preservation";
      url.searchParams.delete("archive_action");
      history.replaceState(null, "", url);
    }
    const filters = archive.querySelector(".archive-filters");
    filters.hidden = false;
    const inputs = [...filters.querySelectorAll("[data-archive-filter]")];
    const events = [...archive.querySelectorAll("[data-archive-change]")];
    const normalize = value => value.trim().normalize("NFC").toLocaleLowerCase();

    // Keep filters out of URLs and HTTP logs.
    function filter() {
      const active = inputs.filter(field => field.value).map(field =>
        [field.dataset.archiveFilter, normalize(field.value)]);
      let count = 0;
      for (const event of events) {
        event.hidden = !active.every(([key, value]) => key === "change" || key === "date"
          ? event.dataset[key] === value : normalize(event.dataset[key]).includes(value));
        if (!event.hidden) count++;
      }
      for (const empty of archive.querySelectorAll("[data-archive-empty]")) {
        empty.hidden = !!empty.parentElement.querySelector("[data-archive-change]:not([hidden])");
      }
      filters.querySelector("output span").textContent = String(count);
    }
    filters.addEventListener("input", filter);
    filters.querySelector("[data-archive-reset]").addEventListener("click", () => {
      for (const field of inputs) field.value = "";
      filter();
      inputs[0].focus();
    });
    filter();
    navigate();
  }

  function navigate() {
    const archive = document.getElementById("preservation");
    if (!archive?.querySelector(".archive-menu")) return;
    const target = document.getElementById(location.hash.slice(1));
    const selected = target?.closest("[data-archive-panel]") || document.getElementById("archive-overview");
    for (const panel of archive.querySelectorAll("[data-archive-panel]")) panel.hidden = panel !== selected;
    for (const link of archive.querySelectorAll(".archive-menu a")) {
      if (link.hash === "#" + selected.id) link.setAttribute("aria-current", "location");
      else link.removeAttribute("aria-current");
    }
    if (!target || !archive.contains(target)) return;
    if (target === selected || target === archive) {
      archive.scrollIntoView();
    } else {
      if (target instanceof HTMLDetailsElement) target.open = true;
      (target.querySelector("summary") || target).focus({preventScroll: true});
      target.scrollIntoView();
    }
  }

  mount();
  window.addEventListener("hashchange", navigate);
  new MutationObserver(mount).observe(document, {childList: true});
})();
