(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const root = document.querySelector('[data-host-id]');
  window.EquipmentTrafficChart?.init(document.querySelector('[data-chart="traffic"]'));
  const base = '/api/hosts/' + encodeURIComponent(root.dataset.hostId);
  let ccqLabel = root.dataset.manufacturer === 'Ubiquiti' ? 'CCQ' : 'TX CCQ';
  const signalPolicy = window.HostSignal.policy();
  let liveEnabled = false;
  let overviewAt = 0, wirelessAvailable = false;
  let lastValidAt = null;
  let clients = [];
  let wirelessMeasuredAt, wirelessBaseline = null, wirelessTraffic = [];
  let liveTimer, historyTimer, controller, historyController;
  let generation = 0, selectedClient = null;
  const labels = { identity:'Identificação', 'board-name':'Modelo', version:'Firmware', uptime:'Tempo ligado',
    'cpu-load':'CPU', 'free-memory':'Memória livre', 'total-memory':'Memória total', frequency:'Frequência / Canal', channel:'Canal', ssid:'SSID',
    name:'Nome', type:'Tipo', running:'Em operação', disabled:'Desabilitada', mtu:'MTU',
    'actual-mtu':'MTU efetiva', 'mac-address':'MAC', 'rx-byte':'Download acumulado (bytes)', 'tx-byte':'Upload acumulado (bytes)',
    'rx-error':'Erros RX', 'tx-error':'Erros TX', 'rx-drop':'Descartes RX', 'tx-drop':'Descartes TX',
    'link-downs':'Quedas de link' };
  function details(id, row, keys = Object.keys(row || {}).filter(key => !['downloadRate', 'uploadRate', '.id'].includes(key))) {
    const fragment = document.createDocumentFragment();
    for (const key of keys) {
      const box = document.createElement('div'), dt = document.createElement('dt'), dd = document.createElement('dd');
      dt.textContent = labels[key] || key; dd.textContent = resourceValue(key, row?.[key]);
      box.append(dt, dd); fragment.append(box);
    }
    $(id).replaceChildren(fragment);
  }
  function resourceValue(key, value) {
    if (value == null || value === '') return '—';
    if (key.endsWith('memory')) {
      const bytes = Number(value);
      if (!Number.isFinite(bytes) || bytes < 0) return '—';
      return (bytes / (bytes >= 1073741824 ? 1073741824 : 1048576)).toLocaleString('pt-BR', { maximumFractionDigits:2 }) + (bytes >= 1073741824 ? ' GiB' : ' MiB');
    }
    if (key === 'cpu-load') return value + '%';
    if (key === 'frequency') {
      return String(value).split(' / ').map(frequency =>
        /^\d+(?:\.\d+)?$/.test(frequency) ? frequency + ' MHz' : frequency
      ).join(' / ');
    }
    if (key === 'uptime') {
      const seconds = wirelessSortValue({ uptime:value }, 'uptime');
      if (typeof seconds === 'number') return `${Math.floor(seconds / 86400)}d ${Math.floor(seconds % 86400 / 3600)}h ${Math.floor(seconds % 3600 / 60)}m`;
    }
    return value;
  }
  function signalSummary() {
    const hasReading = wirelessMeasuredAt != null && (wirelessMeasuredAt > 0 || clients.length > 0);
    const summary = signalPolicy.summarize(clients);
    const badges = $('wireless-summary');
    badges.replaceChildren();
    const counts = [[clients.length, 'clientes', null], [summary.counts[3], 'críticos', 3],
      [summary.counts[2], 'ruins', 2], [summary.counts[1], 'em atenção', 1]];
    const down = clients.filter(client => client['connection-status'] === 'disconnected').length;
    if (down || wirelessFilter === 'down') counts.push([down, 'DOWN', 'down']);
    if (hasReading) {
      for (const [count, label, quality] of counts) {
        const badge = document.createElement('button');
        badge.type = 'button';
        badge.setAttribute('aria-pressed', String(wirelessFilter === quality));
        badge.textContent = `${count} ${label}`;
        badge.onclick = () => {
          wirelessFilter = quality;
          wirelessSort = { key:null, direction:1 };
          document.querySelectorAll('[data-wireless-sort]').forEach(item => {
            item.closest('th').setAttribute('aria-sort', 'none');
          });
          Array.from(badges.children).forEach((item, index) =>
            item.setAttribute('aria-pressed', String(counts[index][2] === quality)));
          wireless();
        };
        badges.append(badge);
      }
    } else badges.textContent = '';

    const box = $('signal-distribution'), donut = document.createElement('div');
    donut.className = 'signal-donut';
    const center = document.createElement('span'), total = document.createElement('strong');
    total.textContent = hasReading ? summary.total : '—';
    center.append(total, document.createTextNode('clientes'));
    donut.append(center);
    const legend = document.createElement('ul'), segments = [], description = [];
    let offset = 0;
    const categories = signalPolicy.names.map((name, i) => [name, summary.counts[i], signalPolicy.colors[i]]);
    if (hasReading && summary.missing) categories.push(['Indisponível', summary.missing, '#94a3b8']);
    for (const [name, count, color] of categories) {
      const share = summary.total ? count / summary.total * 100 : 0;
      if (count) segments.push(`${color} ${offset}% ${offset + share}%`);
      offset += share;
      const item = document.createElement('li'), label = document.createElement('span');
      const value = document.createElement('strong');
      label.textContent = name;
      label.style.setProperty('--signal-series-color', color);
      value.textContent = hasReading ? `${count} (${number(share)}%)` : '—';
      item.append(label, value);
      legend.append(item);
      description.push(name + ' ' + value.textContent);
    }
    if (hasReading && segments.length) donut.style.background = `conic-gradient(${segments.join(',')})`;
    box.replaceChildren(donut, legend);
    box.setAttribute('aria-label', description.join(', '));
    $('signal-missing').textContent = hasReading ? '' : 'Sem leitura wireless registrada';
  }
  async function request(path, options = {}) {
    const response = await fetch((/^\/(overview|interfaces|traffic|latest|panel\/(?:latest|wireless)|wireless(?:\/latest)?)(?:\?|$)/.test(path) ? '/api/ap/' + encodeURIComponent(root.dataset.hostId) : base) + path, { cache:'no-store', ...options, headers:{ ...options.headers } });
    if (!response.ok) {
      let message = 'Não foi possível consultar o equipamento.';
      try { const body = await response.json(); message = body.message || body.detail || message; } catch (_) { /* Empty response. */ }
      const error = new Error(message); error.status = response.status; throw error;
    }
    return response.status === 204 ? null : response.json();
  }
  const number = value => value == null ? 'Sem dados' : Number(value).toLocaleString('pt-BR', { maximumFractionDigits:2 });
  const tableRadioNumber = value => Number(value).toLocaleString('pt-BR', { maximumFractionDigits:0 });
  const radioNumber = value => Number(value).toLocaleString('pt-BR', { minimumFractionDigits:2, maximumFractionDigits:2 });
  let lastPingAt = null, lastBucketLoss = null;
  function equipmentState() {
    const age = lastPingAt == null ? Infinity : Date.now() - lastPingAt;
    const recent = age >= 0 && age <= 10000;
    const online = root.dataset.api === 'online' || (recent && lastBucketLoss === 0);
    const offline = !online && recent && lastBucketLoss === 100;
    const badge = $('equipment-online');
    badge.hidden = root.dataset.api !== 'online' && root.dataset.api !== 'unavailable';
    badge.textContent = online ? 'Online' : offline ? 'Offline (ICMP)' : 'Estado desconhecido';
    badge.dataset.state = online ? 'online' : offline ? 'offline' : 'unknown';
    badge.title = root.dataset.api === 'online' ? 'O equipamento respondeu à API.'
      : recent ? 'Disponibilidade ICMP no intervalo da última medição.' : 'Sem confirmação recente de alcance.';
  }
  let historyGeneration = 0, hasHistory = false;
  async function history(background = false) {
    const preserve = background && hasHistory;
    const ownGeneration = ++historyGeneration;
    historyController?.abort(); historyController = new AbortController();
    if (!preserve) {
      $('history-state').textContent = 'Carregando histórico…'; window.HostHistoryCharts.clear();
      window.AvailabilityView.renderMetrics(null);
    }
    try {
      const report = await request('/availability?minutes=1440', { signal:historyController.signal });
      if (ownGeneration !== historyGeneration) return;
      hasHistory = true;
      window.AvailabilityView.renderMetrics(report);
      lastPingAt = report.lastSampleAt;
      lastBucketLoss = report.series.find(p => p.from <= lastPingAt && p.to > lastPingAt)?.metrics.loss;
      equipmentState();
      $('history-state').textContent = '';
      window.HostHistoryCharts.update(report);
    } catch (error) {
      if (error.name !== 'AbortError' && ownGeneration === historyGeneration) {
        if (preserve) {
          $('history-state').textContent = 'Não foi possível atualizar os indicadores TraceOne. Exibindo a última consulta.';
          return;
        }
        window.AvailabilityView.renderMetrics(null); window.HostHistoryCharts.clear('Histórico indisponível.');
        $('history-state').textContent = 'Histórico indisponível: ' + error.message;
      }
    }
  }
  let clientIdentity = null, identityGeneration = 0, identityRadio = null;
  function copyRouterPassword(password) {
    const fallback = () => {
      const copy = event => { event.clipboardData.setData('text/plain', password); event.preventDefault(); };
      document.addEventListener('copy', copy);
      try {
        if (!document.execCommand?.('copy')) throw new Error('Clipboard unavailable');
      } finally { document.removeEventListener('copy', copy); }
    };
    if (navigator.clipboard?.writeText) return navigator.clipboard.writeText(password).catch(fallback);
    try { fallback(); return Promise.resolve(); } catch (error) { return Promise.reject(error); }
  }
  function renderClientIdentity() {
    if (!identityRadio) return;
    const title = $('wireless-client-name'), addressField = $('wireless-client-ip');
    const plan = $('wireless-client-plan');
    if (!clientIdentity?.pppoe) {
      title.textContent = identityRadio['recorded-login'] || identityRadio['radio-name'] || identityRadio['mac-address'] || 'Cliente wireless';
      addressField.replaceChildren(document.createTextNode('—'));
      plan.textContent = '—';
      return;
    }
    title.textContent = clientIdentity.pppoe;
    const rate = value => String(value || '').replace(/k$/i, ' kbps').replace(/m$/i, ' Mbps');
    const download = rate(clientIdentity.plan?.download), upload = rate(clientIdentity.plan?.upload);
    plan.textContent = download || upload ? `${download || '—'} ↓ / ${upload || '—'} ↑` : 'Velocidade do plano não informada';
    const ip = String(clientIdentity.ip || '').trim();
    const ipv4 = /^(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){3}$/.test(ip) && ip.split('.').every(part => Number(part) <= 255) && ip !== '0.0.0.0';
    const port = String(clientIdentity.connectionPort || '').trim();
    const validPort = /^\d+$/.test(port) && Number(port) > 0 && Number(port) <= 65535;
    const address = document.createElement(ipv4 && (!port || validPort) ? 'a' : 'span');
    address.textContent = ip || 'IP não informado';
    const status = document.createElement('span'); status.setAttribute('role', 'status');
    if (ipv4 && (!port || validPort)) {
      address.href = `http://${ip}${port ? ':' + Number(port) : ''}`;
      address.target = '_blank'; address.rel = 'noopener noreferrer';
      address.title = 'Abrir roteador em outra aba e copiar a senha';
      const password = clientIdentity.equipmentPassword;
      address.onclick = () => {
        if (!password) { status.textContent = 'Senha do roteador não informada no IXC.'; return; }
        copyRouterPassword(password).then(() => { status.textContent = 'Senha do roteador copiada.'; },
          () => { status.textContent = 'Não foi possível copiar a senha. Verifique a permissão do navegador.'; });
      };
    }
    addressField.replaceChildren(address, status);
  }
  async function loadClientIdentity() {
    const ownGeneration = ++identityGeneration;
    try {
      const logins = await request('/ixc/client?mac=' + encodeURIComponent(selectedClient.mac));
      if (ownGeneration !== identityGeneration || !$('wireless-modal').open) return;
      // Never combine an address and password from different IXC records.
      clientIdentity = logins.length === 1 ? logins[0] : null;
      renderClientIdentity();
    } catch (_) {
      if (ownGeneration !== identityGeneration) return;
      clientIdentity = null; renderClientIdentity();
    }
  }
  let wirelessQualitySamples = [];
  function wirelessDetails(client) {
    for (const [id, key, unit] of [['wireless-current-signal', 'avg-signal', ' dBm'], ['wireless-current-ccq', 'avg-tx-ccq', '%']]) {
      const raw = client[key];
      $(id).textContent = raw != null && raw !== '' && Number.isFinite(Number(raw)) ? radioNumber(raw) + unit : '—';
    }
    identityRadio = client;
    renderClientIdentity();
    const diagnosis = $('wireless-diagnostic-badge');
    diagnosis.textContent = client.quality || 'Indisponível';
    $('wireless-diagnosis').dataset.level = client['quality-severity'] ?? -1;
    $('wireless-diagnostic-reason').textContent = client['quality-primary-reason'] || client['quality-summary'] || 'Dados insuficientes para avaliação.';
    const fragment = document.createDocumentFragment();
    for (const [label, field, unit, metric] of [
      ['Sinal médio', 'avg-signal', ' dBm', 'signal'],
      ['SNR médio', 'avg-signal-to-noise', ' dB', 'signal-to-noise'],
      [ccqLabel + ' médio', 'avg-tx-ccq', '%', 'tx-ccq'],
      ['P Throughput', 'p-throughput', '', null],
    ]) {
      const metricGroup = document.createElement('div'), title = document.createElement('dt');
      const value = document.createElement('dd'), state = document.createElement('dd');
      const raw = client[field], valid = raw != null && raw !== '' && Number.isFinite(Number(raw))
        && (field !== 'p-throughput' || Number(raw) >= 0);
      title.textContent = label;
      if (!valid) value.textContent = '—';
      else if (field === 'p-throughput') value.textContent = interfaceRate(Number(raw) * 1000);
      else value.textContent = radioNumber(raw) + unit;
      const level = valid ? client[metric + '-severity'] : -1;
      state.className = 'wireless-assessment'; state.dataset.level = level ?? -1;
      state.textContent = signalPolicy.names[level] || 'Indisponível';
      if (valid && metric === 'tx-ccq') {
        if (Number(raw) >= 80) {
          state.textContent = 'Normal';
          state.dataset.level = 0;
        } else {
          state.textContent = signalPolicy.names[level]
            ? 'Avaliado sob tráfego' : 'Não avaliado sob tráfego';
        }
      }
      state.hidden = !metric && valid;
      metricGroup.append(title, value, state); fragment.append(metricGroup);
    }
    $('wireless-metrics').replaceChildren(fragment);

  }
  function wirelessQualityChart(client, at) {
    if (!Number.isFinite(at) || wirelessQualitySamples.at(-1)?.at === at) return;
    const metric = key => client[key] == null || client[key] === '' ? null : Number(client[key]);
    wirelessQualitySamples.push({ at, signal:metric('avg-signal'), ccq:metric('avg-tx-ccq') });
    wirelessQualitySamples = wirelessQualitySamples.slice(-120);
    if (Object.keys(client).length) $('wireless-updated-at').textContent = new Date(at).toLocaleString('pt-BR');
    drawWirelessQuality();
  }
  function wirelessTrafficChart(rates, at) {
    if (!Number.isFinite(at) || wirelessTraffic.at(-1)?.at === at) return;
    const previousAt = wirelessTraffic.at(-1)?.at;
    if (previousAt != null && at <= previousAt) return;
    // Fill missed collection intervals without bridging them with measured traffic.
    if (previousAt != null && at - previousAt > 2500) {
      const firstMissingAt = Math.max(previousAt + 1000, at - 119000);
      for (let missingAt = firstMissingAt; missingAt < at; missingAt += 1000) {
        wirelessTraffic.push({ at:missingAt, download:0, upload:0 });
      }
    }
    const value = rate => Number.isFinite(rate) && rate >= 0 ? rate : 0;
    wirelessTraffic.push({ at, download:value(rates.download), upload:value(rates.upload) });
    wirelessTraffic = wirelessTraffic.slice(-120);
    drawWirelessTraffic();
  }
  let clientPingGeneration = 0, clientPingId = null, clientPingTimer, clientPingChart;
  const pingPath = id => '/wireless/ping/' + encodeURIComponent(id);
  function deleteClientPing(id) {
    if (id) fetch(base + pingPath(id), { method:'DELETE', keepalive:true }).catch(() => {});
  }
  function stopClientPing() {
    clientPingGeneration++; clearTimeout(clientPingTimer);
    deleteClientPing(clientPingId); clientPingId = null;
  }
  function showClientPing(view) {
    const samples = view.samples || [];
    const latest = samples.at(-1);
    const hasMeasurements = samples.some(point => Number.isFinite(point.latency) || Number.isFinite(point.loss));
    $('wireless-current-latency').textContent = Number.isFinite(latest?.latency) ? number(latest.latency) + ' ms' : '—';
    $('wireless-current-loss').textContent = Number.isFinite(latest?.loss) ? number(latest.loss) + '%' : '—';
    $('wireless-ping-values').dataset.measured = String(hasMeasurements);
    $('wireless-ping-state').textContent = hasMeasurements && Date.now() - latest.at > 10000 ? 'Dados desatualizados' : '';
    if (!hasMeasurements) {
      clientPingChart?.clear('Aguardando medições');
      return;
    }
    const series = [];
    samples.forEach((point, index) => {
      const previous = samples[index - 1];
      if (previous && point.at - previous.at > 2500) series.push({ from:previous.at + 1000,
        to:point.at, metrics:{ latency:null, loss:null } });
      series.push({ from:point.at, to:Math.min(point.at + 1000, samples[index + 1]?.at ?? point.at + 1000),
        metrics:{ latency:point.latency, loss:point.loss } });
    });
    clientPingChart?.update({ from:samples[0].at, to:latest.at + 1000, series });
  }
  async function pollClientPing(ownGeneration) {
    if (ownGeneration !== clientPingGeneration || !clientPingId || !$('wireless-modal').open) return;
    try {
      const view = await request(pingPath(clientPingId));
      if (ownGeneration !== clientPingGeneration) return;
      showClientPing(view);
    } catch (error) {
      if (ownGeneration !== clientPingGeneration) return;
      $('wireless-ping-state').textContent = 'Ping indisponível · dados anteriores desatualizados. ' + error.message;
      $('wireless-ping-retry').hidden = false;
      if (error.status === 404) { stopClientPing(); return; }
    }
    if (ownGeneration === clientPingGeneration) clientPingTimer = setTimeout(() => pollClientPing(ownGeneration), 1000);
  }
  async function startClientPing() {
    stopClientPing();
    if (!selectedClient || !$('wireless-modal').open) return;
    const ownGeneration = clientPingGeneration;
    clientPingChart ||= window.HostHistoryCharts.createRealtime?.($('wireless-ping-chart'), 178);
    clientPingChart?.clear('Aguardando medições');
    $('wireless-ping-values').dataset.measured = 'false';
    $('wireless-current-latency').textContent = '—';
    $('wireless-current-loss').textContent = '—';
    $('wireless-ping-retry').hidden = true;
    $('wireless-ping-state').textContent = '';
    try {
      const view = await request('/wireless/ping?mac=' + encodeURIComponent(selectedClient.mac), { method:'POST' });
      if (ownGeneration !== clientPingGeneration || !$('wireless-modal').open) { deleteClientPing(view.id); return; }
      clientPingId = view.id; showClientPing(view); pollClientPing(ownGeneration);
    } catch (error) {
      if (ownGeneration !== clientPingGeneration) return;
      $('wireless-ping-state').textContent = error.message;
      $('wireless-ping-retry').hidden = false;
    }
  }
  $('wireless-ping-retry').onclick = startClientPing;
  window.addEventListener('pagehide', stopClientPing);
  function wirelessBandwidth(client, at) {
    const rates = client['connection-status'] ? {
      download:client['tx-traffic-bps'] == null ? null : Number(client['tx-traffic-bps']),
      upload:client['rx-traffic-bps'] == null ? null : Number(client['rx-traffic-bps']),
    } : window.HostTraffic.wirelessRates(wirelessBaseline, client, at);
    wirelessBaseline = rates.baseline;
    $('wireless-download').textContent = Number.isFinite(rates.download) && rates.download >= 0 ? interfaceRate(rates.download) : 'Aguardando…';
    $('wireless-upload').textContent = Number.isFinite(rates.upload) && rates.upload >= 0 ? interfaceRate(rates.upload) : 'Aguardando…';
    const hasCounters = Object.values(window.HostTraffic.wirelessCounters(client)).every(value => /^\d+$/.test(String(value)));
    $('wireless-traffic-state').textContent = rates.download != null || rates.upload != null
      ? ''
      : hasCounters ? 'Aguardando a próxima medição para calcular a velocidade.' : 'O equipamento não informou contadores de tráfego deste cliente.';
    wirelessQualityChart(client, at);
    wirelessTrafficChart(rates, at);
  }
  function resetWirelessBandwidth(message) {
    wirelessBaseline = null;
    wirelessTrafficChart({ download:0, upload:0 }, Math.max(Date.now(), wirelessMeasuredAt || 0));
    $('wireless-download').textContent = 'Indisponível'; $('wireless-upload').textContent = 'Indisponível';
    $('wireless-traffic-state').textContent = message;
  }
  const loginNames = new Map();
  let loginNamesController;
  const macKey = mac => String(mac || '').replace(/[:.\-]/g, '').toUpperCase();
  function pppoeName(client) {
    const entry = loginNames.get(macKey(client['mac-address']));
    if (client['recorded-login']) return client['recorded-login'];
    if (entry?.names && liveEnabled) return entry.names.join(' / ') || 'Sem login vinculado';
    if (!liveEnabled || client['connection-status'] === 'disconnected') return '—';
    return entry?.error ? 'IXC indisponível' : 'Consultando IXC…';
  }
  async function loadLoginNames() {
    if (loginNamesController || document.hidden) return;
    const active = new Map(clients.filter(client => client['connection-status'] !== 'disconnected').map(client => [macKey(client['mac-address']), client['mac-address']])
      .filter(([key]) => /^[0-9A-F]{12}$/.test(key)));
    for (const key of loginNames.keys()) if (!active.has(key)) loginNames.delete(key);
    if (![...active.keys()].some(key => !loginNames.has(key) || Date.now() - loginNames.get(key).at >= 60000)) return;
    const lookup = loginNamesController = new AbortController();
    try {
      const result = await request('/ixc/login-names', { signal:lookup.signal });
      if (lookup.signal.aborted) return;
      const byMac = new Map(Object.entries(result).map(([mac, names]) => [macKey(mac), names]));
      for (const key of active.keys()) loginNames.set(key, { names:byMac.get(key) || [], at:Date.now() });
      $('wireless-ixc-state').textContent = '';
    } catch (error) {
      if (lookup.signal.aborted) return;
      for (const key of active.keys()) {
        loginNames.set(key, { names:loginNames.get(key)?.names, error:error.message, at:Date.now() });
      }
      $('wireless-ixc-state').textContent = 'Consulta de logins PPPoE indisponível. Nova tentativa em até 60 segundos. ' + error.message;
    } finally {
      if (loginNamesController === lookup) {
        loginNamesController = null;
        wireless();
      }
    }
  }
  const wirelessTooltip = window.HostWirelessTooltip?.create();
  let wirelessSort = { key:null, direction:1 };
  let wirelessFilter = null;
  function wirelessSortValue(client, key) {
    if (key === 'signal') return signalPolicy.signal(client);
    if (key === 'quality') { const category = signalPolicy.category(client); return category < 0 ? null : category; }
    if (key.startsWith('avg-')) return client[key] == null ? null : Number(client[key]);
    const value = client[key] ?? (key === 'signal' ? client['signal-strength'] : null);
    if (value == null || value === '') return null;
    if (key === 'signal' || key === 'tx-ccq' || key === 'p-throughput' || key === 'distance') {
      const parsed = parseFloat(value); return Number.isFinite(parsed) ? parsed : null;
    }
    if (key === 'tx-rate' || key === 'rx-rate') {
      const match = String(value).match(/^([\d.]+)\s*([kmg]?)bps/i);
      return match ? Number(match[1]) * ({ '':1, k:1000, m:1000000, g:1000000000 }[match[2].toLowerCase()]) : null;
    }
    if (key === 'uptime') {
      const matches = [...String(value).matchAll(/([\d.]+)(ms|w|d|h|m|s)/g)];
      return matches.length ? matches.reduce((sum, match) => sum + Number(match[1]) * ({ w:604800, d:86400, h:3600, m:60, s:1, ms:0.001 }[match[2]]), 0) : null;
    }
    return String(value);
  }
  function sortedClients() {
    const namedClients = clients.filter(client => wirelessFilter === null || (wirelessFilter === 'down' ? client['connection-status'] === 'disconnected' : client['connection-status'] !== 'disconnected' && signalPolicy.category(client) === wirelessFilter))
      .map(client => ({ ...client, pppoe:pppoeName(client) }));
    if (!wirelessSort.key) {
      return namedClients.sort((a, b) => signalPolicy.category(b) - signalPolicy.category(a)
        || Number(Boolean(b['critical-alert'])) - Number(Boolean(a['critical-alert'])));
    }
    return namedClients.sort((a, b) => {
      const left = wirelessSortValue(a, wirelessSort.key), right = wirelessSortValue(b, wirelessSort.key);
      if (left == null || right == null) return left == null ? right == null ? 0 : 1 : -1;
      return wirelessSort.direction * (typeof left === 'number' ? left - right : left.localeCompare(right, 'pt-BR', { numeric:true, sensitivity:'base' }));
    });
  }
  function replaceRows(id, fragment, key) {
    const active = document.activeElement;
    const row = active?.closest?.('tr');
    const identity = row?.dataset[key];
    const within = row?.parentElement === $(id);
    const button = active?.tagName === 'BUTTON';
    $(id).replaceChildren(fragment);
    if (within && identity) {
      const replacement = Array.from($(id).children).find(item => item.dataset[key] === identity);
      (button ? replacement?.querySelector('button') : replacement)?.focus({ preventScroll:true });
    }
  }
  function wireless(measuredAt) {
    const fragment = document.createDocumentFragment();
    for (const client of sortedClients()) {
      const tr = document.createElement('tr');
      tr.dataset.clientMac = client['mac-address']; tr.dataset.clientInterface = client.interface;
      const severity = signalPolicy.category(client);
      tr.dataset.quality = String(severity);

      tr.dataset.connection = client['connection-status'] || 'connected';
      tr.setAttribute('aria-label', `${client['mac-address']} · ${client.quality || 'Avaliação indisponível'}${client['connection-status'] === 'disconnected' ? ' · Desconectado' : ''}${client['critical-alert'] ? ' · Crítico agora' : ''}`);
      const keys = ['mac-address', 'pppoe', 'interface', 'signal', 'avg-signal-to-noise', 'avg-tx-ccq', 'p-throughput', 'distance', 'uptime', 'avg-tx-rate', 'avg-rx-rate', 'connection-status'];
      keys.forEach((key, index) => {
        const td = document.createElement('td');
        let value = client[key] ?? (key === 'signal' ? client['signal-strength'] : null);
        if (key === 'p-throughput') {
          const throughput = value == null || value === '' ? NaN : Number(value);
          value = Number.isFinite(throughput) && throughput >= 0 ? number(throughput) : null;
        }
        if (key.startsWith('avg-') && value != null && (String(value).trim() === '' || !Number.isFinite(Number(value)))) value = null;
        if (key.startsWith('avg-') && value != null) {
          value = (['avg-signal', 'avg-signal-to-noise', 'avg-tx-ccq'].includes(key) ? tableRadioNumber(value) : number(Number(value))) + (key === 'avg-signal' ? ' dBm' : key === 'avg-signal-to-noise' ? ' dB' : key.endsWith('ccq') ? '%' : ' Mbps');
        }
        value ??= '—';
        td.title = String(value);
        if (index === 0) { const button = document.createElement('button'); button.type = 'button'; button.className = 'system-table-link'; button.textContent = value;
          const status = client['connection-status'] === 'disconnected' ? 'Desconectado'
            : !wirelessAvailable ? 'Dados da última leitura registrada' : client.quality || 'Indisponível';
          button.setAttribute('aria-haspopup', 'dialog');
          button.onclick = () => {
            wirelessTooltip?.hide();
            selectedClient = { mac:client['mac-address'], interface:client.interface };
            clientIdentity = null; identityGeneration++;
            wirelessBaseline = null; wirelessTraffic = []; wirelessQualitySamples = [];
            drawWirelessTraffic(true); drawWirelessQuality(true);
            clientPingChart?.clear('Aguardando medições');
            $('wireless-ping-values').dataset.measured = 'false';
            $('wireless-current-latency').textContent = $('wireless-current-loss').textContent = '—';
            $('wireless-updated-at').textContent = (client['observed-at'] || (wirelessAvailable && wirelessMeasuredAt)) ? new Date(Number(client['observed-at'] || wirelessMeasuredAt)).toLocaleString('pt-BR') : '—';
            wirelessDetails(client);
            const live = wirelessAvailable && client['connection-status'] !== 'disconnected';
            if (live) wirelessBandwidth(client, wirelessMeasuredAt);
            else {
              $('wireless-download').textContent = $('wireless-upload').textContent = 'Indisponível';
              $('wireless-traffic-state').textContent = status;
            }
            $('wireless-live-state').textContent = live ? '' : status;
            $('wireless-modal').showModal();
            if (live) {
              loadClientIdentity();
              startClientPing();
            } else {
              $('wireless-ping-state').textContent = '';
              $('wireless-ping-retry').hidden = true;
            }
          }; td.append(button);
        } else if (key === 'connection-status') {
          const state = client[key] || 'connected';
          td.textContent = state === 'connected' ? 'UP' : state === 'disconnected' ? 'DOWN' : '—';
          td.dataset.state = state;
          td.title = client['observed-at'] ? new Date(Number(client['observed-at'])).toLocaleString('pt-BR') : td.textContent;
        } else if (key === 'signal') {
          const bars = document.createElement('span'); bars.className = 'signal-bars'; bars.setAttribute('aria-hidden', 'true');
          for (let i = 0; i < 4; i++) bars.append(document.createElement('i'));
          td.className = 'signal-cell'; td.append(bars, document.createTextNode(signalPolicy.signal(client) == null ? '—' : tableRadioNumber(signalPolicy.signal(client)) + ' dBm'));
        } else { td.textContent = value; if (key === 'pppoe') td.title = client['radio-name'] || client.comment || client.name || ''; }
        const metric = key === 'signal' ? key : key.startsWith('avg-') ? key.slice(4) : null;
        if (metric !== 'tx-ccq' && metric && client[metric + '-severity'] != null) td.dataset.level = client[metric + '-severity'];
        tr.append(td);
      });
      wirelessTooltip?.bind(tr, client, wirelessAvailable);
      tr.tabIndex = 0; tr.onclick = event => { if (event.pointerType !== 'touch' && event.target.tagName !== 'BUTTON') tr.querySelector('button')?.click(); };
      tr.onkeydown = event => { if (event.target === tr && ['Enter', ' '].includes(event.key)) { event.preventDefault(); tr.querySelector('button')?.click(); } };
      fragment.append(tr);
    }
    replaceRows('wireless-clients', fragment, 'clientMac');
    wirelessTooltip?.update(clients, $('wireless-clients').children, wirelessAvailable);
    if ($('wireless-modal').open && selectedClient) {
      const selected = clients.find(c => macKey(c['mac-address']) === macKey(selectedClient.mac));
      if (wirelessAvailable && selected && selected['connection-status'] !== 'disconnected') {
        wirelessDetails(selected);
        if (typeof measuredAt === 'number') wirelessBandwidth(selected, measuredAt);
        $('wireless-live-state').textContent = '';
      } else {
        if (!liveEnabled) return;
        resetWirelessBandwidth('Cliente desconectado.');
        wirelessQualityChart({}, measuredAt);
        $('wireless-live-state').textContent = 'Este cliente não consta mais na lista de conectados.';
      }
    }
  }
  function interfaceRate(value) {
    if (!Number.isFinite(value) || value < 0) return '—';
    const unit = Math.min(3, Math.floor(Math.log10(Math.max(1, value)) / 3));
    return (value / 1000 ** unit).toLocaleString('pt-BR', { maximumFractionDigits:2 }) + ' ' + ['bps', 'kbps', 'Mbps', 'Gbps'][unit];
  }
  function createLiveChart({ chartId, series, axis, gap = Infinity }) {
    const container = $(chartId), tooltip = window.ChartTooltip.create();
    let svg = null, pointer = null, cursor = null;
    return (samples, reset = false) => {
      if (reset) {
        svg = pointer = cursor = null;
        tooltip.hidden = true;
      }
      const ns = 'http://www.w3.org/2000/svg';
      if (!svg) {
        svg = document.createElementNS(ns, 'svg');
        svg.setAttribute('role', 'img');
        svg.setAttribute('aria-label', 'Use as setas para consultar as amostras.');
        svg.setAttribute('tabindex', '0');
        container.replaceChildren(svg, tooltip);
      }
      const width = container.getBoundingClientRect?.().width || 760;
      const left = 72, right = width - (axis ? 34 : 12), top = 12, bottom = 154;
      const height = 178;
      svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
      svg.replaceChildren();
      const node = (tag, attributes, text, parent = svg) => {
        const el = document.createElementNS(ns, tag);
        for (const [key, value] of Object.entries(attributes)) el.setAttribute(key, value);
        if (text != null) el.textContent = text;
        parent.append(el);
        return el;
      };
      const values = samples.flatMap(point => series.map(({key}) => point[key])).filter(Number.isFinite);
      const ceiling = Math.max(1, ...values) * 1.1;
      const magnitude = 10 ** Math.floor(Math.log10(ceiling));
      const max = Math.ceil(ceiling / magnitude) * magnitude;
      const scale = axis?.(samples) ?? { low:0, high:max, format:interfaceRate };
      const first = samples[0]?.at ?? 0, last = samples.at(-1)?.at ?? first;
      const x = at => last === first ? left : left + (at - first) / (last - first) * (right - left);
      for (let i = 0; i <= 4; i++) {
        const y = bottom - i / 4 * (bottom - top);
        node('path', { d:`M${left} ${y}H${right}`, class:'host-live-grid' });
        node('text', { x:2, y:y + 4 }, scale.format(scale.low + (scale.high - scale.low) * i / 4));
        if (axis) node('text', { x:right + 4, y:y + 4 }, i * 25 + '%');
      }
      const time = at => new Date(at).toLocaleTimeString('pt-BR');
      if (samples.length) node('text', { x:left, y:height - 5 }, time(first));
      if (last !== first) node('text', { x:right, y:height - 5, 'text-anchor':'end' }, time(last));

      const defs = node('defs', {});
      for (const {key, color, percent} of series) {
        const id = chartId === 'traffic-chart' ? `interface-fill-${key}` : `${chartId}-fill-${key}`;
        const y = value => bottom - (percent ? value / 100 : (value - scale.low) / (scale.high - scale.low)) * (bottom - top);
        const gradient = node('linearGradient', { id, x2:0, gradientUnits:'userSpaceOnUse',
          x1:0, y1:top, y2:bottom }, null, defs);
        node('stop', { offset:0, 'stop-color':color, 'stop-opacity':0.22 }, null, gradient);
        node('stop', { offset:1, 'stop-color':color, 'stop-opacity':0 }, null, gradient);
        let path = '', start = null, previous = null;
        const finishSegment = () => {
          if (!previous) return;
          if (start === previous) {
            node('circle', { cx:start.x, cy:start.y, r:2, fill:color });
          } else {
            node('path', { d:`${path}L${previous.x},${bottom}L${start.x},${bottom}Z`, fill:`url(#${id})` });
            node('path', { d:path, fill:'none', stroke:color, 'stroke-width':2 });
          }
          start = previous = null;
        };
        for (const point of samples) {
          if (!Number.isFinite(point[key])) {
            finishSegment();
            continue;
          }
          if (previous && point.at - previous.at > gap) finishSegment();
          const current = { at:point.at, x:x(point.at), y:y(point[key]) };
          if (previous) {
            const mid = (previous.x + current.x) / 2;
            path += `C${mid},${previous.y} ${mid},${current.y} ${current.x},${current.y} `;
          } else {
            start = current;
            path = `M${current.x},${current.y} `;
          }
          previous = current;
        }
        finishSegment();
      }

      const guide = node('line', { y1:top, y2:bottom, class:'host-live-guide', visibility:'hidden' });
      const dismiss = () => {
        pointer = cursor = null;
        guide.setAttribute('visibility', 'hidden');
        tooltip.hidden = true;
      };
      const inspect = (index, position) => {
        const point = samples[index];
        if (!point) return;
        guide.setAttribute('x1', position);
        guide.setAttribute('x2', position);
        guide.setAttribute('visibility', 'visible');
        window.ChartTooltip.render(tooltip, {
          from:point.at,
          rows:series.map(({key, label, color, format}) => ({label, color, value:format(point[key])})),
        });
        const bounds = svg.getBoundingClientRect();
        window.ChartTooltip.position(tooltip, bounds.left + position / width * bounds.width, pointer?.clientY ?? bounds.top + 12);
      };
      const inspectPointer = ({clientX}) => {
        const bounds = svg.getBoundingClientRect();
        const position = Math.min(right, Math.max(left, (clientX - bounds.left) / bounds.width * width));
        const at = first + (position - left) / (right - left) * (last - first);
        const index = samples.reduce((best, point, i) =>
          Math.abs(point.at - at) < Math.abs(samples[best].at - at) ? i : best, 0);
        inspect(index, position);
      };
      svg.onmousemove = event => {
        cursor = null;
        pointer = {clientX:event.clientX, clientY:event.clientY};
        inspectPointer(pointer);
      };
      svg.onmouseleave = dismiss;
      svg.onblur = dismiss;
      svg.onkeydown = event => {
        if (event.key === 'Escape' && tooltip.hidden) return;
        if (!samples.length || !['ArrowLeft', 'ArrowRight', 'Escape'].includes(event.key)) return;
        event.preventDefault();
        if (event.key === 'Escape') {
          dismiss();
          return;
        }
        pointer = null;
        const index = cursor == null ? samples.length - 1 : samples.findIndex(point => point.at >= cursor);
        const next = Math.max(0, Math.min(samples.length - 1, index + (event.key === 'ArrowLeft' ? -1 : 1)));
        cursor = samples[next].at;
        inspect(next, x(cursor));
      };
      if (pointer != null) inspectPointer(pointer);
      else if (cursor != null) {
        const index = samples.findIndex(point => point.at >= cursor);
        if (index >= 0) inspect(index, x(samples[index].at));
      }
    };
  }

  const trafficSeries = (download, upload) => [
    { key:download, label:'Download', color:'var(--cyan)', format:interfaceRate },
    { key:upload, label:'Upload', color:'var(--success)', format:interfaceRate },
  ];
  const wirelessTrafficPlot = createLiveChart({
    chartId:'wireless-traffic-chart',
    series:trafficSeries('download', 'upload'),
  });
  const signalValue = (value, unit) => Number.isFinite(value) ? radioNumber(value) + unit : '—';
  const wirelessQualityPlot = createLiveChart({
    chartId:'wireless-quality-chart',
    series:[
      { key:'signal', label:'Sinal', color:'var(--cyan)', format:value => signalValue(value, ' dBm') },
      { key:'ccq', label:ccqLabel, color:'var(--success)', format:value => signalValue(value, '%'), percent:true },
    ],
    axis:samples => {
      const signals = samples.map(point => point.signal).filter(Number.isFinite);
      return {
        low:Math.min(-90, ...signals.map(value => Math.floor(value / 10) * 10 - 10)),
        high:Math.max(-50, ...signals.map(value => Math.ceil(value / 10) * 10 + 10)),
        format:value => number(value) + ' dBm',
      };
    },
    gap:2500,
  });
  function drawWirelessTraffic(reset) { wirelessTrafficPlot(wirelessTraffic, reset); }
  function drawWirelessQuality(reset) { wirelessQualityPlot(wirelessQualitySamples, reset); }
  if (typeof ResizeObserver !== 'undefined') {
    const redraw = new Map([
      [$('wireless-traffic-chart'), () => { if ($('wireless-modal').open) drawWirelessTraffic(); }],
      [$('wireless-quality-chart'), () => { if ($('wireless-modal').open) drawWirelessQuality(); }],
    ]);
    const observer = new ResizeObserver(entries => {
      for (const { target } of entries) redraw.get(target)();
    });
    for (const chart of redraw.keys()) observer.observe(chart);
    window.addEventListener('pagehide', () => observer.disconnect());
  }
  function liveModalOpen() {
    return $('wireless-modal').open;
  }
  function livePollingEnabled() {
    return liveEnabled && (!document.hidden || liveModalOpen());
  }
  async function poll() {
    if (!livePollingEnabled()) return;
    const ownGeneration = generation;
    const connecting = root.dataset.api === 'connecting';
    globalThis.TableState?.loading('wireless-clients');
    controller = new AbortController();
    try {
      let overview, overviewError;
      try {
        if (Date.now() - overviewAt >= 10000) {
          overview = await request('/overview', { signal:controller.signal });
          if (generation !== ownGeneration) return;
          if (connecting && overview.warning?.trim()) throw new Error(overview.warning);
          renderOverview(overview);
          overviewAt = Date.now();
        }
      } catch (error) {
        if (error.name === 'AbortError' || generation !== ownGeneration) return;
        if (connecting) throw error;
        overviewError = error;
      }
      const result = await request('/panel/wireless', { signal:controller.signal });
      if (generation !== ownGeneration) return;
      if (!result || result.warning?.trim()) throw new Error(result?.warning || 'Registration Table indisponível');
      wirelessAvailable = true;
      clients = result.rows;
      wirelessMeasuredAt = result.measuredAt;
      signalSummary();
      wireless(result.measuredAt);
      globalThis.TableState?.done('wireless-clients');
      if (overviewError) throw overviewError;
      loadLoginNames();
      lastValidAt = result.measuredAt;
      if (root.dataset.api !== 'online') window.notify?.('Conexão com o Access Point estabelecida.');
      root.dataset.api = 'online';
      updateConnectButtons();
      equipmentState();
      $('equipment-api').textContent = 'Conexão estabelecida';
      $('host-updated').textContent = 'Última leitura válida: ' + (lastValidAt ? new Date(lastValidAt).toLocaleString('pt-BR') : '—');
    } catch (error) {
      if (error.name !== 'AbortError' && generation === ownGeneration) {
        if ($('wireless-modal').open) { resetWirelessBandwidth('Consulta de tráfego indisponível.'); $('wireless-live-state').textContent = 'Atualização indisponível · dados anteriores podem estar desatualizados'; }
        liveEnabled = false;
        wirelessAvailable = false;
        wirelessTooltip?.hide();
        globalThis.TableState?.error('wireless-clients', error.message);
        window.notify?.('Falha ao conectar ao Access Point. ' + error.message, 'error');
        root.dataset.api = 'unavailable';
        updateConnectButtons();
        equipmentState();
        $('equipment-api').textContent = 'Conexão indisponível';
      }
    } finally { if (generation === ownGeneration && livePollingEnabled()) liveTimer = setTimeout(poll, 1000); }
  }
  function renderOverview(snapshot, savedModel) {
    const resource = snapshot?.rows[0] || {};
    details('resource-details', { ...resource, frequency:resource.channel || resource.frequency },
      ['identity','board-name','version','uptime','cpu-load','free-memory','total-memory','frequency','ssid']);
    $('equipment-model').textContent = resource['board-name'] || savedModel || 'Access Point';
  }
  async function loadSavedReadings() {
    const ownGeneration = generation;
    globalThis.TableState?.loading('wireless-clients');
    $('ap-connect-wireless').disabled = true;
    try {
      const saved = await request('/panel/latest');
      if (generation !== ownGeneration) return;
      renderOverview(saved.overview, saved.model);
      if (saved.wireless) {
        clients = saved.wireless.rows;
        wirelessMeasuredAt = saved.wireless.measuredAt;
      }
      signalSummary();
      wireless();
      globalThis.TableState?.done('wireless-clients');
      lastValidAt = Math.max(saved.overview?.measuredAt || 0, wirelessMeasuredAt || 0);
      $('host-updated').textContent = 'Última leitura válida: ' + (lastValidAt ? new Date(lastValidAt).toLocaleString('pt-BR') : '—');
      $('equipment-api').textContent = lastValidAt ? 'Dados da última leitura' : 'Sem leitura registrada';
    } catch (error) {
      if (generation !== ownGeneration) return;
      $('equipment-api').textContent = 'Leitura registrada indisponível';
      globalThis.TableState?.error('wireless-clients', error.message);
      window.notify?.(error.message, 'error');
    } finally { if (generation === ownGeneration) $('ap-connect-wireless').disabled = false; }
  }
  const connectButtons = [$('ap-connect-wireless')];
  function updateConnectButtons() {
    const connected = root.dataset.api === 'online';
    for (const button of connectButtons) {
      button.disabled = root.dataset.api === 'connecting';
      button.querySelector('span').textContent = connected ? 'Desconectar' : 'Conectar';
      button.querySelector('use').setAttribute('href', connected ? '/icons.svg#plug-off' : '/icons.svg#refresh');
    }
  }
  function disconnect() {
    liveEnabled = false;
    wirelessAvailable = false;
    generation++;
    controller?.abort();
    loginNamesController?.abort();
    loginNamesController = null;
    clearTimeout(liveTimer);
    stopClientPing();
    wirelessTooltip?.hide();
    root.dataset.api = 'disconnected';
    updateConnectButtons();
    equipmentState();
    signalSummary();
    wireless();
    globalThis.TableState?.done('wireless-clients');
    $('equipment-api').textContent = 'Desconectado';
  }
  function toggleConnection() {
    if (root.dataset.api === 'online') {
      disconnect();
      return;
    }
    if (liveEnabled) return;
    liveEnabled = true;
    root.dataset.api = 'connecting';
    updateConnectButtons();
    overviewAt = 0;
    $('equipment-api').textContent = 'Conexão em andamento';
    poll();
  }
  for (const button of connectButtons) button.onclick = toggleConnection;
  function restart() {
    if (!liveEnabled || root.dataset.api === 'connecting') return;
    generation++; controller?.abort(); clearTimeout(liveTimer); poll();
  }
  $('wireless-modal-close').onclick = () => $('wireless-modal').close();
  $('wireless-modal-dismiss').onclick = $('wireless-modal-close').onclick;
  $('wireless-modal').onclose = () => {
    identityGeneration++; clientIdentity = null; identityRadio = null;
    $('wireless-client-name').textContent = '';
    $('wireless-client-ip').replaceChildren();
    $('wireless-client-plan').textContent = '';
    stopClientPing();
    clientPingChart?.clear('Aguardando medições');
    const previous = selectedClient;
    selectedClient = null; wirelessBaseline = null; wirelessTraffic = [];
    const row = Array.from($('wireless-clients').children).find(item => macKey(item.dataset.clientMac) === macKey(previous?.mac));
    row?.querySelector('button')?.focus({ preventScroll:true });
    restart();
  };
  $('wireless-modal').onclick = event => {
    if (event.target !== $('wireless-modal')) return;
    const bounds = $('wireless-modal').getBoundingClientRect();
    if (event.clientX < bounds.left || event.clientX > bounds.right || event.clientY < bounds.top || event.clientY > bounds.bottom) $('wireless-modal').close();
  };
  document.querySelectorAll('[data-wireless-sort]').forEach(button => {
    button.onclick = () => {
      const key = button.dataset.wirelessSort;
      wirelessSort = { key, direction:wirelessSort.key === key ? -wirelessSort.direction : 1 };
      document.querySelectorAll('[data-wireless-sort]').forEach(item => {
        const active = item.dataset.wirelessSort === key;
        item.closest('th').setAttribute('aria-sort', active ? wirelessSort.direction === 1 ? 'ascending' : 'descending' : 'none');
      });
      wireless();
    };
  });
  document.addEventListener('visibilitychange', () => {
    if (!liveEnabled || root.dataset.api === 'connecting' || liveModalOpen()) return;
    if (document.hidden) {
      generation++; controller?.abort(); clearTimeout(liveTimer);
    } else restart();
  });
  window.addEventListener('pagehide', () => { generation++; controller?.abort(); historyController?.abort(); clearTimeout(liveTimer); clearInterval(historyTimer); });
  historyTimer = setInterval(() => { if (!document.hidden) history(true); }, 60000);
  history(); loadSavedReadings();
})();
