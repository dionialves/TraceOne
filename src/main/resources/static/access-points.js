(() => {
  'use strict';
  const $ = id => document.getElementById('ap-' + id);
  let rows = [], page = 1;
  let sortKey = 'name', direction = 1;
  const hostSelect = document.getElementById('incident-host');
  const groupSelect = document.getElementById('incident-group');
  let refreshGroupPicker;
  let pickerSignature = '';
  let refreshHostPicker;
  const filterCookie = 'routiva.ap.filters';
  const selectedValues = select => [...select.selectedOptions].map(option => option.value);
  const savedFilters = readFilters();
  function readFilters() {
    try {
      const prefix = filterCookie + '=';
      const entry = document.cookie.split('; ').find(cookie => cookie.startsWith(prefix));
      const filters = entry ? JSON.parse(decodeURIComponent(entry.slice(prefix.length))) : {};
      return {
        groups: new Set(Array.isArray(filters?.groups) ? filters.groups : []),
        hosts: new Set(Array.isArray(filters?.hosts) ? filters.hosts : []),
      };
    } catch {
      return { groups: new Set(), hosts: new Set() };
    }
  }
  function applyFilters() {
    const groups = selectedValues(groupSelect);
    const hosts = selectedValues(hostSelect);
    const active = groups.length || hosts.length;
    const value = active ? encodeURIComponent(JSON.stringify({ groups, hosts })) : '';
    const maxAge = active ? 30 * 24 * 60 * 60 : 0;
    document.cookie = `${filterCookie}=${value}; Path=/ap; Max-Age=${maxAge}; SameSite=Lax${location.protocol === 'https:' ? '; Secure' : ''}`;
    page = 1;
    render();
  }
  $('filters').addEventListener('query-filters-cleared', () => {
    savedFilters.groups.clear();
    savedFilters.hosts.clear();
    refreshGroupPicker?.();
    refreshHostPicker?.();
    applyFilters();
  });
  const pageSize = 50;
  function renderHostPicker() {
    const signature = JSON.stringify(rows.map(row => [row.hostId, row.name, row.ip, row.groups]));
    if (signature === pickerSignature && refreshHostPicker) return;
    pickerSignature = signature;
    refreshHostPicker?.dispose?.();
    refreshGroupPicker?.dispose?.();
    const selectedGroups = refreshGroupPicker ? new Set(selectedValues(groupSelect)) : savedFilters.groups;
    const groups = [...new Map(rows.flatMap(row => row.groups || []).map(group => [group.id, group])).values()];
    groups.sort((a, b) => a.name.localeCompare(b.name, 'pt-BR'));
    groupSelect.replaceChildren(...groups.map(group => {
      const option = document.createElement('option');
      option.value = group.id; option.textContent = group.name;
      option.selected = selectedGroups.has(group.id); return option;
    }));
    document.getElementById('incident-group-options').replaceChildren();
    refreshGroupPicker = window.setupMultiPicker('group', groupSelect, 'Todos os grupos', applyFilters);
    const selectedIds = refreshHostPicker ? new Set(selectedValues(hostSelect)) : savedFilters.hosts;
    hostSelect.replaceChildren(...rows.map(row => {
      const option = document.createElement('option');
      option.value = row.hostId; option.textContent = `${row.name} · ${row.ip || 'Sem IP'}`;
      option.selected = selectedIds.has(row.hostId); return option;
    }));
    document.getElementById('incident-host-options').replaceChildren();
    refreshHostPicker = window.setupMultiPicker('host', hostSelect, 'Todos os hosts', applyFilters);
  }
  async function request(url, options = {}) {
    const response = await fetch(url, { cache: 'no-store', ...options });
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw new Error(error.message || 'Não foi possível concluir a operação. Tente novamente.');
    }
    return response.json();
  }
  function render() {
    const selectedHosts = new Set([...hostSelect.selectedOptions].map(option => option.value));
    const selectedGroups = new Set([...groupSelect.selectedOptions].map(option => option.value));
    const filtered = rows.filter(row => (!selectedHosts.size || selectedHosts.has(row.hostId))
      && (!selectedGroups.size || (row.groups || []).some(group => selectedGroups.has(group.id))));
    filtered.sort((a, b) => {
      const left = a[sortKey], right = b[sortKey];
      if (left == null || right == null) return left == null ? (right == null ? 0 : 1) : -1;
      return direction * (typeof left === 'number' || typeof left === 'boolean'
        ? Number(left) - Number(right)
        : String(left).localeCompare(String(right), 'pt-BR', { numeric: true }));
    });
    const pages = Math.max(1, Math.ceil(filtered.length / pageSize));
    page = Math.max(1, Math.min(page, pages));
    const fragment = document.createDocumentFragment();
    for (const row of filtered.slice((page - 1) * pageSize, page * pageSize)) {
      const tr = document.createElement('tr'), th = document.createElement('th'), link = document.createElement('a');
      th.scope = 'row'; link.textContent = row.name; link.className = 'availability-host-name';
      link.href = '/ap/' + encodeURIComponent(row.hostId);
      th.append(link); tr.append(th);
      for (const value of [row.ip, [row.manufacturer, row.model].filter(Boolean).join(' / '), row.connectedClients, row.lastCollectedAt ? new Date(row.lastCollectedAt).toLocaleString('pt-BR') : null]) {
        const td = document.createElement('td'); td.textContent = value ?? '—';
        tr.append(td);
      }
      fragment.append(tr);
    }
    $('rows').replaceChildren(fragment);
    globalThis.TableState?.done('ap-rows');
    TablePagination.render('ap-pagination', page, pageSize, filtered.length, target => { page = target; render(); });

  }
  async function load() {
    $('retry').hidden = true;
    globalThis.TableState?.loading('ap-rows');
    try { rows = await request('/api/ap'); renderHostPicker(); render(); }
    catch (error) { globalThis.TableState?.error('ap-rows', error.message); $('retry').hidden = false; }
  }
  for (const key of ['name', 'ip', 'manufacturer', 'connectedClients', 'lastCollectedAt']) {
    $('sort-' + key).addEventListener('click', () => {
      direction = sortKey === key ? -direction : 1; sortKey = key;
      updateSort(); render();
    });
  }
  function updateSort() {
    for (const key of ['name', 'ip', 'manufacturer', 'connectedClients', 'lastCollectedAt']) {
      const button = $('sort-' + key);
      button.parentElement.setAttribute('aria-sort', sortKey === key ? (direction === 1 ? 'ascending' : 'descending') : 'none');
    }
  }
  updateSort();
  $('retry').addEventListener('click', load);
  load();
})();
