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
      if (!count || !window.confirm(`Deseja excluir ${count} ONU(s) selecionada(s)?`)) event.preventDefault();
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
