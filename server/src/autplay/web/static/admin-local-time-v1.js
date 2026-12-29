"use strict";
(() => {
  const locale = document.documentElement.lang === "ru" ? "ru-RU" : "en-US";
  const options = {
    year: "numeric", month: "short", day: "numeric", hour: "2-digit",
    minute: "2-digit", hourCycle: "h23", timeZoneName: "short"
  };
  const minutes = new Intl.DateTimeFormat(locale, options);
  const seconds = new Intl.DateTimeFormat(locale, { ...options, second: "2-digit" });
  const dayKey = new Intl.DateTimeFormat("en-CA", { dateStyle: "short" });
  const dayLabel = new Intl.DateTimeFormat(locale, { dateStyle: "long" });

  function groupDownloadsByLocalDay(table) {
    const heading = table.querySelector("[data-local-day]").parentElement;
    const bodies = Array.from(table.tBodies);
    const rows = table.querySelectorAll("tr[data-download-entry]");
    const groups = new Map();
    table.dataset.localDaysApplied = "true";
    for (const row of rows) {
      const date = new Date(row.querySelector("time[data-local-time]").dateTime);
      const key = dayKey.format(date);
      if (!groups.has(key)) {
        const body = table.createTBody();
        const day = heading.cloneNode(true);
        day.querySelector("[data-local-day]").textContent = dayLabel.format(date);
        body.append(day);
        groups.set(key, body);
      }
      groups.get(key).append(row);
    }
    for (const body of bodies) body.remove();
  }

  function localize(root) {
    const nodes = root.querySelectorAll("time[data-local-time]");
    for (const node of nodes) {
      const instant = node.getAttribute("datetime");
      if (!instant || node.dataset.renderedInstant === instant) continue;
      const date = new Date(instant);
      if (!Number.isFinite(date.getTime())) continue;
      node.dataset.renderedInstant = instant;
      node.textContent = (node.dataset.localTime === "seconds" ? seconds : minutes).format(date);
    }
    for (const table of root.querySelectorAll("table[data-local-days]:not([data-local-days-applied])")) {
      groupDownloadsByLocalDay(table);
    }
  }
  localize(document);
  new MutationObserver(() => localize(document)).observe(document.body, {
    childList: true, subtree: true, attributes: true, attributeFilter: ["datetime"]
  });
})();
