(() => {
  const panel = document.getElementById('olt-monitoring');
  if (!panel) return;
  const status = document.querySelector('[data-zabbix-status]');
  const percentFormat = new Intl.NumberFormat('pt-BR', { style: 'percent', minimumFractionDigits: 1, maximumFractionDigits: 1 });
  const tooltip = document.getElementById('olt-chart-tooltip');
  let tooltipTarget;

  function hideTooltip() {
    tooltipTarget?.removeAttribute('aria-describedby');
    tooltipTarget = null;
    tooltip.hidden = true;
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
  window.addEventListener('scroll', hideTooltip, { capture: true, passive: true });
  window.addEventListener('resize', hideTooltip);
  const { display } = window.EquipmentTrafficChart;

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

  window.EquipmentTrafficChart.init(panel.querySelector('[data-chart="traffic"]'), {
    onLoad({ metrics, historyUnavailable }) {
      status.textContent = historyUnavailable ? 'Parte do histórico está indisponível.' : 'Dados da última leitura';
      renderInstant(metrics);
    },
    onError() {
      status.textContent = 'Não foi possível consultar o Zabbix.';
    },
  });
})();
