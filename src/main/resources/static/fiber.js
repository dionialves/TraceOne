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

  const oltFilters = document.getElementById('olt-filters');
  if (oltFilters) {
    picker('olt-group', 'olt-group-source', 'groupId', 'Todos os grupos', undefined, {
      preserveSelection: true,
      selectedLabel: 'grupos selecionados',
      allText: 'Selecionar todos os grupos',
    });
    picker('olt-host', 'olt-host-source', 'hostId', 'Todos os hosts', undefined, {
      preserveSelection: true,
      allText: 'Selecionar todos os hosts',
    });

    const initialQuery = new URLSearchParams(new FormData(oltFilters)).toString();
    const submitChangedFilters = () => {
      if (new URLSearchParams(new FormData(oltFilters)).toString() !== initialQuery) {
        oltFilters.requestSubmit();
      }
    };
    oltFilters.elements.onuStatus.addEventListener('change', submitChangedFilters);
    for (const menu of oltFilters.querySelectorAll('details.incident-picker')) {
      menu.addEventListener('toggle', () => {
        if (!menu.open) submitChangedFilters();
      });
    }
  }

  if (document.getElementById('fiber-filters')) {
    picker('fiber-olt', 'fiber-olt-options', 'oltId', 'Todas as OLTs');
  }

  const scan = document.getElementById('olt-scan-form');
  scan?.addEventListener('submit', () => {
    const button = scan.querySelector('button');
    button.disabled = true;
    button.setAttribute('aria-busy', 'true');
    button.classList.add('system-button-loading');
    button.querySelector('span').textContent = 'Atualizando…';
  });
})();
