(() => {
  'use strict';
  const format = (n, unit = '') => n == null ? 'Indisponível' : `${Number(n).toLocaleString('pt-BR', { maximumFractionDigits: 2 })} ${unit}`.trim();
  const date = n => n == null ? '—' : new Date(Number(n)).toLocaleString('pt-BR');
  function overviewFields(client) {
    const c = client.latest, data = c?.data || {}, seen = client.lastSeen || {};
    return [['MAC', c?.mac || seen.mac || '-'], ['Login', client.login || '-'],
      ['IP (última coleta)', data['ip-address'] || '-'], ['Tempo conectado', data.uptime || '-']];
  }
  const historyMetric = (n, unit) => n == null ? '—' : format(n, unit);
  function historyValues(c) {
    const v = tableValues({ latest:c });
    return [date(c.observed_to), c.data?.apName || c.host_id || '—', historyMetric(v.signal, 'dBm'),
      v.statusLabel === '-' ? '—' : v.statusLabel, historyMetric(v.ccq, '%'), historyMetric(v.latency, 'ms'), historyMetric(v.loss, '%')];
  }
  function collectionFields(c) {
    const d = c.data || {}, v = tableValues({ latest:c }), test = c.latency;
    const detailMetric = (n, unit) => n == null ? '-' : format(n, unit);
    const values = [['AP', d.apName || c.host_id || '-'], ['Data da coleta', date(c.observed_to)],
      ['Início da observação', date(c.observed_from)], ['Fim da observação', date(c.observed_to)],
      ['MAC', c.mac || '-'], ['IP', d['ip-address'] || '-'], ['Interface', d.interface || '-'],
      ['Login observado', d.observedLogin || '-'], ['Nome do rádio', d['radio-name'] || '-'],
      ['Tempo conectado', d.uptime || '-'], ['Distância', d.distance == null ? '-' : `${d.distance} km`],
      ['Sinal', detailMetric(v.signal, 'dBm')], ['Conexão', v.statusLabel], ['SNR', detailMetric(v.snr, 'dB')], ['TX CCQ', detailMetric(v.ccq, '%')], ['Latência', detailMetric(v.latency, 'ms')], ['Perda de pacote', detailMetric(v.loss, '%')]];
    for (const [key, label, unit] of [['p-throughput','P Throughput','Mbps'], ['tx-rate','TX','Mbps'], ['rx-rate','RX','Mbps']]) {
      const n = d.metrics?.[key]?.mean; values.push([label, n == null ? '-' : format(n, unit)]);
    }
    for (const [key, label] of [['signal','Sinal'], ['signal-to-noise','SNR'], ['tx-ccq','TX CCQ'], ['p-throughput','P Throughput'], ['tx-rate','TX'], ['rx-rate','RX']])
      values.push([`Amostras de ${label}`, d.metrics?.[key]?.count ?? '-']);
    values.push(['Total de leituras', d.sampleCount ?? '-'], ['Motivo da conexão', d.connectionDiagnosis?.reason || '-'],
      ['Resumo do diagnóstico', d.connectionDiagnosis?.summary || '-'], ['Horário do diagnóstico', date(d.connectionDiagnosis?.at)],
      ['Horário do teste', test ? date(test.tested_at) : '-'], ['IP testado', test?.data.ip || '-'],
      ['Respostas', test?.data.replies ?? '-'], ['Pacotes perdidos', test?.data.lost ?? '-'], ['Resultados ICMP', test?.data.total ?? '-']);
    return values;
  }
  function observationPeriod(collection) {
    const start = collection.observed_from, end = collection.observed_to;
    if (start == null || end == null) return '—';
    const first = new Date(Number(start)), last = new Date(Number(end));
    const sameDay = first.toDateString() === last.toDateString();
    return sameDay ? `${first.toLocaleTimeString('pt-BR')} – ${last.toLocaleTimeString('pt-BR')}` : `${date(start)} – ${date(end)}`;
  }
  function icmpDetails(collection) {
    if (collection.latency == null) return { message:'Teste ICMP não realizado nesta coleta.', fields:[], unavailable:[] };
    const test = collection.latency, data = test.data || {};
    const candidates = [['Horário do teste', test.tested_at, value => date(value)], ['IP testado', data.ip],
      ['Latência', data.latency, value => format(value, 'ms')], ['Perda de pacote', data.loss, value => format(value, '%')],
      ['Respostas', data.replies], ['Pacotes perdidos', data.lost], ['Resultados ICMP', data.total]];
    const present = ([, value]) => value != null && value !== '';
    return { message:'', fields:candidates.filter(present).map(([label, value, formatter]) => [label, formatter ? formatter(value) : value]),
      unavailable:candidates.filter(entry => !present(entry)).map(([label]) => label) };
  }
  function paginateClients(rows, requestedPage) {
    const pageSize = 50, total = rows.length;
    const page = Math.max(1, Math.min(requestedPage, Math.max(1, Math.ceil(total / pageSize))));
    return { page, total, start:total ? (page - 1) * pageSize + 1 : 0, end:Math.min(page * pageSize, total),
      rows:rows.slice((page - 1) * pageSize, page * pageSize), previous:page > 1, next:page * pageSize < total };
  }
  function tableValues(client) {
    const c = client.latest;
    const severity = c?.data.connectionSeverity;
    const status = severity == null ? 'unknown' : severity === 0 ? 'normal' : severity === 3 ? 'critical' : 'attention';
    const mac = client.provisional_mac || c?.mac || client.lastSeen?.mac || '-';
    return { client: client.login || mac, mac,
      ap: c?.data.apName || client.lastSeen?.host_name || client.lastSeen?.host_id || null,
      apId: c?.host_id || client.lastSeen?.host_id || null, observed: c?.observed_to ?? null,
      status, statusLabel: severity == null ? '-' : (c?.data.connectionDiagnosis?.label || ['Normal', 'Atenção', 'Ruim', 'Crítico'][severity] || '-'), signal: c?.data.metrics?.signal?.mean ?? null, snr: c?.data.metrics?.['signal-to-noise']?.mean ?? null,
      ccq: c?.data.metrics?.['tx-ccq']?.mean ?? null, latency: c?.latency?.data.latency ?? null, loss: c?.latency?.data.loss ?? null };
  }
  function compareClients(a, b, key, direction) {
    let left = tableValues(a)[key], right = tableValues(b)[key];
    if (key === 'status') { const order = { normal:0, attention:1, critical:2, unknown:null }; left = order[left]; right = order[right]; }
    if (left == null || right == null) return left == null ? (right == null ? 0 : 1) : -1;
    return direction * (typeof left === 'number' ? left - right : String(left).localeCompare(String(right), 'pt-BR', { numeric:true, sensitivity:'base' }));
  }
  function filterClients(clients, selectedClients, aps, statuses, groups = new Set(), loginStatus = null, macs = new Set()) {
    return clients.filter(client => {
      const values = tableValues(client);
      return (!selectedClients.size || selectedClients.has(client.id)) && (!aps.size || aps.has(values.apId))
        && (!statuses.size || statuses.has(values.status))
        && (!macs.size || macs.has(values.mac))
        && (!loginStatus || Boolean(client.login) === (loginStatus === 'linked'))
        && (!groups.size || (client.groups || []).some(group => groups.has(group.id)));
    });
  }
  if (typeof module !== 'undefined') module.exports = { format, tableValues, compareClients, filterClients, overviewFields, historyValues, collectionFields, paginateClients, observationPeriod, icmpDetails };
  if (typeof document === 'undefined') return;
  const $ = id => document.getElementById(id);
  let clients = [], selected, page = 0, generation = 0, trigger;
  let loginStatus = null;
  const addLogin = $('radio-client-add-login');
  const macColumn = $('radio-mac-column');
  async function request(path = '', body) {
    const headers = {};
    const token = document.querySelector('meta[name="_csrf"]')?.content;
    const header = document.querySelector('meta[name="_csrf_header"]')?.content;
    if (token && header) headers[header] = token;
    if (body) headers['Content-Type'] = 'application/json';
    const response = await fetch('/api/clients/radio' + path, { cache: 'no-store', headers, method: body ? 'POST' : 'GET', body: body ? JSON.stringify(body) : undefined });
    const data = await response.json();
    if (!response.ok) throw new Error(data.message || data.detail || 'Não foi possível carregar os dados.');
    if (Array.isArray(data)) {
      const total = response.headers?.get?.('X-Total-Count');
      if (total != null) data.totalCount = Number(total);
    }
    return data;
  }
  async function copyDetails(value, message) {
    const state = $('radio-dialog-state');
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(value);
      } else {
        // The local dashboard can also be served over HTTP.
        const field = document.createElement('textarea');
        const previousFocus = document.activeElement;
        field.className = 'radio-copy-buffer';
        field.readOnly = true;
        field.value = value;
        $('radio-dialog').append(field);
        try {
          field.select();
          if (!document.execCommand('copy')) throw new Error('Clipboard unavailable');
        } finally {
          field.remove();
          previousFocus?.focus({ preventScroll: true });
        }
      }
      state.textContent = message;
      state.classList.add('radio-copy-success');
    } catch {
      state.textContent = 'Não foi possível copiar. Selecione e copie o valor.';
      state.classList.remove('radio-copy-success');
    }
  }
  const hasFieldValue = value => value != null && !['', '-', '—'].includes(String(value).trim());
  function description(client) {
    const dl = document.createElement('dl');
    dl.className = 'client-dialog-summary';
    for (const [label, value] of overviewFields(client)) {
      const dt = document.createElement('dt'), dd = document.createElement('dd');
      const property = document.createElement('div');
      dt.textContent = label;
      const text = document.createElement('span'); text.textContent = value; dd.append(text);
      if (['MAC', 'Login'].includes(label)) {
        const copy = document.createElement('button'); copy.type = 'button';
        copy.className = 'system-button system-button-icon-only'; copy.title = label === 'Login' ? 'Copiar login' : 'Copiar MAC';
        copy.setAttribute('aria-label', copy.title); copy.disabled = !hasFieldValue(value);
        const icon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
        icon.setAttribute('class', 'ui-icon'); icon.setAttribute('aria-hidden', 'true');
        const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
        use.setAttribute('href', '/icons.svg#copy'); icon.append(use); copy.append(icon);
        copy.onclick = () => copyDetails(value, `${label} copiado.`);
        dd.append(copy);
      }
      property.append(dt, dd); dl.append(property);
    }
    return dl;
  }
  function addSignalBars(cell, collection) {
    if (collection?.data.metrics?.signal?.mean == null) return;
    const level = collection.data.signalSeverity;
    const bars = document.createElement('span'); bars.className = 'signal-bars signal-bars-trailing'; bars.setAttribute('aria-hidden', 'true');
    if (level != null) bars.dataset.level = level;
    for (let i = 0; i < 4; i++) { const bar = document.createElement('i'); bar.dataset.inactive = String(level != null && i >= 4 - level); bars.append(bar); }
    const value = document.createElement('span'); value.textContent = cell.textContent;
    const content = document.createElement('span'); content.className = 'signal-value-with-bars';
    content.append(value, bars); cell.replaceChildren(content);
  }
  let sortKey = 'client', direction = 1, clientPage = 1;
  const pickers = new Map();
  const marked = kind => new Set([...$('incident-radio-' + kind).selectedOptions].map(option => option.value));
  function setupPicker(kind, choices, allLabel, selectedLabel) {
    const select = $('incident-radio-' + kind), previous = marked(kind);
    pickers.get(kind)?.dispose();
    select.replaceChildren(...choices.map(([value, label]) => {
      const option = document.createElement('option'); option.value = value; option.textContent = label; option.selected = previous.has(value); return option;
    }));
    $('incident-radio-' + kind + '-options').replaceChildren();
    pickers.set(kind, window.setupMultiPicker('radio-' + kind, select, allLabel, () => { clientPage = 1; render(); }, { allText:allLabel, selectedLabel, preserveSelection:true }));
  }
  function setupFilters() {
    const groups = new Map(clients.flatMap(client => (client.groups || []).map(group => [group.id, group.name])));
    setupPicker('group', [...groups].sort((a, b) => a[1].localeCompare(b[1], 'pt-BR')), 'Todos os grupos de hosts', 'grupos selecionados');
    setupPicker('client', clients.map(c => [c.id, c.login || c.provisional_mac || c.lastSeen?.mac || '-']), 'Todos os clientes', 'clientes selecionados');
    const aps = new Map(clients.map(c => { const v = tableValues(c); return [v.apId, v.ap]; }).filter(([id]) => id));
    setupPicker('ap', [...aps].sort((a, b) => a[1].localeCompare(b[1], 'pt-BR')), 'Todos os APs', 'APs selecionados');
    if (macColumn) {
      const macs = [...new Set(clients.map(client => tableValues(client).mac))].filter(mac => mac !== '-').sort();
      setupPicker('mac', macs.map(mac => [mac, mac]), 'Todos os MACs', 'MACs selecionados');
    }
    setupPicker('status', [['normal','Normal'], ['attention','Atenção'], ['critical','Crítico'], ['unknown','Sem informação']], 'Todas as conexões', 'condições selecionadas');
  }
  const tableFormat = (value, unit = '') => value == null ? '-' : format(value, unit);
  const selectAll = $('radio-select-all');
  const deleteButton = $('radio-delete');
  const clientDeleteButton = $('radio-client-delete');
  const clientRows = $('radio-rows');
  let deleting = false;
  const rowBoxes = () => [...clientRows.querySelectorAll('input[type="checkbox"]')];
  function updateSelection() {
    if (!selectAll) return;
    const boxes = rowBoxes();
    const count = boxes.filter(box => box.checked).length;
    selectAll.checked = count > 0 && count === boxes.length;
    selectAll.indeterminate = count > 0 && !selectAll.checked;
    selectAll.disabled = deleting || boxes.length === 0;
    deleteButton.disabled = deleting || count === 0;
    clientDeleteButton.disabled = deleting;
    for (const box of boxes) box.disabled = deleting;
  }
  selectAll?.addEventListener('change', () => {
    for (const box of rowBoxes()) box.checked = selectAll.checked;
    updateSelection();
  });
  clientRows.addEventListener('change', updateSelection);
  async function deleteClients(ids, message) {
    if (deleting || !ids.length || !window.confirm(message)) return;
    const dialog = $('radio-dialog');
    deleting = true;
    updateSelection();
    try {
      const { deleted } = await request('/excluir', { ids });
      const removed = new Set(ids);
      if (dialog.open && removed.has(selected?.id)) dialog.close();
      clients = clients.filter(client => !removed.has(client.id));
      setupFilters();
      render();
      window.notify(`Clientes Rádio excluídos: ${deleted}.`);
    } catch (error) {
      if (dialog.open && ids.includes(selected?.id)) $('radio-dialog-state').textContent = error.message;
      else window.notify(error.message, 'error');
    } finally {
      deleting = false;
      updateSelection();
    }
  }
  deleteButton?.addEventListener('click', () => {
    const ids = rowBoxes().filter(box => box.checked).map(box => box.value);
    deleteClients(ids, `Deseja excluir os ${ids.length} cliente(s) Rádio selecionado(s) e seus históricos?`);
  });
  clientDeleteButton?.addEventListener('click', () => {
    if (!selected) return;
    const name = selected.login || selected.provisional_mac || selected.lastSeen?.mac || 'Cliente Rádio';
    deleteClients([selected.id], `Deseja excluir ${name} e seu histórico?`);
  });
  function render() {
    const macs = macColumn ? marked('mac') : new Set();
    const visible = filterClients(clients, marked('client'), marked('ap'), marked('status'), marked('group'), loginStatus, macs)
      .sort((a, b) => compareClients(a, b, sortKey, direction));
    const pagination = paginateClients(visible, clientPage); clientPage = pagination.page;
    clientRows.replaceChildren(...pagination.rows.map(client => {
      const row = document.createElement('tr'), v = tableValues(client);
      if (selectAll) {
        const cell = document.createElement('td'), checkbox = document.createElement('input');
        cell.className = 'table-selection-cell';
        checkbox.type = 'checkbox';
        checkbox.value = client.id;
        checkbox.setAttribute('aria-label', `Selecionar cliente ${v.client}`);
        cell.append(checkbox);
        row.append(cell);
      }
      const heading = document.createElement('th'), link = document.createElement('a');
      heading.scope = 'row'; link.href = '#radio-dialog'; link.className = 'availability-host-name'; link.textContent = v.client;
      link.dataset.clientId = client.id;
      link.setAttribute('aria-haspopup', 'dialog'); link.setAttribute('aria-controls', 'radio-dialog');
      link.onclick = event => { event.preventDefault(); open(client, link); }; heading.append(link); row.append(heading);
      if (macColumn) {
        const cell = document.createElement('td');
        cell.textContent = v.mac;
        row.append(cell);
      }
      const values = [v.ap || '-', v.observed == null ? '-' : date(v.observed), v.statusLabel,
        tableFormat(v.signal, 'dBm'), tableFormat(v.snr, 'dB'), tableFormat(v.ccq, '%'), tableFormat(v.latency, 'ms'), tableFormat(v.loss, '%')];
      const cells = values.map(value => {
        const cell = document.createElement('td');
        cell.textContent = value;
        return cell;
      });
      if (v.apId && v.ap) {
        const apLink = document.createElement('a');
        apLink.className = 'system-table-link';
        apLink.href = `/ap/${encodeURIComponent(v.apId)}`;
        apLink.textContent = v.ap;
        apLink.title = v.ap;
        cells[0].replaceChildren(apLink);
        window.HostMenu.attach(apLink, cells[0], {
          hostId: v.apId,
          ip: client.apIp,
          fallbackUrl: apLink.href,
          availabilityUrl: `/disponibilidade?hostId=${encodeURIComponent(v.apId)}`,
          canConfigure: Boolean($('host-dialog')),
        });
      }
      addSignalBars(cells[3], client.latest);
      cells[3].dataset.connection = v.status;
      row.append(...cells);
      return row;
    }));
    document.querySelectorAll('[data-radio-sort]').forEach(button => {
      const active = button.dataset.radioSort === sortKey;
      button.closest('th').setAttribute('aria-sort', active ? (direction === 1 ? 'ascending' : 'descending') : 'none');
    });
    updateSelection();
    globalThis.TableState?.done('radio-rows');
    TablePagination.render('radio-pagination', clientPage, 50, pagination.total, target => { clientPage = target; render(); });
  }
  async function load() {
    globalThis.TableState?.loading('radio-rows');
    try { clients = await request(); setupFilters(); render(); } catch (error) { globalThis.TableState?.error('radio-rows', error.message); }
  }
  function open(client, source) {
    selected = client; trigger = source; page = 0; generation++;
    $('radio-history-items').replaceChildren();
    TablePagination.render('radio-history-pagination', 1, historyPageSize, 0);
    $('radio-last-collection').textContent = date(client.latest?.observed_to);
    $('radio-details').replaceChildren(description(client));
    const connection = tableValues(client);
    $('radio-summary-status').textContent = connection.statusLabel;
    for (const [key, severity] of [['signal', connection.signal == null ? null : client.latest?.data.signalSeverity],
      ['status', client.latest?.data.connectionSeverity]]) {
      $('radio-summary-' + key).dataset.severity = severity ?? 'unknown';
    }
    for (const [key, unit] of [['signal', 'dBm'], ['latency', 'ms'], ['loss', '%']])
      $('radio-summary-' + key).textContent = tableFormat(connection[key], unit);
    updateLoginAction();
    $('radio-dialog-state').textContent = '';
    $('radio-dialog').showModal();
    $('radio-client-scroll').scrollTop = 0;
    loadHistory();
  }
  const historyPageSize = Number($('radio-history').dataset.pageSize);
  let historyOrder;
  TableSort.bind('radio-history-items', order => {
    historyOrder = order;
    page = 0;
    if (selected) loadHistory();
  });
  async function loadHistory() {
    const own = ++generation;
    globalThis.TableState?.loading('radio-history-items');
    try {
      const params = new URLSearchParams({ page });
      if (historyOrder) {
        params.set('sort', ['observed', 'ap', 'signal', 'status', 'ccq', 'latency', 'loss'][historyOrder.column]);
        params.set('direction', historyOrder.direction);
      }
      const items = await request('/' + selected.id + '/history?' + params);
      if (own !== generation) return;
      $('radio-history-items').replaceChildren(...items.map(item => {
        const row = document.createElement('tr'), heading = document.createElement('th'), link = document.createElement('a');
        const [collectedAt, apName, ...metrics] = historyValues(item);
        heading.scope = 'row'; link.href = '#radio-collection-dialog'; link.className = 'system-table-link'; link.textContent = collectedAt;
        link.dataset.clientId = client.id;
      link.setAttribute('aria-haspopup', 'dialog'); link.setAttribute('aria-controls', 'radio-collection-dialog');
        link.onclick = event => {
          event.preventDefault(); collectionTrigger = link;
          const values = new Map(collectionFields(item));
          values.set('Período da observação', observationPeriod(item));
          const distance = item.data.distance;
          if (distance != null && String(distance).trim() !== '' && Number.isFinite(Number(distance))) values.set('Distância', format(Number(distance), 'km'));
          const modal = $('radio-collection-dialog');
          modal.dataset.severity = item.data.connectionSeverity ?? 'unknown';
          modal.dataset.signalSeverity = item.data.signalSeverity ?? 'unknown';
          modal.querySelectorAll('[data-collection-field]').forEach(node => {
            const value = values.get(node.dataset.collectionField);
            node.textContent = value == null || value === '-' || value === 'Indisponível' ? '—' : value;
            if (node.dataset.collectionField === 'Período da observação') {
              node.title = `${date(item.observed_from)} – ${date(item.observed_to)}`;
              node.setAttribute('aria-label', node.title);
            }
          });
          $('radio-collection-login').textContent = selected.login || item.data.observedLogin || '—';
          const test = icmpDetails(item), content = $('radio-collection-icmp'); content.replaceChildren();
          content.classList.toggle('collection-icmp-empty', Boolean(test.message));
          if (test.message) {
            const icon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            icon.setAttribute('class', 'ui-icon'); icon.setAttribute('viewBox', '0 0 24 24'); icon.setAttribute('aria-hidden', 'true');
            const use = document.createElementNS('http://www.w3.org/2000/svg', 'use'); use.setAttribute('href', '/icons.svg#info'); icon.append(use);
            const message = document.createElement('p'); message.textContent = test.message; content.append(icon, message);
          }
          else {
            const dl = document.createElement('dl'); dl.className = 'radio-properties';
            for (const [label, value] of test.fields) {
              const row = document.createElement('div'), dt = document.createElement('dt'), dd = document.createElement('dd');
              dt.textContent = label; dd.textContent = value; row.append(dt, dd); dl.append(row);
            }
            content.append(dl);
            if (test.unavailable.length) { const note = document.createElement('p'); note.textContent = 'Indisponíveis: ' + test.unavailable.join(', ') + '.'; content.append(note); }
          }
          modal.showModal();
          $('radio-collection-details').scrollTop = 0;
        };
        heading.append(link);
        const apCell = document.createElement('td');
        const apLabel = document.createElement('span');
        apLabel.className = 'radio-history-ap-name';
        apLabel.textContent = apName;
        apLabel.title = apName;
        apCell.append(apLabel);
        row.append(heading, apCell);
        for (const value of metrics) { const cell = document.createElement('td'); cell.textContent = value; row.append(cell); }
        addSignalBars(row.children[2], item);
        row.children[3].dataset.connection = tableValues({ latest:item }).status;
        row.children[3].dataset.severity = item.data.connectionSeverity ?? 'unknown';
        return row;
      }));
      globalThis.TableState?.done('radio-history-items');
      TablePagination.render('radio-history-pagination', page + 1, historyPageSize, items.totalCount ?? page * historyPageSize + items.length,
        target => { page = target - 1; loadHistory(); });
    } catch (error) { if (own === generation) globalThis.TableState?.error('radio-history-items', error.message); }
  }
  function updateLoginAction() {
    if (!addLogin) return;
    addLogin.dataset.currentLogin = selected.login || '';
    addLogin.dataset.loginUrl = `/api/clients/radio/${encodeURIComponent(selected.id)}/login`;
    addLogin.querySelector('span').textContent = selected.login ? 'Alterar Login' : 'Add Login';
    addLogin.hidden = false;
  }
  let refreshAfterLink = false;
  addLogin?.addEventListener('client-login-linked', event => {
    selected.login = event.detail.login;
    $('radio-details').replaceChildren(description(selected));
    updateLoginAction();
    refreshAfterLink = true;
  });
  const loginFilters = $('radio-login-filter')?.querySelectorAll('button') || [];
  for (const button of loginFilters) {
    button.addEventListener('click', () => {
      loginStatus = loginStatus === button.value ? null : button.value;
      for (const filter of loginFilters) filter.setAttribute('aria-pressed', String(filter.value === loginStatus));
      clientPage = 1;
      render();
    });
  }
  let collectionTrigger;
  $('radio-collection-close-top').onclick = $('radio-collection-cancel').onclick = () => $('radio-collection-dialog').close();
  $('radio-collection-dialog').addEventListener('close', () => collectionTrigger?.focus());
  $('radio-close').onclick = $('radio-cancel').onclick = () => $('radio-dialog').close();
  $('radio-dialog').addEventListener('close', () => {
    generation++;
    if ($('radio-collection-dialog').open) $('radio-collection-dialog').close();
    const linkedClient = selected;
    if (refreshAfterLink) {
      refreshAfterLink = false;
      setupFilters();
      render();
      const currentLink = [...clientRows.querySelectorAll('[data-client-id]')]
        .find(link => link.dataset.clientId === linkedClient.id);
      (currentLink || loginFilters[0] || $('radio-list-title')).focus();
    } else {
      trigger?.focus();
    }
  });
  document.querySelectorAll('[data-radio-sort]').forEach(button => { button.onclick = () => { const key = button.dataset.radioSort; direction = key === sortKey ? -direction : 1; sortKey = key; clientPage = 1; render(); }; });
  load();
})();
