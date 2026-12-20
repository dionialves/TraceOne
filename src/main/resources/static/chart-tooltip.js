/* Shared presentation for chronological chart readings, independent of the renderer. */
(function (root) {
  'use strict';
  const zone = 'America/Sao_Paulo';
  const date = new Intl.DateTimeFormat('pt-BR', {
    timeZone: zone, day: '2-digit', month: '2-digit', year: 'numeric',
  });
  const time = seconds => new Intl.DateTimeFormat('pt-BR', {
    timeZone: zone, hour: '2-digit', minute: '2-digit', ...(seconds ? { second: '2-digit' } : {}),
    hourCycle: 'h23',
  });
  const minute = time(false), second = time(true);
  function heading(from, to, full = false) {
    const startDate = date.format(from);
    if (to == null || to === from) return startDate + ' · ' + second.format(from);
    const clock = to - from < 60000 || from % 60000 || to % 60000 ? second : minute;
    const endDate = date.format(to);
    return startDate + ' · ' + clock.format(from) + ' – ' +
      (full && startDate !== endDate ? endDate + ' · ' : '') + clock.format(to);
  }
  function measurementCount(metrics) {
    if (metrics?.totalPings != null) return metrics.totalPings;
    const keys = ['healthy', 'degraded', 'lost', 'errors'];
    return keys.some(key => metrics?.[key] != null)
      ? keys.reduce((total, key) => total + (metrics[key] || 0), 0) : null;
  }
  function create() {
    const card = document.createElement('div');
    card.className = 'chart-tooltip'; card.hidden = true;
    card.setAttribute('role', 'status');
    card.setAttribute('aria-live', 'polite');
    return card;
  }
  const previous = new WeakMap();
  function render(card, {from, to, count, partial, rows}) {
    const signature = JSON.stringify([from, to, count, partial, rows]);
    if (previous.get(card) === signature) { card.hidden = false; return; }
    previous.set(card, signature);
    const header = document.createElement('div'); header.className = 'chart-tooltip-header';
    const title = document.createElement('div'); title.className = 'chart-tooltip-time';
    const stamp = document.createElement('strong'); stamp.textContent = heading(from, to);
    // Keep both dates available to assistive technology when the interval spans days.
    stamp.setAttribute('aria-label', heading(from, to, true));
    title.append(stamp); header.append(title);
    if (count != null || partial) {
      const detail = document.createElement('div'); detail.className = 'chart-tooltip-detail';
      detail.textContent = [
        count == null ? null : Number(count).toLocaleString('pt-BR') + (count === 1 ? ' medição' : ' medições'),
        partial ? 'Intervalo parcial' : null,
      ].filter(Boolean).join(' · ');
      header.append(detail);
    }
    const list = document.createElement('div'); list.className = 'chart-tooltip-series';
    for (const {label, value, color} of rows) {
      const row = document.createElement('div'); row.className = 'chart-tooltip-row';
      const name = document.createElement('span'); name.className = 'chart-tooltip-label';
      name.style.color = color;
      const dot = document.createElement('span'); dot.className = 'chart-tooltip-dot';
      name.append(dot);
      const labelText = document.createElement('span'); labelText.textContent = label; name.append(labelText);
      const reading = document.createElement('strong'); reading.textContent = value;
      row.append(name, reading); list.append(row);
    }
    card.replaceChildren(header, list); card.hidden = false;
  }
  function position(card, x, y) {
    const bounds = card.getBoundingClientRect();
    const width = root.innerWidth, height = root.innerHeight;
    const left = x + 12 + bounds.width <= width - 8 ? x + 12 : x - bounds.width - 12;
    const top = y + 12 + bounds.height <= height - 8 ? y + 12 : y - bounds.height - 12;
    card.style.left = Math.max(8, Math.min(left, width - bounds.width - 8)) + 'px';
    card.style.top = Math.max(8, Math.min(top, height - bounds.height - 8)) + 'px';
  }
  root.ChartTooltip = {create, render, position, heading, measurementCount};
  if (typeof module !== 'undefined') module.exports = root.ChartTooltip;
})(typeof window !== 'undefined' ? window : globalThis);
