(() => {
  function picker(kind, sourceId, name, label, onChange, labels = {}) {
    const source = document.getElementById(sourceId);
    const select = document.getElementById(`incident-${kind}`);
    select.name = name;
    select.append(source.content.cloneNode(true));
    setupMultiPicker(kind, select, label, () => onChange?.(select), { allText: label, ...labels });
    return select;
  }

  const filters = document.getElementById('olt-filters') || document.getElementById('fiber-filters');
  if (filters) {
    if (document.getElementById('olt-group-source')) picker('olt-group', 'olt-group-source', 'groupId', 'Todos os grupos', undefined, {
      preserveSelection: true,
      selectedLabel: 'grupos selecionados',
      allText: 'Selecionar todos os grupos',
    });
    picker('olt-host', 'olt-host-source', 'hostId', 'Todos os hosts', undefined, {
      preserveSelection: true,
      allText: 'Selecionar todos os hosts',
    });

    if (document.getElementById('fiber-client-source')) {
      const clients = picker('fiber-client', 'fiber-client-source', 'client', 'Todos os clientes', undefined, {
        preserveSelection: true,
        selectedLabel: 'clientes selecionados',
        allText: 'Selecionar todos os clientes',
      });
      filters.addEventListener('formdata', ({ formData }) => {
        if (clients.selectedOptions.length === clients.options.length) formData.delete(clients.name);
      });
    }

    if (document.getElementById('fiber-mac-source')) {
      picker('fiber-mac', 'fiber-mac-source', 'mac', 'Todos os MACs', undefined, {
        preserveSelection: true,
        selectedLabel: 'MACs selecionados',
        allText: 'Selecionar todos os MACs',
      });
    }

    if (document.getElementById('fiber-connection-source')) {
      picker('fiber-connection', 'fiber-connection-source', 'connection', 'Todas as conexões', undefined, {
        preserveSelection: true,
        selectedLabel: 'condições selecionadas',
      });
    }

    const filterQuery = () => new URLSearchParams(new FormData(filters)).toString();
    for (const id of ['fiber-delete-form', 'fiber-client-delete-form']) {
      document.getElementById(id)?.addEventListener('formdata', ({ formData }) => {
        for (const [name, value] of new URLSearchParams(filterQuery())) {
          formData.append(name, value);
        }
      });
    }
    let appliedQuery = filterQuery();
    let pendingQuery;
    const submitChangedFilters = () => {
      if (filterQuery() !== (pendingQuery ?? appliedQuery)) {
        filters.requestSubmit();
      }
    };
    const iconFilters = [...filters.querySelectorAll('[data-fiber-filter]')].map(group => ({
      group,
      control: filters.elements.namedItem(group.dataset.fiberFilter),
      buttons: [...group.querySelectorAll('button')],
    }));
    if (iconFilters.length) {
      const rows = document.getElementById('fiber-rows');
      let appliedValues = iconFilters.map(({ control }) => control.value);
      let activeRequest;
      const showValue = ({ control, buttons }, value) => {
        control.value = value;
        for (const button of buttons) {
          button.setAttribute('aria-pressed', String(button.value === value));
        }
        control.dispatchEvent(new Event('input', { bubbles: true }));
      };
      const refreshRows = async ({ type } = {}) => {
        activeRequest?.abort();
        const request = new AbortController();
        activeRequest = request;
        const values = iconFilters.map(({ control }) => control.value);
        const url = new URL(filters.action);
        const query = filterQuery();
        pendingQuery = query;
        url.search = query;
        TableState.loading(rows.id);
        try {
          const response = await fetch(url, { signal: request.signal });
          if (!response.ok) throw new Error();
          const page = new DOMParser().parseFromString(await response.text(), 'text/html');
          if (request.signal.aborted) return;
          const results = page.getElementById(rows.id);
          if (!results) throw new Error();
          rows.replaceChildren(...results.rows);
          if (type !== 'fiber-clients-updated') TablePagination.reset('fiber-pages');
          TableState.done(rows.id);
          appliedValues = values;
          appliedQuery = query;
          window.history.replaceState(window.history.state, '', url);
        } catch {
          if (request.signal.aborted) return;
          iconFilters.forEach((item, index) => showValue(item, appliedValues[index]));
          TableState.error(rows.id, 'Não foi possível atualizar a lista de ONUs.');
        } finally {
          if (activeRequest === request) pendingQuery = undefined;
        }
      };
      document.addEventListener('fiber-clients-updated', refreshRows);
      for (const filter of iconFilters) {
        for (const button of filter.buttons) {
          button.addEventListener('click', () => {
            const { group, control } = filter;
            const value = button.value === control.value && group.hasAttribute('data-fiber-toggle')
              ? control.dataset.filterDefault
              : button.value;
            if (value === control.value) return;
            showValue(filter, value);
            void refreshRows();
          });
        }
      }
    }
    for (const menu of filters.querySelectorAll('details.incident-picker')) {
      menu.addEventListener('toggle', () => {
        if (!menu.open) submitChangedFilters();
      });
    }
  }

  const clientDialog = document.getElementById('fiber-client-dialog');
  if (clientDialog) {
    const summary = document.getElementById('fiber-client-summary');
    const lastRead = document.getElementById('fiber-client-last-read');
    const deleteButton = document.getElementById('fiber-client-delete');
    const addLogin = document.getElementById('fiber-client-add-login');
    const powerButton = document.getElementById('fiber-client-power');
    const powerDialog = document.getElementById('fiber-power-dialog');
    const powerStatus = document.getElementById('fiber-power-status');
    const powerResult = document.getElementById('fiber-power-result');
    const powerOutput = document.getElementById('fiber-power-output');
    const operationButtons = [...clientDialog.querySelectorAll('[data-fiber-operation]')];
    const history = document.getElementById('fiber-history-rows');
    const pageSize = Number(history.dataset.pageSize);
    const formatSignal = new Intl.NumberFormat('pt-BR', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    const display = value => value == null || value === '' ? '—' : value;
    const signal = value => value == null ? null : formatSignal.format(value);
    function colorStatus(element, state) {
      if (state === 'UP') element.style.color = 'var(--success)';
      if (state === 'DOWN') element.style.color = 'var(--error)';
    }

    let trigger;
    let request;
    let linked = false;

    function renderSummary({ onu, oltName, lastReadLabel, ponPositionLabel }) {
      const fields = [
        ['Login', onu.erpLogin || onu.mac || onu.serialNumber || onu.index],
        ['MAC', onu.mac || onu.serialNumber],
        ['OLT', oltName],
        ['PON / Número', ponPositionLabel ?? onu.pon],
        ['Descrição', onu.description],
        ['RX ONU (dBm)', signal(onu.signal)],
        ['VLAN', onu.vlan],
        ['Estado Operacional', onu.present && onu.operationalState ? onu.operationalState : '—', true],
      ];
      summary.replaceChildren(...fields.map(([label, value, isStatus]) => {
        const field = document.createElement('div');
        const term = document.createElement('dt');
        const detail = document.createElement('dd');
        term.textContent = label;
        detail.textContent = display(value);
        if (isStatus) {
          colorStatus(detail, value);
          if (value === '—') detail.style.color = 'var(--muted)';
        }
        field.append(term, detail);
        return field;
      }));
      lastRead.textContent = display(lastReadLabel);
    }

    let powerRequest;
    powerButton.addEventListener('click', async () => {
      powerRequest?.abort();
      const current = new AbortController();
      powerRequest = current;
      powerResult.hidden = true;
      powerOutput.textContent = '';
      powerStatus.hidden = false;
      powerStatus.textContent = 'Consultando a potência e o resumo na OLT…';
      powerDialog.showModal();
      try {
        const response = await fetch(powerButton.dataset.powerUrl, { signal: current.signal });
        const data = await response.json();
        if (!response.ok) throw new Error(data.message || 'Não foi possível consultar a potência da ONU.');
        if (current.signal.aborted) return;
        powerOutput.textContent = data.output;
        powerResult.hidden = false;
        powerStatus.hidden = true;
      } catch (error) {
        if (!current.signal.aborted) {
          powerStatus.textContent = error instanceof SyntaxError
            ? 'Não foi possível consultar a potência da ONU.'
            : error.message;
        }
      }
    });
    for (const id of ['fiber-power-close', 'fiber-power-done']) {
      document.getElementById(id).addEventListener('click', () => powerDialog.close());
    }
    powerDialog.addEventListener('close', () => powerRequest?.abort());

    async function load(page) {
      request?.abort();
      const current = new AbortController();
      request = current;
      TableState.loading(history.id);
      try {
        const url = new URL(trigger.href);
        url.searchParams.set('page', page);
        const response = await fetch(url, { signal: current.signal });
        if (!response.ok) throw new Error();
        const details = await response.json();
        if (current.signal.aborted) return;
        renderSummary(details);
        if (addLogin) {
          const login = details.onu.erpLogin?.trim() || '';
          addLogin.dataset.currentLogin = login;
          addLogin.querySelector('span').textContent = login ? 'Alterar Login' : 'Add Login';
          addLogin.hidden = false;
          addLogin.dataset.loginUrl = `/api/clients/fiber/${encodeURIComponent(url.searchParams.get('id'))}/login`;
        }
        if (deleteButton) {
          deleteButton.value = new URL(trigger.href).searchParams.get('id');
          deleteButton.disabled = false;
        }
        const row = trigger.closest('tr');
        const manufacturer = row.dataset.fiberManufacturer?.toLowerCase();
        const login = details.onu.erpLogin || '';
        for (const button of operationButtons) {
          const authorize = button.dataset.fiberOperation === 'authorize';
          button.hidden = authorize && !['datacom', 'digistar', 'v-solution'].includes(manufacturer);
          button.disabled = false;
          button.dataset.fiberManufacturer = row.dataset.fiberManufacturer || '';
          if (authorize) {
            const { index, pon, description, mac, serialNumber, vlan } = details.onu;
            button.dataset.fiberName = manufacturer === 'v-solution' ? (description || login).slice(0, 16) : description || login;
            button.dataset.fiberNumber = pon && index?.startsWith(pon + ':') ? index.slice(pon.length + 1) : '';
            button.dataset.fiberMac = (manufacturer === 'v-solution' ? mac : serialNumber || mac) || '';
            button.dataset.fiberPon = pon || '';
            button.dataset.fiberVlan = vlan || '';
          }
          button.dataset.fiberId = url.searchParams.get('id');
          button.dataset.fiberOlt = details.oltName;
          button.dataset.fiberPosition = details.ponPositionLabel;
          button.dataset.fiberIdentifier = login || details.onu.mac || details.onu.serialNumber || details.onu.index;
        }
        history.replaceChildren(...details.history.map(collection => {
          const row = document.createElement('tr');
          for (const value of [collection.collectedAt, collection.pon, collection.description,
            signal(collection.signal), collection.vlan, collection.operationalState]) {
            row.insertCell().textContent = display(value);
          }
          colorStatus(row.lastElementChild, collection.operationalState);
          return row;
        }));
        TableState.done(history.id, 'Nenhum escaneamento registrado para esta ONU.');
        TablePagination.render('fiber-history-pagination', details.page, pageSize, details.total, load);
      } catch {
        if (!current.signal.aborted) TableState.error(history.id, 'Não foi possível carregar os dados da ONU.');
      }
    }

    document.getElementById('fiber-rows').addEventListener('click', event => {
      const link = event.target.closest('a[aria-controls="fiber-client-dialog"]');
      if (!link || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
      event.preventDefault();
      trigger = link;
      const id = new URL(link.href).searchParams.get('id');
      powerButton.dataset.powerUrl = `/api/clients/fiber/${encodeURIComponent(id)}/power`;
      if (addLogin) addLogin.hidden = true;
      if (deleteButton) {
        deleteButton.disabled = true;
        deleteButton.value = '';
      }
      summary.replaceChildren();
      lastRead.textContent = display(null);
      for (const button of operationButtons) {
        button.hidden = button.dataset.fiberOperation !== 'description';
        button.disabled = true;
      }
      history.replaceChildren();
      TablePagination.render('fiber-history-pagination', 1, pageSize, 0);
      clientDialog.showModal();
      load(1);
    });
    for (const id of ['fiber-client-close', 'fiber-client-done']) {
      document.getElementById(id).addEventListener('click', () => clientDialog.close());
    }
    deleteButton?.form.addEventListener('submit', event => {
      if (!deleteButton.value || !window.confirm('Excluir esta ONU e todo o seu histórico de escaneamentos?')) {
        event.preventDefault();
      }
    });
    addLogin?.addEventListener('client-login-linked', () => {
      linked = true;
      addLogin.hidden = true;
      load(1);
    });
    clientDialog.addEventListener('fiber-operation-finished', () => {
      if (clientDialog.open && trigger) load(1);
    });
    clientDialog.addEventListener('close', () => {
      request?.abort();
      if (linked) window.location.reload();
      else trigger?.focus();
    });
  }

  const onuDeleteForm = document.getElementById('fiber-delete-form');
  if (onuDeleteForm) {
    const rows = document.getElementById('fiber-rows');
    const selectAll = document.getElementById('fiber-select-all');
    const deleteButton = document.getElementById('fiber-delete');
    const descriptionButton = document.getElementById('fiber-batch-description');
    const visibleBoxes = () => [...rows.querySelectorAll('tr:not([data-pagination-off-page]) input[name="onu"]')];

    function updateSelection() {
      const boxes = visibleBoxes();
      const checked = boxes.filter(box => box.checked);
      const selected = checked.length;
      selectAll.disabled = boxes.length === 0;
      selectAll.checked = selected > 0 && selected === boxes.length;
      selectAll.indeterminate = selected > 0 && selected < boxes.length;
      deleteButton.disabled = selected === 0;
      const single = selected === 1 ? checked[0].closest('tr').dataset : null;
      descriptionButton.disabled = selected === 0 || (single !== null && single.fiberDescription !== 'true'
        && single.fiberManufacturer?.toLowerCase() !== 'digistar');
    }

    function syncPage() {
      for (const box of rows.querySelectorAll('input[name="onu"]')) {
        box.disabled = box.closest('tr').hasAttribute('data-pagination-off-page');
        if (box.disabled) box.checked = false;
      }
      updateSelection();
    }

    new MutationObserver(syncPage).observe(rows, {
      subtree: true,
      childList: true,
      attributes: true,
      attributeFilter: ['data-pagination-off-page'],
    });
    syncPage();
    rows.addEventListener('change', updateSelection);
    selectAll.addEventListener('change', () => {
      for (const box of visibleBoxes()) box.checked = selectAll.checked;
      updateSelection();
    });
    onuDeleteForm.addEventListener('submit', event => {
      syncPage();
      const count = visibleBoxes().filter(box => box.checked).length;
      if (!count || !window.confirm(`Deseja excluir ${count} ONU(s) selecionada(s) e todo o histórico de escaneamentos?`)) event.preventDefault();
    });
  }

  // Initialize the menu on demand so large ONU lists only create menus for opened rows.
  document.getElementById('fiber-rows')?.addEventListener('click', event => {
    const link = event.target.closest('[data-olt-host-link]');
    if (!link || link.hasAttribute('aria-expanded')) return;
    window.HostMenu.attach(link, link.parentElement, {
      hostId: link.dataset.oltHostLink,
      ip: link.dataset.managementIp,
      availabilityUrl: link.href,
      fallbackUrl: link.href,
      oltPanelUrl: link.dataset.oltPanel,
      canConfigure: Boolean(document.getElementById('host-dialog')),
    });
  }, { capture: true });

  const oltActions = document.getElementById('olt-actions');
  if (oltActions) {
    const refreshDialog = document.getElementById('olt-refresh-dialog');
    const deleteForm = document.getElementById('olt-delete-form');
    const { hostId, managementIp } = oltActions.parentElement.dataset;
    window.HostMenu.attach(oltActions, oltActions.parentElement, {
      hostId,
      ip: managementIp,
      availabilityUrl: '/disponibilidade?hostId=' + encodeURIComponent(hostId),
      canConfigure: Boolean(document.getElementById('host-dialog')),
      onOltRefresh: refreshDialog ? () => refreshDialog.showModal() : undefined,
      onOltDelete: deleteForm ? () => {
        const { deleteBlockedMessage, confirmMessage } = deleteForm.dataset;
        if (deleteBlockedMessage) {
          window.notify(deleteBlockedMessage, 'error');
          return;
        }
        if (window.confirm(confirmMessage)) deleteForm.requestSubmit();
      } : undefined,
    });
  }
})();
