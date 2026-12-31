/* One filtered snapshot per refresh; pagination and durations stay local. */
(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const form = $('incident-filters');
  const group = $('incident-group');
  const host = $('incident-host');
  const incidentName = $('incident-name');
  let selectedNames = new Set(), refreshNamePicker;
  const initial = new URLSearchParams(location.search);
  const eventId = initial.get('eventId') || '';
  let snapshot, calendarDay;
  const collapsedPeriods = new Set();
  const periods = [
    { id: 'today', label: 'Hoje' },
    { id: 'yesterday', label: 'Ontem' },
    { id: 'week', label: 'Últimos 7 dias' },
    { id: 'older', label: 'Anteriores' },
  ];
  const size = 50;
  let page = 1;
  let listView = false;
  const viewKey = 'routiva.incidents.view';
  try { listView = localStorage.getItem(viewKey) === 'list'; } catch {}
  const selection = new Set();
  let rowCheckboxes = [];
  let filtersPending = false;
  const groupedViewButton = $('incident-view-grouped');
  const listViewButton = $('incident-view-list');
  const selectAll = $('incident-select-all');
  const bulkOpen = $('incident-bulk-open');
  const storageKey = 'routiva.incidents.filters';
  const severityOptions = [...document.querySelectorAll('[data-incident-severity]')];
  const filterKeys = ['groupId', 'hostId', 'severity', 'incidentNames'];
  function severityValue() {
    const selected = severityOptions.filter(option => option.checked).map(option => option.value);
    return selected.length === severityOptions.length ? '' : selected.length ? selected.join(',') : 'none';
  }
  function updateSeveritySummary() {
    const selected = severityOptions.filter(option => option.checked);
    $('incident-severity-summary').textContent = selected.length === severityOptions.length
      ? 'Todas as severidades' : !selected.length ? 'Nenhuma severidade'
        : selected.length === 1 ? selected[0].nextElementSibling.textContent : `${selected.length} severidades selecionadas`;
  }
  function filters() {
    const params = new URLSearchParams(new FormData(form));
    params.delete('q');
    params.set('groupId', [...group.options].filter(option => option.selected).map(option => option.value).join(','));
    params.set('hostId', [...host.options].filter(option => option.selected).map(option => option.value).join(','));
    params.set('severity', severityValue());
    if (selectedNames.size) params.set('incidentNames', JSON.stringify([...selectedNames]));
    else params.delete('incidentNames');
    return params;
  }
  function saveFilters() {
    if (eventId) return;
    try { localStorage.setItem(storageKey, JSON.stringify(Object.fromEntries(filters()))); } catch {}
  }
  function restoreFilters() {
    let source = initial;
    if (!eventId && !filterKeys.some(key => initial.has(key))) {
      try {
        const saved = JSON.parse(localStorage.getItem(storageKey));
        if (saved && typeof saved === 'object' && !Array.isArray(saved)) {
          source = new URLSearchParams(filterKeys.map(key => [key, typeof saved[key] === 'string' ? saved[key] : '']));
        }
      } catch {}
    }
    for (const key of ['groupId', 'hostId']) {
      if (!source.has(key)) continue;
      const field = form.elements.namedItem(key);
      const value = source.get(key);
      for (const option of field.options) option.selected = value.split(',').includes(option.value);
    }
    try {
      const names = JSON.parse(source.get('incidentNames') || '[]');
      if (Array.isArray(names)) selectedNames = new Set(names.filter(name => typeof name === 'string'));
    } catch {}
    const selected = (source.get('severity') || '').split(',');
    for (const option of severityOptions) option.checked = !source.get('severity') || selected.includes(option.value);
    filterHosts(); updateSeveritySummary();
  }
  restoreFilters();
  let applied = filters();
  saveFilters();
  let filterTimer, queuedFilters = false, filterVersion = 0;
  let busy = false, loaded = false, stopped = false, controller, refreshTimer, durationTimer;
  const dateFormat = new Intl.DateTimeFormat('pt-BR', {
    timeZone: document.querySelector('.incidents-page').dataset.timeZone,
    day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit',
    minute: '2-digit', second: '2-digit', hour12: false,
  });
  const formatDate = timestamp => timestamp > 0 ? dateFormat.format(new Date(timestamp)).replace(',', '') : '—';
  function updateRowDate(cell, timestamp, now = Date.now()) {
    const fullDate = cell.title;
    cell.textContent = timestamp > 0 && now - timestamp < 86_400_000
      ? fullDate.slice(-8) : fullDate;
  }
  function icon(name) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', 'ui-icon'); svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
    use.setAttribute('href', `/icons.svg#${name}`); svg.append(use);
    return svg;
  }
  function duration(timestamp, now = Date.now()) {
    if (!(timestamp > 0)) return '—';
    const minutes = Math.floor(Math.max(0, now - timestamp) / 60000);
    if (minutes < 1) return '< 1 min';
    if (minutes < 60) return `${minutes} min`;
    const hours = Math.floor(minutes / 60);
    if (hours < 24) return `${hours} h ${minutes % 60} min`;
    return `${Math.floor(hours / 24)} d ${hours % 24} h`;
  }
  function updateDurations() {
    if (snapshot && dayNumber(Date.now()) !== calendarDay) render(snapshot);
    document.querySelectorAll('[data-opened-at]').forEach(node => {
      node.textContent = duration(Number(node.dataset.openedAt));
    });
    document.querySelectorAll('[data-incident-date]').forEach(cell => {
      updateRowDate(cell, Number(cell.dataset.incidentDate));
    });
    updateOccurrenceTimes();
  }
  function filterHosts() {
    const groups = [...group.options].filter(option => option.selected).map(option => option.value);
    for (const option of host.options) {
      const visible = !groups.length || (option.dataset.groups || '').split(',').some(id => groups.includes(id));
      option.hidden = !visible; option.disabled = !visible;
      if (!visible) option.selected = false;
    }
  }
  function cell(tr, text) {
    const td = document.createElement('td');
    if (text != null) td.textContent = text;
    tr.append(td); return td;
  }
  const calendarFormat = new Intl.DateTimeFormat('en-CA', {
    timeZone: document.querySelector('.incidents-page').dataset.timeZone,
    year: 'numeric', month: '2-digit', day: '2-digit',
  });
  function dayNumber(timestamp) {
    const parts = Object.fromEntries(calendarFormat.formatToParts(new Date(timestamp))
      .map(part => [part.type, part.value]));
    return Date.UTC(Number(parts.year), Number(parts.month) - 1, Number(parts.day)) / 86400000;
  }
  function calendarLabel(day, year = true) {
    return new Intl.DateTimeFormat('pt-BR', {
      timeZone: 'UTC', day: '2-digit', month: '2-digit', ...(year ? { year: 'numeric' } : {}),
    }).format(new Date(day * 86400000));
  }
  function updateSelection() {
    const visibleSelected = rowCheckboxes.filter(checkbox => checkbox.checked).length;
    selectAll.checked = visibleSelected > 0 && visibleSelected === rowCheckboxes.length;
    selectAll.indeterminate = visibleSelected > 0 && !selectAll.checked;
    selectAll.disabled = filtersPending || rowCheckboxes.length === 0;
    bulkOpen.disabled = !canUpdate || filtersPending || selection.size === 0;
    bulkOpen.title = canUpdate ? '' : 'Somente administradores podem atualizar incidentes';
  }
  function clearSelection() {
    selection.clear();
    for (const checkbox of rowCheckboxes) {
      checkbox.checked = false;
      checkbox.disabled = filtersPending;
    }
    updateSelection();
  }
  selectAll.addEventListener('change', () => {
    if (filtersPending) return;
    for (const checkbox of rowCheckboxes) {
      checkbox.checked = selectAll.checked;
      if (checkbox.checked) selection.add(checkbox.value);
      else selection.delete(checkbox.value);
    }
    updateSelection();
  });
  function updateViewButtons() {
    groupedViewButton.setAttribute('aria-pressed', String(!listView));
    listViewButton.setAttribute('aria-pressed', String(listView));
  }
  function setView(showList) {
    if (listView === showList) return;
    listView = showList;
    try { localStorage.setItem(viewKey, listView ? 'list' : 'grouped'); } catch {}
    updateViewButtons();
    if (snapshot) render(snapshot);
  }
  updateViewButtons();
  groupedViewButton.addEventListener('click', () => setView(false));
  listViewButton.addEventListener('click', () => setView(true));
  function updateNameOptions(data) {
    const names = [...new Set([...selectedNames, ...data.rows.map(row => row.name)])]
      .sort((a, b) => a.localeCompare(b, 'pt-BR'));
    refreshNamePicker?.dispose();
    incidentName.replaceChildren(...names.map(name => {
      const option = document.createElement('option');
      option.value = name; option.textContent = name; option.selected = selectedNames.has(name);
      return option;
    }));
    $('incident-name-options').replaceChildren();
    refreshNamePicker = window.setupMultiPicker('name', incidentName, 'Todos os incidentes', () => {
      selectedNames = new Set([...incidentName.options].filter(option => option.selected).map(option => option.value));
      applied = filters(); saveFilters(); page = 1; clearSelection();
      if (snapshot) render(snapshot);
    });
  }
  let incidentOrder, occurrenceOrder;
  TableSort.bind('incident-rows', order => {
    incidentOrder = order;
    page = 1; clearSelection();
    if (snapshot) render(snapshot);
  });
  TableSort.bind('incident-trigger-rows', order => {
    occurrenceOrder = order;
    occurrencePage = 1;
    renderOccurrences();
  });

  function render(data) {
    hideComments();
    snapshot = data;
    calendarDay = dayNumber(Date.now());
    const fragment = document.createDocumentFragment();
    const grouped = periods.map(() => []);
    const matchingRows = data.rows.filter(row => (!eventId || row.eventId === eventId)
      && (!selectedNames.size || selectedNames.has(row.name)));
    const total = eventId || selectedNames.size ? matchingRows.length : data.total;
    const chronological = matchingRows.sort((a, b) => b.timestamp - a.timestamp || a.eventId.localeCompare(b.eventId));
    const ordered = TableSort.sort(chronological, incidentOrder, [
      null, row => row.timestamp, row => row.severity, row => row.hosts[0]?.name,
      row => row.name, row => -row.timestamp, row => Number(row.acknowledged), row => row.messageCount,
    ]);
    page = Math.min(page, Math.max(1, Math.ceil(ordered.length / size)));
    const pageRows = ordered.slice((page - 1) * size, page * size);
    const pageIds = new Set(pageRows.map(row => row.eventId));
    for (const id of selection) {
      if (!pageIds.has(id)) selection.delete(id);
    }
    rowCheckboxes = [];
    if (listView) renderRows(pageRows, fragment);
    else for (const row of pageRows) {
      const age = calendarDay - dayNumber(row.timestamp);
      grouped[age <= 0 ? 0 : age === 1 ? 1 : age <= 7 ? 2 : 3].push(row);
    }
    const labels = [calendarLabel(calendarDay), calendarLabel(calendarDay - 1),
      `${calendarLabel(calendarDay - 7, false)} a ${calendarLabel(calendarDay - 2, false)}`,
      `Antes de ${calendarLabel(calendarDay - 7)}`];
    if (!listView) periods.forEach((period, index) => {
      const rows = grouped[index];
      if (!rows.length) return;
      const header = document.createElement('tr'); header.className = 'incident-period';
      header.dataset.period = period.id;
      const heading = cell(header); heading.colSpan = 8;
      const periodHeading = document.createElement('button');
      periodHeading.type = 'button';
      periodHeading.className = 'incident-period-heading';

      const title = document.createElement('strong'); title.textContent = period.label;
      const dates = document.createElement('span'); dates.className = 'incident-period-dates'; dates.textContent = labels[index];
      const count = document.createElement('span'); count.className = 'incident-period-count';
      count.textContent = `${rows.length} ${rows.length === 1 ? 'incidente' : 'incidentes'}`;
      periodHeading.append(title, dates, count);
      heading.append(periodHeading); fragment.append(header);
      const incidentRows = renderRows(rows, fragment);
      function setExpanded(expanded) {
        periodHeading.setAttribute('aria-expanded', String(expanded));
        for (const tr of incidentRows) tr.hidden = !expanded;
      }
      setExpanded(!collapsedPeriods.has(period.id));
      periodHeading.addEventListener('click', () => {
        const expand = collapsedPeriods.has(period.id);
        if (expand) collapsedPeriods.delete(period.id);
        else collapsedPeriods.add(period.id);
        setExpanded(expand);
      });
    });
    $('incident-rows').replaceChildren(fragment);
    updateSelection();
    TablePagination.render('incident-pagination', page, size, ordered.length, nextPage => {
      page = nextPage;
      clearSelection();
      render(snapshot);
      $('incident-pagination').querySelector('[aria-current=page]')?.focus({ preventScroll: true });
    });

    TablePagination.updateCount('incident-rows', total);
    $('incident-updated').textContent = `Última atualização: ${formatDate(data.updatedAt)}`;
    $('incident-updated').dataset.state = data.warning ? 'partial' : 'success';
    $('incident-warning').textContent = data.warning; $('incident-warning').hidden = !data.warning;
    $('incident-range').textContent = `Exibindo ${rowCheckboxes.length} de ${total} incidentes`;
    updateLocation();
  }
  function hostName(item) {
    const name = document.createElement('div');
    name.className = 'incident-host';
    const groups = (item.groups || []).map(group => group.id).filter(Boolean);
    const link = document.createElement('a');
    link.className = 'incident-host-link';
    link.textContent = item.name; link.title = item.name;
    const selectedGroup = groups.find(id => [...group.options].some(option => option.selected && option.value === id)) || groups[0];
    name.append(link);
    window.HostMenu.attach(link, name, {
      ip: item.ip,
      hostId: item.id,
      groupUrl: selectedGroup ? `/diagnostico/grupos/${encodeURIComponent(selectedGroup)}` : null
    });
    return name;
  }
  function renderRows(rows, fragment) {
    return rows.map(row => {
      const tr = document.createElement('tr'); tr.dataset.severity = row.severity;
      const checkbox = document.createElement('input');
      checkbox.type = 'checkbox';
      checkbox.value = row.eventId;
      checkbox.checked = selection.has(row.eventId);
      checkbox.disabled = filtersPending;
      checkbox.setAttribute('aria-label', `Selecionar ${row.name} · ${row.hosts.map(item => item.name).join(', ')} · ${formatDate(row.timestamp)}`);
      checkbox.addEventListener('change', () => {
        if (checkbox.checked) selection.add(row.eventId);
        else selection.delete(row.eventId);
        updateSelection();
      });
      rowCheckboxes.push(checkbox);
      cell(tr).append(checkbox);
      const date = cell(tr);
      date.title = formatDate(row.timestamp);
      date.dataset.incidentDate = row.timestamp;
      updateRowDate(date, row.timestamp);
      const severity = document.createElement('span'); severity.className = 'incident-severity';
      severity.textContent = row.severityLabel;
      cell(tr).append(severity);
      const hosts = document.createElement('div');
      hosts.className = 'incident-host-list';
      cell(tr).append(hosts);
      for (const item of row.hosts) hosts.append(hostName(item));
      const description = document.createElement('a'); description.className = 'incident-description incident-link';
      description.href = '#incident-dialog';
      description.setAttribute('aria-haspopup', 'dialog'); description.setAttribute('aria-controls', 'incident-dialog');
      description.addEventListener('click', event => { event.preventDefault(); openIncident(row, description); });
      description.textContent = row.name; description.title = row.name;
      const descriptionCell = cell(tr); descriptionCell.className = 'incident-description-cell'; descriptionCell.append(description);
      if (initial.get('history') === 'all') {
        const state = document.createElement('small');
        state.textContent = row.resolved ? 'Resolvido' : 'Ativo';
        state.style.color = row.resolved ? 'var(--success)' : 'var(--warning)';
        descriptionCell.append(state);
      }
      const elapsed = document.createElement('span'); elapsed.className = 'incident-duration';
      const value = document.createElement('span'); value.dataset.openedAt = row.timestamp;
      value.textContent = duration(row.timestamp); elapsed.append(icon('clock-3'), value); cell(tr).append(elapsed);
      const recognition = cell(tr, row.acknowledged ? '' : 'Não');
      if (row.acknowledged) {
        const badge = document.createElement('span');
        badge.className = 'incident-acknowledged';
        badge.textContent = 'Sim';
        recognition.append(badge);
      }
      recognition.title = row.acknowledged ? 'Incidente reconhecido' : 'Incidente não reconhecido';
      const observations = cell(tr); observations.className = 'incident-observations';
      renderCommentIndicator(observations, row);
      fragment.append(tr);
      return tr;
    });
  }
  const dialog = $('incident-dialog');
  const updateForm = $('incident-update-form');
  const canUpdate = document.querySelector('.incidents-page').dataset.canUpdate === 'true';
  const severityLabels = severityOptions.map(option => option.nextElementSibling.textContent);
  let activeIncident, detailsVersion = 0, saving = false, uncertain = false, returnFocus, detailsLoaded = false, hasIncidentDetails = false;
  const severityColors = ['#a6afba', '#62b6ff', '#f5db27', '#ffa45c', '#ff794f', '#ff5364'];
  const commentsTooltip = $('incident-comments-tooltip');
  const commentsCache = new Map();
  let commentsAnchor = null, commentsOpening, commentsClosing;
  function hideComments() {
    clearTimeout(commentsOpening); clearTimeout(commentsClosing);
    commentsAnchor?.removeAttribute('aria-describedby');
    commentsAnchor = null;
    commentsTooltip.hidePopover?.(); commentsTooltip.hidden = true;
  }
  function positionComments(anchor) {
    const bounds = anchor.getBoundingClientRect();
    const tooltip = commentsTooltip.getBoundingClientRect();
    const width = document.documentElement.clientWidth, height = window.innerHeight;
    commentsTooltip.style.left = Math.max(8, Math.min(bounds.right - tooltip.width, width - tooltip.width - 8)) + 'px';
    const below = bounds.bottom + 8;
    commentsTooltip.style.top = Math.max(8, below + tooltip.height <= height - 8
      ? below : bounds.top - tooltip.height - 8) + 'px';
  }
  function renderComments(history) {
    TablePagination.reset('incident-comments-pagination');
    const rows = history.filter(item => item.message?.trim()).sort((a, b) => b.timestamp - a.timestamp);
    const body = $('incident-comments-rows'); body.replaceChildren();
    for (const item of rows) {
      const tr = document.createElement('tr');
      cell(tr, formatDate(item.timestamp)); cell(tr, item.user || '—'); cell(tr, item.message);
      body.append(tr);
    }
    globalThis.TableState?.done('incident-comments-rows');
  }
  async function showComments(row, anchor, inModal = false) {
    clearTimeout(commentsOpening); clearTimeout(commentsClosing);
    commentsAnchor = anchor;
    (inModal ? dialog : $('incident-comments-host')).append(commentsTooltip);
    anchor.setAttribute('aria-describedby', 'incident-comments-tooltip');
    commentsTooltip.hidden = false;
    $('incident-comments-rows').replaceChildren();
    $('incident-comments-table').hidden = false;
    globalThis.TableState?.loading('incident-comments-rows');
    commentsTooltip.showPopover?.(); positionComments(anchor);
    try {
      let entry = commentsCache.get(row.eventId);
      if (!entry || Date.now() - entry.at > 30000) {
        const promise = fetch(`/api/incidents/${encodeURIComponent(row.eventId)}`, { cache: 'no-store' })
          .then(async response => {
            if (!response.ok) throw new Error('Não foi possível consultar os comentários. Passe o mouse novamente para tentar.');
            const data = await response.json(); return data.history || [];
          });
        entry = { at: Date.now(), promise }; commentsCache.set(row.eventId, entry);
      }
      const history = await entry.promise;
      if (commentsAnchor !== anchor) return;
      renderComments(history); positionComments(anchor);
    } catch (error) {
      commentsCache.delete(row.eventId);
      if (commentsAnchor !== anchor) return;
      globalThis.TableState?.error('incident-comments-rows', error.message);
      positionComments(anchor);
    }
  }
  function scheduleCommentsClose() {
    clearTimeout(commentsOpening); clearTimeout(commentsClosing);
    commentsClosing = setTimeout(hideComments, 200);
  }
  function renderCommentIndicator(container, row, inModal = false) {
    if (!(row.messageCount > 0)) { container.textContent = '—'; return; }
    const button = document.createElement('button'); button.type = 'button';
    button.className = 'incident-message-button';
    const label = `${row.messageCount} ${row.messageCount === 1 ? 'mensagem' : 'mensagens'}`;
    button.setAttribute('aria-label', `Ver ${label} do incidente`);
    button.append(icon('message-square'), document.createTextNode(String(row.messageCount)));
    attachComments(row, button, inModal); container.append(button);
  }
  function attachComments(row, anchor, inModal = false) {
    anchor.addEventListener('mouseenter', () => {
      clearTimeout(commentsOpening); clearTimeout(commentsClosing);
      commentsOpening = setTimeout(() => showComments(row, anchor, inModal), 150);
    });
    anchor.addEventListener('mouseleave', scheduleCommentsClose);
    anchor.addEventListener('focus', () => showComments(row, anchor, inModal));
    anchor.addEventListener('blur', scheduleCommentsClose);
    anchor.addEventListener('click', () => showComments(row, anchor, inModal));
  }
  commentsTooltip.addEventListener('mouseenter', () => clearTimeout(commentsClosing));
  commentsTooltip.addEventListener('mouseleave', scheduleCommentsClose);
  commentsTooltip.addEventListener('focusin', () => clearTimeout(commentsClosing));
  commentsTooltip.addEventListener('focusout', scheduleCommentsClose);
  document.addEventListener('keydown', event => { if (event.key === 'Escape') hideComments(); });
  document.addEventListener('scroll', event => {
    if (commentsAnchor && !commentsTooltip.contains(event.target)) hideComments();
  }, true);
  window.addEventListener('resize', hideComments);
  function updateActions(action, item) {
    const labels = [];
    if (action & 1) labels.push('Fechamento solicitado');
    if (action & 2) labels.push('Reconhecido');
    if (action & 4) labels.push('Mensagem adicionada');
    if (action & 8) labels.push(`Severidade: ${severityLabels[item.oldSeverity] || '—'} → ${severityLabels[item.newSeverity] || '—'}`);
    if (action & 16) labels.push('Reconhecimento removido');
    if (action & 32) labels.push('Suprimido');
    if (action & 64) labels.push('Supressão removida');
    if (action & 128) labels.push('Classificado como causa');
    if (action & 256) labels.push('Classificado como sintoma');
    return labels.length ? labels : ['Atualização'];
  }
  function canCloseIncident(incident = activeIncident) {
    return Boolean(incident?.writable && incident?.manualClose && !incident?.closed && !incident?.closing);
  }
  const updateSeverityOptions = severityLabels.map((_, index) => $(`incident-update-severity-${index}`));
  function changedSeverity() {
    const level = updateSeverityOptions.findIndex(option => option.checked);
    return activeIncident?.writable && level >= 0 && level !== activeIncident.severity ? level : null;
  }
  function setUpdateSeverity(level) {
    updateSeverityOptions.forEach((option, index) => { option.checked = index === level; });
  }
  function updateMessageCount(message) {
    const limit = message.maxLength > 0 ? message.maxLength : 1800;
    $(message.id + '-count').textContent = `${message.value.length.toLocaleString('pt-BR')} / ${limit.toLocaleString('pt-BR')}`;
    return limit;
  }
  function updateSaveState() {
    const message = $('incident-message');
    const limit = updateMessageCount(message);
    const valid = message.value.trim().length > 0 || changedSeverity() !== null
      || $('incident-recognize').checked
      || ($('incident-close').checked && canCloseIncident());
    $('incident-update-save').disabled = !detailsLoaded || !canUpdate || saving || uncertain
      || activeIncident?.closed || activeIncident?.closing || !valid || message.value.length > limit;
  }
  const modalTabs = ['summary', 'trigger', 'messages', 'update'];
  let occurrenceRows = null, occurrencePage = 1, occurrenceVersion = 0, occurrenceLoading = false;
  function selectModalTab(key, focus = false) {
    hideComments();
    dialog.dataset.activeTab = key;
    $('incident-modal-scroll').scrollTop = 0;
    if (key === 'trigger') {
      $('incident-trigger-scroll').scrollTop = 0;
      $('incident-trigger-scroll').scrollLeft = 0;
    }
    for (const tab of modalTabs) {
      const selected = key === tab;
      $('incident-tab-' + tab).setAttribute('aria-selected', String(selected));
      $('incident-tab-' + tab).tabIndex = selected ? 0 : -1;
      $('incident-panel-' + tab).hidden = !selected;
    }
    if (focus) $('incident-tab-' + key).focus();
    if (key === 'trigger' && detailsLoaded) {
      loadOccurrences();
      updateOccurrenceTimes();
    }
  }
  for (const [index, key] of modalTabs.entries()) {
    $('incident-tab-' + key).addEventListener('click', () => selectModalTab(key));
    $('incident-tab-' + key).addEventListener('keydown', event => {
      let next;
      if (event.key === 'ArrowRight') next = (index + 1) % modalTabs.length;
      if (event.key === 'ArrowLeft') next = (index + modalTabs.length - 1) % modalTabs.length;
      if (event.key === 'Home') next = 0;
      if (event.key === 'End') next = modalTabs.length - 1;
      if (next !== undefined) { event.preventDefault(); selectModalTab(modalTabs[next], true); }
    });
  }
  const readingNumberFormat = new Intl.NumberFormat('pt-BR', {
    maximumFractionDigits: 2, useGrouping: false,
  });
  function formatItemReading(reading) {
    const raw = String(reading?.value ?? '').trim();
    if (!raw) return '—';
    // Only parse a complete numeric value: labels such as "Down (0)" remain untouched.
    if (!/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?$/i.test(raw)) return raw;
    let value = Number(raw);
    if (!Number.isFinite(value)) return raw;
    let units = String(reading.units || '').replace(/^!/, '').trim();
    if (units === 's') { value *= 1000; units = 'ms'; }
    if (!Number.isFinite(value)) return raw;
    const formatted = readingNumberFormat.format(value);
    return `${formatted}${units ? ' ' + units : ''}`;
  }
  function renderSummary(data) {
    const hosts = (data.hosts || []).map(host => host.name).join(', ') || '—';
    $('incident-dialog-host').textContent = hosts;
    $('incident-dialog-severity').textContent = severityLabels[data.severity] || '—';
    $('incident-dialog-severity').style.setProperty('--incident-severity-color', severityColors[data.severity] || '');
    function properties(id, entries) {
      const dl = $(id); dl.replaceChildren();
      for (const [label, value] of entries) {
        const dt = document.createElement('dt'); dt.textContent = label;
        const dd = document.createElement('dd'); dd.textContent = value || '—';
        if (label === 'Severidade') dd.style.setProperty('--incident-severity-color', severityColors[data.severity] || '');
        dl.append(dt, dd);
      }
    }
    properties('incident-event-properties', [
      ['Data de início', formatDate(data.timestamp)],
      ['Severidade', severityLabels[data.severity]],
      ['Status', data.closed ? 'Resolvido' : data.closing ? 'Fechamento solicitado' : 'Incidente ativo'],
      ['Reconhecido', data.acknowledged ? 'Sim' : 'Não'], ['Dados operacionais do evento', data.operationalData],
    ]);
    const reading = data.latestReading;
    $('incident-latest-value').textContent = formatItemReading(reading);
    $('incident-latest-collection').textContent = formatDate(reading?.collectedAt);
    $('incident-trigger-expression').textContent = data.expression || '—';
    if (data.tags?.length) {
      const dt = document.createElement('dt'); dt.textContent = 'Tags';
      const tags = document.createElement('dd'); tags.className = 'incident-event-tags';
      for (const tag of data.tags) {
        const badge = document.createElement('span'); badge.className = 'incident-action-badge';
        badge.textContent = `${tag.tag}: ${tag.value}`; tags.append(badge);
      }
      $('incident-event-properties').append(dt, tags);
    }
  }

  const occurrenceDateFormat = new Intl.DateTimeFormat('pt-BR', {
    timeZone: document.querySelector('.incidents-page').dataset.timeZone,
    day: '2-digit', month: '2-digit', year: 'numeric',
    hour: '2-digit', minute: '2-digit', hour12: false,
  });
  const formatOccurrenceDate = timestamp => timestamp > 0
    ? occurrenceDateFormat.format(new Date(timestamp)).replace(',', '') : '—';
  function occurrenceDuration(row) {
    if (!(row.timestamp > 0)) return '—';
    const end = row.resolved ? row.recoveredAt : Date.now();
    if (!(end > 0) || end < row.timestamp) return '—';
    const seconds = Math.floor((end - row.timestamp) / 1000);
    const minutes = Math.floor(seconds / 60), hours = Math.floor(minutes / 60);
    let value;
    if (hours >= 24) value = `${Math.floor(hours / 24)} d ${hours % 24} h`;
    else {
      value = hours ? `${hours} h ${minutes % 60} min` : minutes ? `${minutes} min` : '';
      const remainder = seconds % 60;
      if (remainder) value += `${value ? ' ' : ''}${remainder} s`;
      if (!value) value = '0 min';
    }
    return value;
  }
  function updateOccurrenceTimes() {
    if (!dialog.open || dialog.dataset.activeTab !== 'trigger' || !occurrenceRows) return;
    const visible = orderedOccurrences().slice((occurrencePage - 1) * 10, occurrencePage * 10);
    for (const [index, row] of visible.entries()) {
      const cells = $('incident-trigger-rows').children[index]?.children;
      if (!cells) continue;
      cells[3].textContent = duration(row.timestamp);
      if (!row.resolved) cells[4].textContent = occurrenceDuration(row);
    }
  }
  function orderedOccurrences() {
    return TableSort.sort(occurrenceRows || [], occurrenceOrder, [
      row => row.timestamp, row => row.resolved ? row.recoveredAt : null, row => Number(row.resolved),
      row => -row.timestamp, row => (row.resolved ? row.recoveredAt : Date.now()) - row.timestamp,
      row => Number(row.acknowledged), row => row.messageCount,
    ]);
  }
  function renderOccurrences() {
    hideComments();
    const body = $('incident-trigger-rows'); body.replaceChildren();
    $('incident-trigger-scroll').scrollTop = 0;
    const rows = orderedOccurrences();

    for (const row of rows.slice((occurrencePage - 1) * 10, occurrencePage * 10)) {
      const tr = document.createElement('tr');
      cell(tr, formatOccurrenceDate(row.timestamp));
      cell(tr, row.resolved ? formatOccurrenceDate(row.recoveredAt) : '—');
      const badge = document.createElement('span'); badge.className = 'incident-occurrence-status';
      badge.dataset.state = row.resolved ? 'resolved' : 'active';
      badge.textContent = row.resolved ? 'Resolvido' : 'Incidente'; cell(tr).append(badge);
      cell(tr, duration(row.timestamp));
      cell(tr, occurrenceDuration(row));
      cell(tr, row.acknowledged ? 'Sim' : 'Não');
      const comments = cell(tr); comments.className = 'incident-observations';
      renderCommentIndicator(comments, row, true); body.append(tr);
    }
    globalThis.TableState?.done('incident-trigger-rows');
    TablePagination.render('incident-trigger-pagination', occurrencePage, 10, rows.length, page => {
      occurrencePage = page;
      renderOccurrences();
    });
  }
  async function loadOccurrences() {
    if (occurrenceRows !== null || occurrenceLoading) return;
    const version = ++occurrenceVersion, id = activeIncident.eventId;
    occurrenceLoading = true;
    $('incident-trigger-retry').hidden = true;
    globalThis.TableState?.loading('incident-trigger-rows');
    $('incident-panel-trigger').setAttribute('aria-busy', 'true');
    TablePagination.render('incident-trigger-pagination', 1, 10, 0);
    try {
      const response = await fetch(`/api/incidents/${encodeURIComponent(id)}/occurrences`, { cache: 'no-store' });
      if (!response.ok) throw new Error('Não foi possível consultar o histórico da trigger.');
      const data = await response.json();
      if (version !== occurrenceVersion || !dialog.open) return;
      occurrenceRows = data; occurrencePage = 1; renderOccurrences();
    } catch (error) {
      if (version !== occurrenceVersion || !dialog.open) return;
      globalThis.TableState?.error('incident-trigger-rows', error.message);
      $('incident-trigger-retry').hidden = false;
    } finally {
      if (version === occurrenceVersion) {
        occurrenceLoading = false; $('incident-panel-trigger').setAttribute('aria-busy', 'false');
      }
    }
  }
  $('incident-trigger-retry').addEventListener('click', loadOccurrences);
  function renderIncidentHistory(data) {
    TablePagination.reset('incident-history-pagination');
    const history = $('incident-history'); history.replaceChildren();
    for (const [index, item] of [...data.history].sort((a, b) => b.timestamp - a.timestamp).entries()) {
      const tr = document.createElement('tr');
      const expandedId = `incident-history-detail-${index}`;
      const disclosureCell = cell(tr);
      const disclosure = document.createElement('button'); disclosure.type = 'button';
      disclosure.className = 'incident-history-expand';
      disclosure.setAttribute('aria-expanded', 'false');
      disclosure.setAttribute('aria-controls', expandedId);
      disclosure.setAttribute('aria-label', 'Mostrar ações realizadas e mensagem completa');
      disclosure.title = 'Mostrar ações realizadas e mensagem completa';
      disclosure.append(icon('chevron-down')); disclosureCell.append(disclosure);
      const [dateLabel, timeLabel] = formatOccurrenceDate(item.timestamp).split(' ');
      cell(tr, dateLabel || '—');
      const fullUser = String(item.user || '').trim();
      const firstName = fullUser.split(/\s+/)[0] || '—';
      cell(tr, firstName);
      const actionLabels = updateActions(item.action, item);
      const messageCell = cell(tr);
      if (item.message) {
        const message = document.createElement('span');
        message.className = 'incident-history-message'; message.textContent = item.message;
        messageCell.append(message);
      } else messageCell.textContent = '—';
      history.append(tr);

      const detailsRow = document.createElement('tr');
      detailsRow.id = expandedId; detailsRow.className = 'incident-history-details-row'; detailsRow.hidden = true;
      const detailsCell = document.createElement('td'); detailsCell.colSpan = 4;
      const details = document.createElement('div'); details.className = 'incident-history-details';
      const content = document.createElement('div'); content.className = 'incident-history-expanded-content';
      const dateLine = document.createElement('div'); dateLine.className = 'incident-history-detail-line';
      const dateTitle = document.createElement('strong'); dateTitle.textContent = 'Data: ';
      const fullDate = document.createElement('strong');
      fullDate.textContent = `${dateLabel || '—'}${timeLabel ? ` ${timeLabel}` : ''}`;
      dateLine.append(dateTitle, fullDate); content.append(dateLine);
      const userLine = document.createElement('div'); userLine.className = 'incident-history-detail-line';
      const userTitle = document.createElement('strong'); userTitle.textContent = 'Usuário: ';
      const fullUserLabel = document.createElement('span'); fullUserLabel.textContent = fullUser || '—';
      userLine.append(userTitle, fullUserLabel); content.append(userLine);
      const actionLine = document.createElement('div'); actionLine.className = 'incident-history-detail-line incident-history-actions-line';
      const actionTitle = document.createElement('strong'); actionTitle.textContent = 'Ações realizadas: ';
      const actions = document.createElement('span'); actions.className = 'incident-history-actions';
      if (actionLabels.length) {
        actionLabels.forEach((label, actionIndex) => {
          if (actionIndex) actions.append(document.createTextNode(' · '));
          actions.append(document.createTextNode(label));
        });
      } else actions.textContent = 'Nenhuma ação registrada';
      actionLine.append(actionTitle, actions); content.append(actionLine);
      if (item.message) {
        const messageLine = document.createElement('div'); messageLine.className = 'incident-history-detail-line incident-history-message-line';
        const messageTitle = document.createElement('strong'); messageTitle.textContent = 'Mensagem: ';
        const fullMessage = document.createElement('span'); fullMessage.className = 'incident-history-full-message';
        fullMessage.textContent = item.message;
        messageLine.append(messageTitle, fullMessage); content.append(messageLine);
      }
      details.append(content);
      detailsCell.append(details); detailsRow.append(detailsCell); history.append(detailsRow);
      disclosure.addEventListener('click', () => {
        const expanded = disclosure.getAttribute('aria-expanded') !== 'true';
        disclosure.setAttribute('aria-expanded', String(expanded));
        disclosure.setAttribute('aria-label', expanded ? 'Ocultar ações realizadas e mensagem completa' : 'Mostrar ações realizadas e mensagem completa');
        disclosure.title = expanded ? 'Ocultar detalhes' : 'Mostrar ações realizadas e mensagem completa';
        detailsRow.hidden = !expanded;
      });
    }
    globalThis.TableState?.done('incident-history');
  }
  async function readDetails() {
    $('incident-history-scroll').hidden = false;
    globalThis.TableState?.loading('incident-history');
    const version = ++detailsVersion;
    const previousSeverity = hasIncidentDetails ? changedSeverity() : null;
    const previouslyAcknowledged = activeIncident.acknowledged;
    detailsLoaded = false;
    $('incident-update-fields').disabled = true; $('incident-update-save').disabled = true;
    $('incident-details-retry').hidden = true; $('incident-dialog-state').textContent = 'Consultando Zabbix…';
    try {
      const response = await fetch(`/api/incidents/${encodeURIComponent(activeIncident.eventId)}`, { cache: 'no-store' });
      if (!response.ok) throw new Error('Não foi possível consultar o incidente. Verifique sua sessão e a conexão com o Zabbix.');
      const data = await response.json();
      if (version !== detailsVersion || !dialog.open) return;
      activeIncident = data; detailsLoaded = true; hasIncidentDetails = true;
      $('incident-dialog-name').textContent = data.name;
      const status = data.closed ? 'Incidente encerrado' : data.closing ? 'Fechamento solicitado' : 'Incidente ativo';
      $('incident-status-badge').textContent = status;
      $('incident-status-badge').dataset.state = data.closed ? 'closed' : data.closing ? 'closing' : 'active';
      $('incident-dialog-state').textContent = !canUpdate ? 'Somente administradores podem atualizar incidentes.' : '';
      renderIncidentHistory(data); renderSummary(data);
      if (!$('incident-panel-trigger').hidden) loadOccurrences();
      $('incident-update-fields').disabled = !canUpdate || data.closed || data.closing;
      setUpdateSeverity(previousSeverity ?? data.severity);
      updateSeverityOptions.forEach(option => { option.disabled = !data.writable; });
      if (previouslyAcknowledged !== data.acknowledged) $('incident-recognize').checked = false;
      $('incident-recognize-label').textContent = data.acknowledged ? 'Desconhecer incidente' : 'Reconhecer incidente';
      const closeAllowed = canCloseIncident(data);
      $('incident-close').disabled = !closeAllowed;
      if (!closeAllowed) $('incident-close').checked = false;
      const closeReason = data.closed ? 'Este incidente já está encerrado.'
        : data.closing ? 'O fechamento deste incidente já foi solicitado ao Zabbix.'
          : !data.manualClose ? 'O Zabbix não permite o fechamento manual deste incidente.'
            : !data.writable ? 'A conta da integração não possui permissão de escrita para finalizar este incidente.' : '';
      $('incident-close-help').textContent = closeReason;
      const closeOption = $('incident-close-option');
      closeOption.tabIndex = closeReason ? 0 : -1;
      if (closeReason) closeOption.setAttribute('aria-describedby', 'incident-close-help');
      else closeOption.removeAttribute('aria-describedby');

      if (uncertain) $('incident-dialog-state').textContent = 'Confira o histórico. Feche e reabra o modal antes de uma nova tentativa.';
      updateSaveState();
    } catch (error) {
      if (version !== detailsVersion || !dialog.open) return;
      globalThis.TableState?.error('incident-history', error.message);
      $('incident-dialog-state').textContent = error.message; $('incident-details-retry').hidden = false;
    }
  }
  function openIncident(row, trigger) {
    hideComments();
    returnFocus = trigger; activeIncident = row; uncertain = false; detailsLoaded = false; hasIncidentDetails = false;
    occurrenceVersion++; occurrenceRows = null; occurrenceLoading = false; occurrencePage = 1;
    $('incident-trigger-rows').replaceChildren(); TablePagination.render('incident-trigger-pagination', 1, 10, 0);
    globalThis.TableState?.loading('incident-trigger-rows');
    $('incident-trigger-retry').hidden = true;
    $('incident-panel-trigger').setAttribute('aria-busy', 'false');
    selectModalTab('summary');
    renderSummary(row);
    updateForm.reset(); $('incident-update-error').textContent = '';
    $('incident-close-help').textContent = '';
    $('incident-close-option').tabIndex = -1;
    $('incident-close-option').removeAttribute('aria-describedby');
    $('incident-history').replaceChildren();
    $('incident-history-scroll').hidden = true;
    $('incident-dialog-name').textContent = row.name;
    $('incident-status-badge').textContent = 'Consultando…'; $('incident-status-badge').dataset.state = 'loading';
    updateSaveState(); dialog.showModal(); readDetails();
  }
  $('incident-message').addEventListener('input', updateSaveState);
  updateSeverityOptions.forEach(option => option.addEventListener('change', updateSaveState));
  $('incident-recognize').addEventListener('change', updateSaveState);
  $('incident-close').addEventListener('change', updateSaveState);
  $('incident-details-retry').addEventListener('click', () => readDetails());
  function allowDismiss() {
    if (saving) return false;
    updateSaveState();
    const dirty = $('incident-message').value.trim() || changedSeverity() !== null
      || $('incident-recognize').checked
      || ($('incident-close').checked && canCloseIncident());
    return !dirty || window.confirm('Descartar alterações não salvas?');
  }
  for (const id of ['incident-dialog-cancel', 'incident-dialog-close']) {
    $(id).addEventListener('click', () => { if (allowDismiss()) dialog.close(); });
  }
  dialog.addEventListener('cancel', event => { if (!allowDismiss()) event.preventDefault(); });
  dialog.addEventListener('close', () => {
    hideComments();
    detailsVersion++; occurrenceVersion++; occurrenceLoading = false; detailsLoaded = false;
    if (returnFocus?.isConnected) returnFocus.focus();
    else $('incident-rows').querySelector('.incident-link')?.focus();
  });
  function postIncidentUpdate(id, changes, signal) {
    const token = document.querySelector('meta[name="_csrf"]')?.content;
    const header = document.querySelector('meta[name="_csrf_header"]')?.content;
    if (!token || !header) throw new Error('Atualize a página para renovar a sessão do formulário.');
    return fetch(`/api/incidents/${encodeURIComponent(id)}/updates`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', [header]: token },
      body: JSON.stringify(changes), signal,
    });
  }
  const bulkDialog = $('incident-bulk-dialog');
  const bulkForm = $('incident-bulk-form');
  const bulkSave = $('incident-bulk-save');
  const bulkCancel = $('incident-bulk-cancel');
  const bulkClose = $('incident-bulk-close');
  const bulkFields = $('incident-bulk-fields');
  let bulkRows = [];
  let bulkSaving = false;

  const bulkChangeSeverity = $('incident-bulk-change-severity');
  const bulkSeverityOptions = severityLabels.map((_, index) => $(`incident-bulk-severity-${index}`));
  const bulkAcknowledge = $('incident-bulk-ack');
  const bulkUnacknowledge = $('incident-bulk-unack');

  function bulkChanges() {
    const severityIndex = bulkChangeSeverity.checked
      ? bulkSeverityOptions.findIndex(option => option.checked) : -1;
    return {
      message: $('incident-bulk-message').value.trim(),
      severity: severityIndex < 0 ? null : severityIndex,
      acknowledge: bulkAcknowledge.checked,
      unacknowledge: bulkUnacknowledge.checked,
      close: $('incident-bulk-finalize').checked,
    };
  }
  function hasChanges({ message, severity, acknowledge, unacknowledge, close }) {
    return !!(message || severity !== null || acknowledge || unacknowledge || close);
  }
  function updateBulkSave() {
    updateMessageCount($('incident-bulk-message'));
    bulkSave.disabled = bulkSaving || !hasChanges(bulkChanges());
  }
  function updateBulkSeverityOptions() {
    for (const option of bulkSeverityOptions) {
      option.disabled = !bulkChangeSeverity.checked;
      option.checked = bulkChangeSeverity.checked && option === bulkSeverityOptions[0];
    }
    updateBulkSave();
  }
  bulkChangeSeverity.addEventListener('change', updateBulkSeverityOptions);
  for (const [option, opposite] of [[bulkAcknowledge, bulkUnacknowledge], [bulkUnacknowledge, bulkAcknowledge]]) {
    option.addEventListener('change', () => {
      if (option.checked) opposite.checked = false;
      updateBulkSave();
    });
  }
  bulkForm.addEventListener('input', updateBulkSave);
  bulkForm.addEventListener('change', updateBulkSave);
  bulkOpen.addEventListener('click', () => {
    if (bulkOpen.disabled || !snapshot) return;
    bulkRows = snapshot.rows.filter(row => selection.has(row.eventId));
    bulkForm.reset();
    $('incident-bulk-dialog-subtitle').textContent = bulkRows.length === 1
      ? '1 incidente selecionado' : `${bulkRows.length} incidentes selecionados`;
    $('incident-bulk-progress').textContent = '';
    updateBulkSeverityOptions();
    bulkDialog.showModal();
  });
  for (const button of [bulkCancel, bulkClose]) {
    button.addEventListener('click', () => { if (!bulkSaving) bulkDialog.close(); });
  }
  bulkDialog.addEventListener('cancel', event => { if (bulkSaving) event.preventDefault(); });
  bulkForm.addEventListener('submit', async event => {
    event.preventDefault();
    const changes = bulkChanges();
    if (!canUpdate || bulkSaving || !bulkRows.length || !hasChanges(changes)) return;
    const selected = bulkRows.length === 1 ? '1 incidente selecionado' : `${bulkRows.length} incidentes selecionados`;
    const confirmation = changes.close
      ? `Confirma solicitar ao Zabbix o fechamento de ${selected}?`
      : `Confirma atualizar ${selected}?`;
    if (!window.confirm(confirmation)) return;

    bulkSaving = true;
    bulkFields.disabled = bulkCancel.disabled = bulkClose.disabled = true;
    bulkSave.setAttribute('aria-busy', 'true');
    bulkSave.classList.add('system-button-loading');
    updateBulkSave();
    const failures = [];
    let updated = 0;
    for (const [index, row] of bulkRows.entries()) {
      $('incident-bulk-progress').textContent = `Processando ${index + 1} de ${bulkRows.length}…`;
      try {
        const response = await postIncidentUpdate(row.eventId, { ...changes, allowNoop: true }, AbortSignal.timeout(20000));
        if (response.ok) updated++;
        else failures.push(`${row.name} (ID ${row.eventId}) · ${response.status >= 500 ? 'atualização sem confirmação' : 'atualização recusada'}`);
      } catch (error) {
        failures.push(`${row.name} (ID ${row.eventId}) · ${error instanceof TypeError || error.name === 'TimeoutError' ? 'atualização sem confirmação' : error.message}`);
      }
      commentsCache.delete(row.eventId);
    }

    clearSelection();
    bulkSaving = false;
    bulkFields.disabled = bulkCancel.disabled = bulkClose.disabled = false;
    bulkSave.setAttribute('aria-busy', 'false');
    bulkSave.classList.remove('system-button-loading');
    bulkDialog.close();
    const result = $('incident-bulk-result');
    result.textContent = `${updated} de ${bulkRows.length} incidentes processados com sucesso.`;
    if (failures.length) {
      result.textContent += ` Pendências: ${failures.join('. ')}. Consulte o histórico dos eventos sem confirmação antes de reenviar.`;
    }
    result.hidden = failures.length === 0;
    if (failures.length) result.focus();
    else window.notify?.('Atualização em massa concluída.');
    filterVersion++;
    if (busy) queuedFilters = true;
    else await load();
  });
  updateForm.addEventListener('submit', async event => {
    event.preventDefault(); updateSaveState();
    if (saving || uncertain || !canUpdate || !detailsLoaded || $('incident-update-save').disabled) return;
    const message = $('incident-message').value.trim();
    const severity = changedSeverity();
    const changeAcknowledgement = $('incident-recognize').checked;
    const acknowledge = changeAcknowledgement && !activeIncident.acknowledged;
    const unacknowledge = changeAcknowledgement && activeIncident.acknowledged;
    const close = $('incident-close').checked && canCloseIncident();
    saving = true; $('incident-update-error').textContent = '';
    $('incident-update-fields').disabled = true; updateSaveState();
    $('incident-update-save').setAttribute('aria-busy', 'true');
    $('incident-update-save-label').textContent = 'Atualizando…';
    $('incident-dialog-cancel').disabled = true; $('incident-dialog-close').disabled = true;
    let confirmed = false;
    try {
      const response = await postIncidentUpdate(activeIncident.eventId, { message, severity, acknowledge, unacknowledge, close });
      if (!response.ok) {
        uncertain = response.status >= 500;
        throw new Error(uncertain ? 'Não foi possível confirmar a atualização. Confira o histórico antes de tentar novamente.'
          : response.status === 403 ? 'Operação não permitida ou sessão expirada. Atualize a página.'
            : 'O incidente mudou ou os dados são inválidos. Consulte novamente antes de atualizar.');
      }
      confirmed = true;
      $('incident-message').value = ''; $('incident-recognize').checked = false; $('incident-close').checked = false;
      setUpdateSeverity(activeIncident.severity);
      window.notify?.(close ? 'Fechamento solicitado ao Zabbix.' : 'Incidente atualizado.');
    } catch (error) {
      // A transport error may happen after the server applied the update.
      uncertain ||= error instanceof TypeError;
      $('incident-update-error').textContent = error.message;
    } finally {
      if (confirmed || uncertain) {
        commentsCache.delete(activeIncident.eventId);
        occurrenceVersion++; occurrenceRows = null; occurrenceLoading = false;
        // Discard snapshots requested before the mutation and fetch the Zabbix state again.
        filterVersion++;
        if (busy) queuedFilters = true;
        else await load();
      }
      await readDetails();
      saving = false; $('incident-dialog-cancel').disabled = false; $('incident-dialog-close').disabled = false;
      $('incident-update-save').setAttribute('aria-busy', 'false');
      $('incident-update-save-label').textContent = 'Atualizar incidente';
      updateSaveState();
      // Keep the refreshed details and update history available after saving.
    }
  });
  function updateLocation() {
    // Names stay in local storage. Large selections also stay off the URL and Referer header.
    const params = new URLSearchParams();
    if (eventId) params.set('eventId', eventId);
    if (initial.get('history') === 'all') params.set('history', 'all');
    for (const key of ['groupId', 'hostId', 'severity']) {
      if (applied.get(key)) params.set(key, applied.get(key));
    }
    const query = params.toString();
    history.replaceState(null, '', query && query.length <= 1500 ? `/incidentes?${query}` : '/incidentes');
  }
  async function load() {
    if (busy || stopped) return;
    clearTimeout(refreshTimer); busy = true;
    const requestFilterVersion = filterVersion;
    $('incidents-panel').setAttribute('aria-busy', 'true');
    globalThis.TableState?.loading('incident-rows');
    updateLocation();
    const query = Object.fromEntries(['groupId', 'hostId', 'severity'].map(key => [key, applied.get(key) || '']));
    query.history = initial.get('history') === 'all';
    controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 20000);
    try {
      const token = document.querySelector('meta[name="_csrf"]')?.content;
      const header = document.querySelector('meta[name="_csrf_header"]')?.content;
      if (!token || !header) throw new Error('Sessão de formulário indisponível');
      const response = await fetch('/api/incidents/grouped-data', {
        method: 'POST', headers: { 'Content-Type': 'application/json', [header]: token },
        body: JSON.stringify(query), cache: 'no-store', signal: controller.signal,
      });
      if (!response.ok) throw new Error('Zabbix indisponível');
      const data = await response.json();
      if (stopped || requestFilterVersion !== filterVersion) return;
      busy = false; filtersPending = false; updateNameOptions(data); render(data); globalThis.TableState?.done('incident-rows'); loaded = true; $('incident-error').hidden = true;
    } catch {
      if (!stopped && requestFilterVersion === filterVersion) {
        globalThis.TableState?.error('incident-rows', null);
        $('incident-error').hidden = false;
        $('incident-updated').dataset.state = 'error';
        if (!loaded) {
          $('incident-rows').replaceChildren();
          $('incident-updated').textContent = 'Atualização indisponível';
          $('incident-range').textContent = 'Não foi possível carregar os incidentes';
        }
      }
    } finally {
      clearTimeout(timeout); busy = false;
      $('incidents-panel').setAttribute('aria-busy', 'false');
      if (!stopped && queuedFilters) {
        queuedFilters = false; load();
      } else if (!stopped) refreshTimer = setTimeout(load, 60000);
    }
  }
  function applyFilters() {
    clearTimeout(filterTimer);
    filtersPending = true;
    filterHosts(); applied = filters(); saveFilters(); page = 1; clearSelection();
    if (busy) queuedFilters = true;
    else { queuedFilters = false; load(); }
  }
  function scheduleFilters() {
    filtersPending = true; clearSelection();
    filterVersion++;
    queuedFilters = false;
    clearTimeout(filterTimer);
    clearTimeout(refreshTimer);
    saveFilters();
    filterTimer = setTimeout(applyFilters, 300);
  }
  refreshNamePicker = window.setupMultiPicker('name', incidentName, 'Todos os incidentes');
  const refreshHostPicker = window.setupMultiPicker('host', host, 'Todos os hosts', scheduleFilters);
  window.setupMultiPicker('group', group, 'Todos os grupos', () => { filterHosts(); refreshHostPicker(); scheduleFilters(); });
  group.addEventListener('change', () => { filterHosts(); refreshHostPicker(); });
  severityOptions.forEach(option => option.addEventListener('change', () => {
    updateSeveritySummary(); scheduleFilters();
  }));
  form.addEventListener('change', saveFilters);
  form.addEventListener('input', saveFilters);
  document.addEventListener('click', event => {
    const menu = $('incident-severity-menu');
    if (!menu.contains(event.target)) menu.open = false;
  });
  $('incident-severity-menu').addEventListener('keydown', event => {
    if (event.key === 'Escape') {
      $('incident-severity-menu').open = false;
      $('incident-severity-menu').querySelector('summary').focus();
    }
  });
  form.addEventListener('submit', event => {
    event.preventDefault(); if (busy) return;
    applyFilters();
  });
  $('incident-retry').addEventListener('click', load);
  window.addEventListener('pagehide', () => {
    stopped = true; controller?.abort(); clearTimeout(refreshTimer); clearTimeout(filterTimer); clearInterval(durationTimer);
  });
  window.addEventListener('pageshow', event => {
    if (event.persisted) { stopped = false; durationTimer = setInterval(updateDurations, 60000); load(); }
  });
  const notificationEvent = initial.get('notificationEvent');
  if (/^[0-9]+$/.test(notificationEvent)) {
    openIncident({ eventId: notificationEvent, name: 'Incidente', timestamp: 0 }, null);
  }
  filterHosts(); durationTimer = setInterval(updateDurations, 60000); load();
})();
