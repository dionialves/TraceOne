(() => {
  function picker(kind, sourceId, name, label, onChange, labels = {}) {
    const source = document.getElementById(sourceId);
    const select = document.getElementById(`incident-${kind}`);
    select.name = name;
    select.append(source.content.cloneNode(true));
    setupMultiPicker(kind, select, label, () => onChange?.(select), { allText: label, ...labels });
    return select;
  }

  const dialog = document.getElementById('olt-dialog');
  if (dialog) {
    const save = document.getElementById('olt-save');
    const target = document.getElementById('olt-import-target');
    const select = picker('fiber-host', 'olt-candidates', 'hostId', 'Selecionar hosts', field => {
      save.disabled = field.selectedOptions.length === 0;
    });
    select.setAttribute('form', target.id);
    document.getElementById('olt-import').addEventListener('click', () => dialog.showModal());
    for (const id of ['olt-cancel', 'olt-close']) {
      document.getElementById(id).addEventListener('click', () => dialog.close());
    }
    document.getElementById('olt-modal-form').addEventListener('submit', event => {
      event.preventDefault();
      if (!save.disabled) {
        save.disabled = true;
        target.requestSubmit();
      }
    });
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

    if (document.getElementById('fiber-mac-source')) {
      picker('fiber-mac', 'fiber-mac-source', 'mac', 'Todos os MACs', undefined, {
        preserveSelection: true,
        selectedLabel: 'MACs selecionados',
        allText: 'Selecionar todos os MACs',
      });
    }

    const initialQuery = new URLSearchParams(new FormData(filters)).toString();
    const submitChangedFilters = () => {
      if (new URLSearchParams(new FormData(filters)).toString() !== initialQuery) {
        filters.requestSubmit();
      }
    };
    filters.elements.onuStatus?.addEventListener('change', submitChangedFilters);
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

    function renderSummary({ onu, oltName, lastReadLabel }) {
      const fields = [
        ['Login', onu.erpLogin || onu.mac || onu.serialNumber || onu.index],
        ['MAC', onu.mac || onu.serialNumber],
        ['OLT', oltName],
        ['Interface PON', onu.pon],
        ['Descrição', onu.description],
        ['RX ONU (dBm)', signal(onu.signal)],
        ['VLAN', onu.vlan],
        ['Estado Operacional', onu.operationalState, true],
      ];
      summary.replaceChildren(...fields.map(([label, value, isStatus]) => {
        const field = document.createElement('div');
        const term = document.createElement('dt');
        const detail = document.createElement('dd');
        term.textContent = label;
        detail.textContent = display(value);
        if (isStatus) {
          colorStatus(detail, value);
          if (!onu.present) {
            const note = document.createElement('small');
            note.className = 'fiber-client-absence-note';
            note.textContent = 'ONU ausente no último escaneamento';
            detail.append(note);
          }
        }
        field.append(term, detail);
        return field;
      }));
      lastRead.textContent = display(lastReadLabel);
    }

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
        if (deleteButton) {
          deleteButton.value = `${details.onu.hostId}/${details.onu.index}`;
          deleteButton.disabled = false;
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
      if (deleteButton) {
        deleteButton.disabled = true;
        deleteButton.value = '';
      }
      summary.replaceChildren();
      lastRead.textContent = display(null);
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
    clientDialog.addEventListener('close', () => {
      request?.abort();
      trigger?.focus();
    });
  }

  const onuDeleteForm = document.getElementById('fiber-delete-form');
  if (onuDeleteForm) {
    const rows = document.getElementById('fiber-rows');
    const selectAll = document.getElementById('fiber-select-all');
    const deleteButton = document.getElementById('fiber-delete');
    const visibleBoxes = () => [...rows.querySelectorAll('tr:not([data-pagination-off-page]) input[name="onu"]')];

    function updateSelection() {
      const boxes = visibleBoxes();
      const selected = boxes.filter(box => box.checked).length;
      selectAll.disabled = boxes.length === 0;
      selectAll.checked = selected > 0 && selected === boxes.length;
      selectAll.indeterminate = selected > 0 && selected < boxes.length;
      deleteButton.disabled = selected === 0;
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

  const deleteForm = document.getElementById('olt-delete-form');
  document.getElementById('olt-delete')?.addEventListener('click', () => {
    const { deleteBlockedMessage, confirmMessage } = deleteForm.dataset;
    if (deleteBlockedMessage) {
      window.notify(deleteBlockedMessage, 'error');
      return;
    }
    if (window.confirm(confirmMessage)) deleteForm.requestSubmit();
  });

  const scan = document.getElementById('olt-scan-form');
  scan?.addEventListener('submit', () => {
    const button = scan.querySelector('button');
    button.disabled = true;
    button.setAttribute('aria-busy', 'true');
    button.classList.add('system-button-loading');
    button.querySelector('span').textContent = 'Atualizando…';
  });
})();
