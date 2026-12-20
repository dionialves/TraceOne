/* Shared SVG renderer: counts determine percentages; absent observations remain gaps. */
(function (root) {
  'use strict';
  const tooltips = typeof module !== 'undefined' ? require('./chart-tooltip.js') : root.ChartTooltip;
  const NS = 'http://www.w3.org/2000/svg';
  const colors = { technical: '#00D1FF', operational: '#14B8A6' };
  function aggregate(report, minutes) {
    if (report.grouping) return report.series.map(p => ({...p, ...p.metrics,
      totalPings: tooltips.measurementCount(p.metrics)}));
    const step = minutes * 60000, buckets = new Map();
    for (let at = Math.floor(report.from / step) * step; at < report.to; at += step)
      buckets.set(at, { from: Math.max(at, report.from), to: Math.min(at + step, report.to), healthy: 0, degraded: 0, lost: 0, totalPings: 0 });
    for (const point of report.series) {
      const bucket = buckets.get(Math.floor(point.from / step) * step);
      if (!bucket) continue;
      for (const key of ['healthy', 'degraded', 'lost']) bucket[key] += point.metrics[key] || 0;
      bucket.totalPings += tooltips.measurementCount(point.metrics) ?? 0;
    }
    return [...buckets.values()].map(b => {
      const total = b.healthy + b.degraded + b.lost;
      return {...b, technical: total ? 100 * (b.healthy + b.degraded) / total : null,
        operational: total ? 100 * b.healthy / total : null};
    });
  }
  function paths(points, key, x, y, baseline) {
    let line = '', area = '', segment = [];
    function flush() {
      if (!segment.length) return;
      // A single observed bucket still spans a visible interval (no interpolation across gaps).
      if (segment.length === 1) { const [px, py, start, end] = segment[0]; segment = [[start, py], [end, py]]; }
      const path = segment.map(([px, py], i) => {
        if (!i) return `M${px},${py}`;
        const [previousX, previousY] = segment[i - 1];
        // Horizontal tangents round each measurement without overshooting peaks or zero.
        const handle = (px - previousX) / 3;
        return `C${previousX + handle},${previousY} ${px - handle},${py} ${px},${py}`;
      }).join(' ');
      line += path + ' ';
      area += `${path} L${segment.at(-1)[0]},${baseline} L${segment[0][0]},${baseline} Z `;
      segment = [];
    }
    for (const p of points) {
      if (p[key] == null) flush();
      else segment.push([x((p.from + p.to) / 2), y(p[key]), x(p.from), x(p.to)]);
    }
    flush(); return {line, area};
  }
  // Shade the complement of the observed bucket intervals on the report's time axis.
  function missingArea(points, keys, from, to, x, top, bottom) {
    let cursor = from, area = '';
    const band = (start, end) => `M${x(start)},${top}H${x(end)}V${bottom}H${x(start)}Z `;
    for (const point of points) {
      if (!keys.some(key => point[key] != null)) continue;
      if (point.from > cursor) area += band(cursor, point.from);
      cursor = Math.max(cursor, point.to);
    }
    if (cursor < to) area += band(cursor, to);
    return area;
  }
  class RangeBrush {
    constructor(commit) {
      this.date = new Intl.DateTimeFormat('pt-BR', {
        timeZone: 'America/Sao_Paulo', day: '2-digit', month: '2-digit',
        hour: '2-digit', minute: '2-digit'
      });
      this.commit = commit;
      this.bands = new Map();
    }

    attach(container, svg, report, bounds, hide) {
      const {left, right, top, bottom} = bounds;
      const x = (at) => left + (at - report.from) / (report.to - report.from) * (right - left);
      const band = document.createElementNS(NS, 'rect');
      band.setAttribute('class', 'availability-range-brush');
      band.setAttribute('y', top);
      band.setAttribute('height', bottom - top);
      band.setAttribute('visibility', 'hidden');
      const label = document.createElementNS(NS, 'text');
      label.setAttribute('class', 'availability-range-brush-label');
      label.setAttribute('x', (left + right) / 2);
      label.setAttribute('y', top + 16);
      svg.append(band, label);
      svg.classList.add('availability-brush-target');
      this.bands.set(container, {band, label, x, report, hide});

      const position = (event) => {
        const point = new DOMPoint(event.clientX, event.clientY).matrixTransform(svg.getScreenCTM().inverse());
        return point;
      };
      const toTime = (px) => Math.min(report.to, Math.max(report.from, Math.round(
        (report.from + (px - left) / (right - left) * (report.to - report.from)) / 60000) * 60000));
      const active = (event) => this.drag?.svg === svg && this.drag.id === event.pointerId;
      svg.addEventListener('pointerdown', (event) => {
        if (this.drag || !event.isPrimary || event.button !== 0 || event.pointerType === 'touch') return;
        const {x: px, y: py} = position(event);
        if (px < left || px > right || py < top || py > bottom) return;
        this.drag = {svg, id: event.pointerId, start: toTime(px), clientX: event.clientX};
        svg.setPointerCapture(event.pointerId);
      });
      const range = (event) => [this.drag.start, toTime(position(event).x)].sort((a, b) => a - b);
      svg.addEventListener('pointermove', (event) => {
        if (!active(event) || Math.abs(event.clientX - this.drag.clientX) < 5 && !this.drag.moved) return;
        this.drag.moved = true;
        event.stopImmediatePropagation();
        this.paint(range(event));
      }, true);
      svg.addEventListener('pointerup', (event) => {
        if (!active(event)) return;
        const selected = this.drag.moved ? range(event) : null;
        this.cancel();
        if (selected && selected[0] < selected[1]) this.commit(...selected);
      });
      for (const type of ['pointercancel', 'lostpointercapture']) {
        svg.addEventListener(type, (event) => { if (active(event)) this.cancel(); });
      }
      svg.addEventListener('keydown', (event) => {
        if (event.key === 'Escape' && this.drag?.svg === svg) {
          event.stopPropagation();
          this.cancel();
        }
      });
    }

    paint(range) {
      for (const {band, label, x, report, hide} of this.bands.values()) {
        if (!band.isConnected) continue;
        const from = range && Math.max(report.from, range[0]);
        const to = range && Math.min(report.to, range[1]);
        if (range && from < to) {
          hide();
          band.setAttribute('x', x(from));
          band.setAttribute('width', x(to) - x(from));
          band.setAttribute('visibility', 'visible');
          label.textContent = this.date.format(from) + ' – ' + this.date.format(to);
        } else {
          band.setAttribute('visibility', 'hidden');
          label.textContent = '';
        }
      }
    }

    cancel() {
      if (!this.drag) return;
      const {svg, id} = this.drag;
      this.drag = null;
      if (svg.hasPointerCapture(id)) svg.releasePointerCapture(id);
      this.paint(null);
    }
  }
  class Chart {
    constructor(container, select) {
      this.container = container; this.select = select; this.report = null; this.index = null;
      select?.addEventListener('change', () => { this.index = null; this.selection = null; this.draw(); });
      this.observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(() => {
        const width = Math.round(container.getBoundingClientRect().width);
        if (this.report && !this.brush?.drag && width !== this.width) this.draw();
      });
      this.observer?.observe(container);
    }
    update(report) {
      if (this.report === report || (report.version && this.report?.version === report.version)) return;
      this.report = report; this.draw();
    }
    clear() { this.report = null; this.index = null; this.selection = null; this.container.replaceChildren(); }
    draw() {
      if (!this.report) return;
      if (this.report.evaluatedAt == null) { this.container.replaceChildren(); return; }
      const report = this.report, container = this.container;
      const points = aggregate(report, Number(this.select?.value) || 1);
      this.width = Math.round(container.getBoundingClientRect().width);
      const width = Math.max(220, this.width), height = this.expanded ? Math.max(300, window.innerHeight - 200) : this.height || (width < 500 ? 300 : 360);
      const left = 46, right = width - 12, top = 20, bottom = height - 46;
      const x = at => left + (at - report.from) / Math.max(1, report.to - report.from) * (right - left);
      const y = value => bottom - value / 100 * (bottom - top);
      const svg = document.createElementNS(NS, 'svg');
      svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
      svg.setAttribute('tabindex', '0'); svg.setAttribute('role', 'group');
      svg.setAttribute('aria-label', 'Disponibilidade ao longo do tempo. Use as setas para consultar os intervalos e Escape para fechar.');
      const node = (tag, attrs, text, parent = svg) => {
        const el = document.createElementNS(NS, tag);
        Object.entries(attrs).forEach(([key, value]) => el.setAttribute(key, value));
        if (text) el.textContent = text;
        parent.append(el); return el;
      };
      if (this.shadeMissing) {
        node('path', { d:missingArea(points, ['technical', 'operational'], report.from, report.to, x, top, bottom), class:'missing-band' });
      }
      const defs = node('defs', {});
      const gradient = node('linearGradient', {id: 'availability-operational-fill', x1: '0', y1: '0', x2: '0', y2: '1'}, null, defs);
      node('stop', {offset: '0%', 'stop-color': colors.operational, 'stop-opacity': '.32'}, null, gradient);
      node('stop', {offset: '100%', 'stop-color': colors.operational, 'stop-opacity': '0'}, null, gradient);
      for (const value of [0, 25, 50, 75, 100]) {
        node('line', {x1: left, x2: right, y1: y(value), y2: y(value), class: 'availability-gridline'});
        node('text', {x: left - 10, y: y(value) + 4, 'text-anchor': 'end', class: 'availability-axis'}, value + '%');
      }
      const count = Math.max(2, Math.min(8, Math.floor((right - left) / 125) + 1, Math.floor((report.to - report.from) / 60000) + 1));
      const longRange = report.to - report.from > 2 * 86400000;
      const monthly = report.grouping === 'Mensal';
      const tickFormat = new Intl.DateTimeFormat('pt-BR', {timeZone:'America/Sao_Paulo',
        ...(monthly ? {month:'short',year:'numeric'} : longRange ? {day:'2-digit',month:'2-digit'}
          : {day:'2-digit',month:'2-digit',hour:'2-digit',minute:'2-digit'})});
      for (let i = 0; i < count; i++) {
        const at = report.from + (report.to - report.from) * i / (count - 1);
        node('line', {x1: x(at), x2: x(at), y1: top, y2: bottom, class: 'availability-gridline', 'stroke-dasharray': '3 5'});
        const label = node('text', {x: x(at), y: height - 23, 'text-anchor': i === 0 ? 'start' : i === count - 1 ? 'end' : 'middle', class: 'availability-axis'}, width >= 400 || longRange ? tickFormat.format(at) : '');
        if (width < 400 && !longRange) {
          node('tspan', {x:x(at), dy:0}, new Date(at).toLocaleDateString('pt-BR', {day:'2-digit',month:'2-digit',timeZone:'America/Sao_Paulo'}), label);
          node('tspan', {x:x(at), dy:14}, new Date(at).toLocaleTimeString('pt-BR', {hour:'2-digit',minute:'2-digit',timeZone:'America/Sao_Paulo'}), label);
        }
      }
      const operational = paths(points, 'operational', x, y, bottom);
      if (this.mode === 'bars') {
        // One SVG path per series keeps the DOM bounded even with thousands of intervals.
        for (const key of ['operational', 'technical']) {
          let bars = '';
          for (const p of points) {
            if (p[key] == null) continue;
            const band = x(p.to) - x(p.from), w = band * .38;
            const start = x(p.from) + band * (key === 'technical' ? .53 : .07);
            bars += `M${start},${bottom}V${y(p[key])}h${w}V${bottom}Z `;
          }
          node('path', {d: bars, fill: colors[key], 'fill-opacity': '.8'});
        }
      } else {
        node('path', {d: operational.area, fill: 'url(#availability-operational-fill)', stroke: 'none'});
        for (const key of ['operational', 'technical']) {
          node('path', {d: key === 'operational' ? operational.line : paths(points, key, x, y, bottom).line,
            fill: 'none', stroke: colors[key], 'stroke-width': 2, 'stroke-linejoin': 'round', 'stroke-linecap': 'round'});
        }
      }
      const focus = node('g', {visibility: 'hidden', 'pointer-events': 'none'});
      const guide = node('line', {y1: top, y2: bottom, stroke: '#cbd5e1', 'stroke-dasharray': '4 5'}, null, focus);
      const dots = {};
      for (const key of ['technical', 'operational']) dots[key] = node('circle', {r: 4.5, fill: colors[key], stroke: '#e2e8f0', 'stroke-width': 1.5}, null, focus);
      const tooltip = tooltips.create();
      container.replaceChildren(svg, tooltip);
      const hide = () => { focus.setAttribute('visibility', 'hidden'); tooltip.hidden = true; this.index = null; this.selection = null; };
      const show = (index, px, py) => {
        const p = points[index]; if (!p) return;
        this.index = index; this.selection = {at: p.from, px, py};
        const at = x((p.from + p.to) / 2);
        guide.setAttribute('x1', at); guide.setAttribute('x2', at); focus.setAttribute('visibility', 'visible');
        tooltips.render(tooltip, {
          from: p.from, to: p.to, count: p.totalPings, partial: p.partial,
          rows: [['technical', 'Técnica'], ['operational', 'Operacional']].map(([key, label]) => ({
            label, color: colors[key], value: p[key] == null ? 'Sem dados'
              : p[key].toLocaleString('pt-BR', {minimumFractionDigits: 2, maximumFractionDigits: 2}) + '%',
          })),
        });
        for (const key of ['technical', 'operational']) {
          dots[key].setAttribute('visibility', p[key] == null ? 'hidden' : 'visible');
          dots[key].setAttribute('cx', at); dots[key].setAttribute('cy', y(p[key] || 0));
        }
        const bounds = svg.getBoundingClientRect();
        tooltips.position(tooltip, bounds.left + (px ?? at / width * bounds.width),
          bounds.top + (py ?? 30));
      };
      const move = event => {
        const rect = svg.getBoundingClientRect(), px = (event.clientX - rect.left) / rect.width * width;
        const py = (event.clientY - rect.top) / rect.height * height;
        if (px < left || px > right || py < top || py > bottom) { hide(); return; }
        const at = report.from + (px - left) / (right - left) * (report.to - report.from);
        let lo = 0, hi = points.length - 1;
        while (lo < hi) { const mid = (lo + hi) >> 1; if (points[mid].to <= at) lo = mid + 1; else hi = mid; }
        show(lo, event.clientX - rect.left, event.clientY - rect.top);
      };
      svg.addEventListener('pointermove', move); svg.addEventListener('pointerdown', move);
      svg.addEventListener('pointerleave', hide); svg.addEventListener('pointercancel', hide);
      svg.addEventListener('blur', hide);
      svg.addEventListener('keydown', event => {
        if (event.key === 'Escape') { hide(); return; }
        if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
        event.preventDefault();
        const index = event.key === 'Home' ? 0 : event.key === 'End' ? points.length - 1 :
          Math.max(0, Math.min(points.length - 1, (this.index ?? -1) + (event.key === 'ArrowLeft' ? -1 : 1)));
        show(index);
      });
      this.brush?.attach(container, svg, report, {left, right, top, bottom}, hide);
      if (this.selection) {
        const selected = this.selection;
        const index = points.findIndex(p => p.from <= selected.at && p.to > selected.at);
        if (index >= 0) show(index, selected.px, selected.py); else hide();
      }
    }
  }
  root.AvailabilityChart = { Chart, RangeBrush, aggregate, paths, missingArea };
  if (typeof module !== 'undefined') module.exports = root.AvailabilityChart;
})(typeof window === 'undefined' ? globalThis : window);
