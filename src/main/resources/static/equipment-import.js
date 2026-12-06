(() => {
  const prefix = document.currentScript.dataset.equipmentImport;
  const element = suffix => document.getElementById(`${prefix}-${suffix}`);
  const dialog = element('dialog');
  const save = element('save');
  const target = element('import-target');
  const kind = 'equipment-import-host';
  const select = document.getElementById(`incident-${kind}`);
  select.name = 'hostId';
  select.setAttribute('form', target.id);
  select.append(element('candidates').content.cloneNode(true));

  setupMultiPicker(kind, select, 'Selecionar hosts', () => {
    save.disabled = select.selectedOptions.length === 0;
  }, { allText: 'Selecionar todos os hosts' });

  element('import').addEventListener('click', () => dialog.showModal());
  element('cancel').addEventListener('click', () => dialog.close());
  element('close').addEventListener('click', () => dialog.close());
  element('modal-form').addEventListener('submit', event => {
    event.preventDefault();
    if (save.disabled || !select.selectedOptions.length) return;
    save.disabled = true;
    save.classList.add('system-button-loading');
    save.setAttribute('aria-busy', 'true');
    target.requestSubmit();
  });
  window.addEventListener('pageshow', () => {
    save.classList.remove('system-button-loading');
    save.removeAttribute('aria-busy');
    save.disabled = select.selectedOptions.length === 0;
  });
})();
