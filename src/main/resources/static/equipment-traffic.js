(() => {
  'use strict';
  const format = new Intl.NumberFormat('pt-BR', { maximumFractionDigits: 2 });
  function display(value, units) {
    if (units === 'Bps') return display(value * 8, 'bps');
    if (units === 'B' || units === 'bps') {
      const base = units === 'B' ? 1024 : 1000;
      const labels = units === 'B' ? ['B', 'KiB', 'MiB', 'GiB', 'TiB']
        : ['bit/s', 'kbit/s', 'Mbit/s', 'Gbit/s', 'Tbit/s'];
      let index = 0;
      while (Math.abs(value) >= base && index < labels.length - 1) {
        value /= base;
        index++;
      }
      return `${format.format(value)} ${labels[index]}`;
    }
    return `${format.format(value)} ${units}`.trim();
  }

  function init(card, { onLoad = () => {}, onError = () => {} } = {}) {
    if (!card) return;
    const select = card.querySelector('select');
    const trafficCard = card;
    const trafficCanvas = card.querySelector('canvas');
    const trafficGuide = card.querySelector('.interface-traffic-guide');
    const trafficTooltip = window.ChartTooltip.create();
    card.append(trafficTooltip);
    let trafficPlot;
    function hideTooltip() {
      trafficTooltip.hidden = true;
      trafficGuide.hidden = true;
    }
    const hourSeconds = 3600;
    const historySeconds = 24 * hourSeconds;
    const hourFormat = new Intl.DateTimeFormat('pt-BR', {
      hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
    });
    trafficCanvas.tabIndex = 0;
    function showTraffic(event) {
      const pointer = event.type.startsWith('pointer') ? event : null;
      const reading = trafficLegend(pointer);
      if (!reading) { hideTooltip(); return; }
      window.ChartTooltip.render(trafficTooltip, reading);
      const bounds = trafficCanvas.getBoundingClientRect();
      window.ChartTooltip.position(trafficTooltip, pointer?.clientX ?? bounds.right,
        pointer?.clientY ?? bounds.top);

    }
    for (const type of ['pointerenter', 'pointermove', 'focus']) trafficCanvas.addEventListener(type, showTraffic);
    for (const type of ['pointerleave', 'blur']) trafficCanvas.addEventListener(type, hideTooltip);
    trafficCanvas.addEventListener('keydown', event => { if (event.key === 'Escape') hideTooltip(); });
    window.addEventListener('scroll', hideTooltip, { capture: true, passive: true });
    window.addEventListener('resize', hideTooltip);

    function scaled(value, units) {
      return units === 'Bps' ? value * 8 : value;
    }

    function seriesColor(line) {
      return line.name === 'Upload (TX)' ? '--teal' : '--cyan';
    }

    function trafficFill(ctx, color, top, bottom, isDownload) {
      const gradient = ctx.createLinearGradient(0, top, 0, bottom);
      if (isDownload) {
        gradient.addColorStop(0, `color-mix(in srgb, ${color} 38%, transparent)`);
        gradient.addColorStop(0.55, `color-mix(in srgb, ${color} 18%, transparent)`);
        gradient.addColorStop(1, `color-mix(in srgb, ${color} 4%, transparent)`);
      } else {
        gradient.addColorStop(0, `color-mix(in srgb, ${color} 20%, transparent)`);
        gradient.addColorStop(0.65, 'transparent');
      }
      return gradient;
    }

    const chartPainters = new Map();
    const resizeObserver = new ResizeObserver(entries => {
      for (const { target } of entries) chartPainters.get(target)?.();
    });

    function renderTraffic(series, historyUnavailable) {
      hideTooltip();
      trafficPlot = null;
      const card = trafficCard;
      const values = card.querySelector('[data-values]');
      const history = card.querySelector('[data-history]');
      const canvas = card.querySelector('canvas');
      const end = Date.now() / 1000;
      const start = end - historySeconds;
      const visibleSeries = series.map(line => {
        const points = line.points.filter(point => point.clock >= start && point.clock <= end);
        const peak = points.length
          ? points.reduce((max, point) => Math.max(max, point.value), points[0].value)
          : null;
        const smoothed = points.map((point, index) => {
          const first = Math.max(0, index - 2);
          const last = Math.min(points.length - 1, index + 2);
          let sum = 0;
          for (let neighbor = first; neighbor <= last; neighbor++) sum += points[neighbor].value;
          return { clock: point.clock, value: sum / (last - first + 1) };
        });
        return { ...line, points: smoothed, peak };
      });
      values.replaceChildren();
      visibleSeries.forEach(line => {
        const reading = document.createElement('span');
        const dot = document.createElement('span');
        dot.className = 'interface-traffic-dot';
        dot.style.setProperty('--interface-traffic-color', `var(${seriesColor(line)})`);
        reading.append(dot, `${line.name} — máximo: `,
          line.peak == null ? 'Sem amostras' : display(line.peak, line.units));
        values.append(reading);
      });
      if (!series.length) values.textContent = 'Sem item no Zabbix.';
      const hasPoints = visibleSeries.some(line => line.points.length);
      canvas.hidden = !hasPoints;
      history.textContent = !hasPoints && historyUnavailable ? 'Histórico indisponível no Zabbix.'
        : !hasPoints && series.length ? 'Nenhuma amostra nas últimas 24 horas.' : '';
      resizeObserver.unobserve(canvas);
      chartPainters.delete(canvas);
      if (!hasPoints) return;
      const paint = () => drawHistory(canvas, card, visibleSeries, start, end);
      chartPainters.set(canvas, paint);
      resizeObserver.observe(canvas);
    }

    function plottedValue(points, clock) {
      if (!points.length || clock < points[0].clock || clock > points.at(-1).clock) return null;
      let low = 0;
      let high = points.length - 1;
      while (low < high) {
        const middle = Math.floor((low + high) / 2);
        if (points[middle].clock < clock) low = middle + 1;
        else high = middle;
      }
      const next = points[low];
      if (next.clock === clock) return next.value;
      const previous = points[low - 1];
      const fraction = (clock - previous.clock) / (next.clock - previous.clock);
      return previous.value + fraction * (next.value - previous.value);
    }

    function trafficLegend(pointer) {
      if (!trafficPlot) return null;
      const { series, start, left, right, top, bottom } = trafficPlot;
      const anchor = trafficCanvas.getBoundingClientRect();
      const x = pointer ? pointer.clientX - anchor.left : null;
      const y = pointer ? pointer.clientY - anchor.top : null;
      if (pointer && (x < left || x > right || y < top || y > bottom)) return null;
      const clock = pointer ? start + (x - left) / (right - left) * historySeconds
        : series.reduce((latest, line) => Math.max(latest, line.points.at(-1)?.clock ?? start), start);
      if (pointer) {
        trafficGuide.style.left = `${trafficCanvas.offsetLeft + x}px`;
        trafficGuide.style.top = `${trafficCanvas.offsetTop + top}px`;
        trafficGuide.style.height = `${bottom - top}px`;
      }
      trafficGuide.hidden = !pointer;
      return {
        from: clock * 1000,
        rows: series.map(line => {
          const value = plottedValue(line.points, clock);
          return {label:line.name, color:`var(${seriesColor(line)})`,
            value:value == null ? 'Sem amostra' : display(value, line.units)};
        }),
      };
    }

    function drawHistory(canvas, card, series, start, end) {
      const width = canvas.clientWidth;
      const height = canvas.clientHeight;
      if (!width || !height) return;
      const pixelRatio = window.devicePixelRatio || 1;
      canvas.width = Math.round(width * pixelRatio);
      canvas.height = Math.round(height * pixelRatio);
      const ctx = canvas.getContext('2d');
      ctx.scale(pixelRatio, pixelRatio);
      const high = series.reduce((max, line) => Math.max(max, scaled(line.peak ?? 0, line.units)), 0);
      const units = series.find(line => line.points.length).units.replace('Bps', 'bps');
      const top = 14;
      const bottom = height - 25;
      const right = width - 20;
      ctx.font = '11px system-ui';
      const left = Math.ceil(ctx.measureText(display(high, units)).width) + 12;
      trafficPlot = { series, start, left, right, top, bottom };
      const xFor = clock => left + (clock - start) / historySeconds * (right - left);
      ctx.clearRect(0, 0, width, height);
      const style = getComputedStyle(card);
      const intervals = 4;
      for (let step = 0; step <= intervals; step++) {
        if (high === 0 && step !== intervals) continue;
        const y = top + step / intervals * (bottom - top);
        ctx.beginPath();
        ctx.strokeStyle = style.getPropertyValue('--border');
        ctx.moveTo(left, y);
        ctx.lineTo(right, y);
        ctx.stroke();
        ctx.fillStyle = style.getPropertyValue('--muted');
        ctx.fillText(display(high * (1 - step / intervals), units), 2, y + 4);
      }
      ctx.textAlign = 'center';
      const maxLabels = Math.max(1, Math.floor((right - left) / 48));
      const tickSeconds = Math.ceil(24 / maxLabels) * hourSeconds;
      const firstTick = Math.ceil(start / hourSeconds) * hourSeconds;
      for (let hour = firstTick; hour <= end; hour += tickSeconds) {
        ctx.fillText(hourFormat.format(hour * 1000), xFor(hour), height - 5);
      }
      series.forEach(line => {
        const colorToken = seriesColor(line);
        const color = style.getPropertyValue(colorToken).trim();
        ctx.strokeStyle = color;
        ctx.lineWidth = 1.5;
        ctx.lineJoin = 'round';
        ctx.fillStyle = ctx.strokeStyle;
        ctx.beginPath();
        line.points.forEach((point, position) => {
          const x = xFor(point.clock);
          const fraction = high === 0 ? 0 : scaled(point.value, line.units) / high;
          const y = bottom - fraction * (bottom - top);
          if (position === 0) ctx.moveTo(x, y);
          else ctx.lineTo(x, y);
          if (line.points.length === 1) ctx.fillRect(x - 2, y - 2, 4, 4);
        });
        ctx.stroke();
        if (line.points.length > 1) {
          ctx.lineTo(xFor(line.points.at(-1).clock), bottom);
          ctx.lineTo(xFor(line.points[0].clock), bottom);
          ctx.fillStyle = trafficFill(ctx, color, top, bottom, colorToken === '--cyan');
          ctx.fill();
        }
      });
    }

    async function read(interfaceId, signal) {
      const url = new URL(card.dataset.url, location.href);
      if (interfaceId != null) url.searchParams.set('interfaceId', interfaceId);
      const response = await fetch(url, { signal });
      if (!response.ok || !response.headers.get('content-type')?.includes('application/json')) {
        throw new Error('Resposta inválida do Zabbix');
      }
      return response.json();
    }

    read().then(({ metrics, interfaces, selectedInterface, historyUnavailable }) => {
      onLoad({ metrics, historyUnavailable });
      renderTraffic(metrics.traffic || [], historyUnavailable);
      for (const { id, name } of interfaces) select.add(new Option(name, id));
      if (selectedInterface != null) select.value = selectedInterface;
      select.disabled = !interfaces.length;
    }).catch(() => {
      card.querySelector('[data-values]').textContent = 'Não foi possível consultar o Zabbix.';
      onError();
    });

    let request;
    select.addEventListener('change', async () => {
      request?.abort();
      request = new AbortController();
      const { signal } = request;
      renderTraffic([], false);
      card.querySelector('[data-values]').textContent = 'Consultando tráfego…';
      try {
        const { metrics, historyUnavailable } = await read(select.value, signal);
        if (!signal.aborted) renderTraffic(metrics.traffic || [], historyUnavailable);
      } catch {
        if (!signal.aborted) {
          card.querySelector('[data-values]').textContent = 'Tráfego indisponível.';
        }
      }
    });
  }
  window.EquipmentTrafficChart = { init, display };
})();
