(() => {
  const panel = document.getElementById('olt-monitoring');
  if (!panel) return;
  const select = document.getElementById('olt-traffic-interface');
  const status = document.querySelector('[data-zabbix-status]');
  const format = new Intl.NumberFormat('pt-BR', { maximumFractionDigits: 2 });
  const percentFormat = new Intl.NumberFormat('pt-BR', { style: 'percent', minimumFractionDigits: 1, maximumFractionDigits: 1 });
  const hourSeconds = 3600;
  const historySeconds = 24 * hourSeconds;
  const hourFormat = new Intl.DateTimeFormat('pt-BR', {
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  });
  const tooltip = document.getElementById('olt-chart-tooltip');
  const trafficGuide = panel.querySelector('.olt-traffic-guide');
  const trafficTooltip = window.ChartTooltip.create();
  panel.append(trafficTooltip);
  let tooltipTarget;
  let trafficPlot;

  function hideTooltip() {
    tooltipTarget?.removeAttribute('aria-describedby');
    tooltipTarget = null;
    tooltip.hidden = true;
    trafficTooltip.hidden = true;
    trafficGuide.hidden = true;
  }

  function bindTooltip(target, readLegend, trackPointer = false) {
    if (!target) return;
    target.tabIndex = 0;
    const show = event => {
      if (tooltipTarget && tooltipTarget !== target) hideTooltip();
      const pointer = trackPointer && event.type.startsWith('pointer') ? event : null;
      const legend = readLegend(pointer);
      if (!legend) {
        hide();
        return;
      }
      tooltip.replaceChildren(legend);
      tooltip.hidden = false;
      tooltipTarget = target;
      target.setAttribute('aria-describedby', tooltip.id);
      const anchor = target.getBoundingClientRect();
      const width = tooltip.offsetWidth;
      const height = tooltip.offsetHeight;
      const referenceX = pointer ? pointer.clientX : anchor.left + anchor.width / 2;
      const x = Math.max(8, Math.min(referenceX - width / 2, innerWidth - width - 8));
      const above = (pointer ? pointer.clientY - 12 : anchor.top) - height;
      const y = above >= 8 ? above : (pointer ? pointer.clientY + 12 : anchor.bottom);
      tooltip.style.left = `${x}px`;
      tooltip.style.top = `${Math.max(8, Math.min(y, innerHeight - height - 8))}px`;
    };
    const hide = () => {
      if (tooltipTarget === target) hideTooltip();
    };
    target.addEventListener('pointerenter', show);
    if (trackPointer) target.addEventListener('pointermove', show);
    target.addEventListener('pointerleave', hide);
    target.addEventListener('focus', show);
    target.addEventListener('blur', hide);
    target.addEventListener('keydown', event => {
      if (event.key === 'Escape') hide();
    });
  }

  function valueLegend(values) {
    const list = document.createElement('ul');
    list.className = 'system-donut-legend';
    for (const value of values) {
      const item = document.createElement('li');
      item.append(value);
      list.append(item);
    }
    return list;
  }

  panel.querySelectorAll('.system-donut-ring').forEach(ring => {
    bindTooltip(ring, () => {
      const source = ring.parentElement.querySelector('.system-donut-legend');
      const legend = source.cloneNode(true);
      [...source.children].forEach((item, index) => {
        const color = getComputedStyle(item).getPropertyValue('--donut-series-color');
        legend.children[index].style.setProperty('--donut-series-color', color);
      });
      return legend;
    });
  });
  const temperature = panel.querySelector('.olt-temperature');
  bindTooltip(temperature, () => valueLegend([temperature.querySelector('[data-temperature]').textContent]));
  const uptime = panel.querySelector('.olt-uptime');
  bindTooltip(uptime, () => valueLegend([...uptime.children].map(part =>
    `${part.firstElementChild.textContent} ${part.lastElementChild.textContent}`)));
  const trafficCard = panel.querySelector('[data-chart="traffic"]');
  const trafficCanvas = trafficCard.querySelector('canvas');
  trafficCanvas.tabIndex = 0;
  function showTraffic(event) {
    const pointer = event.type.startsWith('pointer') ? event : null;
    const reading = trafficLegend(pointer);
    if (!reading) { hideTooltip(); return; }
    if (tooltipTarget && tooltipTarget !== trafficCanvas) {
      tooltipTarget.removeAttribute('aria-describedby');
      tooltip.hidden = true;
      tooltipTarget = null;
    }
    window.ChartTooltip.render(trafficTooltip, reading);
    const bounds = trafficCanvas.getBoundingClientRect();
    window.ChartTooltip.position(trafficTooltip, pointer?.clientX ?? bounds.right,
      pointer?.clientY ?? bounds.top);
    tooltipTarget = trafficCanvas;
  }
  for (const type of ['pointerenter', 'pointermove', 'focus']) trafficCanvas.addEventListener(type, showTraffic);
  for (const type of ['pointerleave', 'blur']) trafficCanvas.addEventListener(type, hideTooltip);
  trafficCanvas.addEventListener('keydown', event => { if (event.key === 'Escape') hideTooltip(); });
  window.addEventListener('scroll', hideTooltip, { capture: true, passive: true });
  window.addEventListener('resize', hideTooltip);

  function scaled(value, units) {
    return units === 'Bps' ? value * 8 : value;
  }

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

  function latestNumber(line) {
    if (line?.latest == null || String(line.latest).trim() === '') return null;
    const value = Number(line.latest);
    return Number.isFinite(value) ? value : null;
  }

  function latestSeries(series = []) {
    return series.reduce((latest, line) =>
      latestNumber(line) != null && (!latest || line.clock > latest.clock) ? line : latest, null);
  }

  function showInstant(key, available) {
    const card = panel.querySelector(`[data-chart="${key}"]`);
    card.querySelector('[data-no-reading]').hidden = available;
    const reading = card.querySelector('[data-instant]');
    reading.hidden = !available;
    return reading;
  }

  function renderGauge(key, percent, amounts) {
    const available = percent != null && percent >= 0 && percent <= 100;
    const gauge = showInstant(key, available);
    if (!available) return;
    gauge.style.setProperty('--used', `${percent}%`);
    const ring = gauge.querySelector('.system-donut-ring');
    const label = percentFormat.format(percent / 100);
    ring.querySelector('strong').textContent = label;
    ring.setAttribute('aria-label', `${label} em uso`);
    gauge.querySelector('[data-metric-used]').textContent = amounts?.used ?? label;
    if (amounts) {
      gauge.querySelector('[data-metric-total]').textContent = amounts.total;
    } else {
      gauge.querySelector('[data-metric-free]').textContent = percentFormat.format((100 - percent) / 100);
    }
  }

  function renderInstant(metrics) {
    renderGauge('cpu', latestNumber(latestSeries(metrics.cpu)));

    const totalItem = latestSeries(metrics.memoryTotal);
    const usedItem = latestSeries(metrics.memoryUsed);
    const total = latestNumber(totalItem);
    const used = latestNumber(usedItem);
    const memoryAvailable = total > 0 && used != null && used >= 0 && used <= total
      && totalItem.units === usedItem.units;
    renderGauge('memory', memoryAvailable ? used * 100 / total : null, memoryAvailable ? {
      total: display(total, totalItem.units),
      used: display(used, totalItem.units),
    } : null);

    const temperature = latestSeries(metrics.temperature);
    const degrees = latestNumber(temperature);
    const temperatureReading = showInstant('temperature', degrees != null);
    if (degrees != null) {
      temperatureReading.querySelector('[data-temperature]').textContent = display(degrees, '°C');
      const angle = Math.min(80, Math.max(0, degrees)) * 180 / 80;
      temperatureReading.querySelector('[data-temperature-marker]')
        .setAttribute('transform', `rotate(${angle} 110 104)`);
    }

    const uptime = latestNumber(latestSeries(metrics.uptime));
    const uptimeReading = showInstant('uptime', uptime != null && uptime >= 0);
    if (!uptimeReading.hidden) {
      const minutes = Math.floor(uptime / 60);
      const parts = [Math.floor(minutes / 1440), Math.floor(minutes / 60) % 24, minutes % 60];
      uptimeReading.querySelectorAll('[data-time-part]').forEach((element, index) => {
        element.textContent = String(parts[index]).padStart(2, '0');
      });
    }
  }

  function renderTraffic(series, historyUnavailable) {
    if (tooltipTarget && trafficCard.contains(tooltipTarget)) hideTooltip();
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
      dot.className = 'olt-series-dot';
      dot.style.setProperty('--olt-series-color', `var(${seriesColor(line)})`);
      reading.append(dot, `${line.name} — máximo: `,
        line.peak == null ? 'Sem amostras' : display(line.peak, line.units));
      values.append(reading);
    });
    if (!series.length) values.textContent = 'Sem item no Zabbix.';
    const hasPoints = visibleSeries.some(line => line.points.length);
    canvas.hidden = !hasPoints;
    history.textContent = !hasPoints && historyUnavailable ? 'Histórico indisponível no Zabbix.' : '';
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
    const url = new URL(panel.dataset.url, location.href);
    if (interfaceId != null) url.searchParams.set('interfaceId', interfaceId);
    const response = await fetch(url, { signal });
    if (!response.ok || !response.headers.get('content-type')?.includes('application/json')) {
      throw new Error('Resposta inválida do Zabbix');
    }
    return response.json();
  }

  window.HostHistoryCharts.clear();
  let availabilityLoadPending = false;
  let hasAvailability = false;
  async function loadAvailability() {
    if (availabilityLoadPending) return;
    availabilityLoadPending = true;
    try {
      const response = await fetch(panel.dataset.availabilityUrl, {
        headers: { Accept: 'application/json' },
        signal: AbortSignal.timeout(25000),
      });
      if (!response.ok) throw new Error();
      const report = await response.json();
      window.AvailabilityView.renderMetrics(report);
      window.HostHistoryCharts.update(report);
      hasAvailability = true;
    } catch {
      if (!hasAvailability) window.HostHistoryCharts.clear('Histórico indisponível.');
    } finally {
      availabilityLoadPending = false;
    }
  }
  loadAvailability();
  setInterval(loadAvailability, 30000);

  read().then(({ metrics, interfaces, selectedInterface, historyUnavailable }) => {
    status.textContent = historyUnavailable ? 'Parte do histórico está indisponível.' : 'Dados da última leitura';
    renderInstant(metrics);
    renderTraffic(metrics.traffic || [], historyUnavailable);
    for (const { id, name } of interfaces) select.add(new Option(name, id));
    if (selectedInterface != null) select.value = selectedInterface;
    select.disabled = !interfaces.length;
  }).catch(() => {
    status.textContent = 'Não foi possível consultar o Zabbix.';
  });

  let request;
  select.addEventListener('change', async () => {
    request?.abort();
    request = new AbortController();
    const { signal } = request;
    renderTraffic([], false);
    panel.querySelector('[data-chart="traffic"] [data-values]').textContent = 'Consultando tráfego…';
    try {
      const { metrics, historyUnavailable } = await read(select.value, signal);
      if (!signal.aborted) renderTraffic(metrics.traffic || [], historyUnavailable);
    } catch {
      if (!signal.aborted) {
        panel.querySelector('[data-chart="traffic"] [data-values]').textContent = 'Tráfego indisponível.';
      }
    }
  });
})();
