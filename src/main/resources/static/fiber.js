(() => {
  function picker(kind, sourceId, name, label, onChange) {
    const source = document.getElementById(sourceId);
    const select = document.getElementById(`incident-${kind}`);
    select.name = name;
    select.append(source.content.cloneNode(true));
    setupMultiPicker(kind, select, label, () => onChange?.(select), { allText: label });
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

  if (document.getElementById('fiber-filters')) {
    picker('fiber-olt', 'fiber-olt-options', 'oltId', 'Todas as OLTs');
  }

  const scan = document.getElementById('olt-scan-form');
  scan?.addEventListener('submit', () => {
    const button = scan.querySelector('button');
    button.disabled = true;
    button.setAttribute('aria-busy', 'true');
    button.classList.add('system-button-loading');
    button.querySelector('span').textContent = 'Escaneando…';
  });
})();
