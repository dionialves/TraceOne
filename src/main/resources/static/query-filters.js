/* Shared clear action for page queries; never reset editable settings or import selections. */
document.addEventListener('DOMContentLoaded', () => {
  if (location.pathname.startsWith('/ap/')) return;
  const filterSelector = 'select, input[type="search"], input[type="text"], input[type="checkbox"], input[type="radio"]';
  const isChoice = control => control.type === 'checkbox' || control.type === 'radio';
  const pickerPanel = '.incident-picker-panel, .group-picker-panel, .single-picker-popover';
  const defaultOption = select => [...select.options].findLast(option => option.defaultSelected)
    ?? [...select.options].find(option => !option.disabled);
  const storageByPage = {
    '/disponibilidade': ['routiva.availability.period'],
    '/incidentes': ['routiva.incidents.filters'],
    '/diagnostico/grupos': ['routiva.diagnostics.groups.filters'],
  };
  document.querySelectorAll('.query-filter-bar, .zabbix-filters, .import-results-tools').forEach(bar => {
    if (bar.dataset?.clearFilters === 'false') return;
    const row = bar.matches('.query-filter-row') ? bar : bar.querySelector('.query-filter-row') || bar;
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'system-button system-button-icon-only query-clear-filters';
    button.title = 'Limpar todos os filtros';
    button.setAttribute('aria-label', button.title);
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
    path.setAttribute('d', 'M3 4h18l-7 8v7l-4 2v-9L3 4m13 12 5 5m0-5-5 5');
    svg.append(path); button.append(svg);
    const actions = row.querySelector?.('.query-filter-actions') || row;
    actions.append(button);
    const clearQuery = bar.dataset?.clearQuery !== undefined;
    const update = () => {
      const active = [...row.querySelectorAll(filterSelector)].some(control => {
        if (control.disabled || control.closest(pickerPanel)) return false;
        if (control.tagName === 'SELECT') {
          if (control.multiple) {
            return [...control.options].some(option => !option.disabled && option.value
              && (clearQuery ? option.selected : option.selected !== option.defaultSelected));
          }
          const defaultValue = control.dataset.filterDefault ?? defaultOption(control)?.value;
          return defaultValue !== undefined && control.value !== defaultValue;
        }
        return isChoice(control) ? control.checked !== control.defaultChecked : !!control.value.trim();
      });
      button.toggleAttribute('data-filters-active', active);
    };
    row.addEventListener('input', update);
    row.addEventListener('change', update);
    row.addEventListener('keydown', event => {
      if (event.key === 'Enter' && event.target.closest(pickerPanel)) queueMicrotask(update);
    }, true);
    const optionsObserver = new MutationObserver(update);
    for (const select of row.querySelectorAll('select')) {
      optionsObserver.observe(select, { childList: true, subtree: true });
    }
    update();
    button.addEventListener('click', () => {
      if (clearQuery) {
        location.assign(bar.action);
        return;
      }
      const pathname = location.pathname;
      const storageKeys = storageByPage[pathname];
      if (storageKeys || pathname.startsWith('/diagnostico/grupos/')) {
        for (const key of storageKeys || ['routiva.diagnostics.period']) {
          try { localStorage.removeItem(key); } catch {}
        }
        // A fresh query also clears exact event links, pagination and picker state.
        location.assign(pathname);
        return;
      }
      const fields = [...row.querySelectorAll(filterSelector)]
        .filter(control => !isChoice(control) || !control.closest(pickerPanel));
      for (const control of fields) {
        if (control.tagName === 'SELECT') {
          if (control.multiple) {
            for (const option of control.options) option.selected = option.defaultSelected;
          } else {
            control.value = control.dataset.filterDefault ?? defaultOption(control)?.value ?? '';
          }
        } else if (isChoice(control)) {
          control.checked = control.defaultChecked;
        } else control.value = '';
      }
      for (const control of fields) {
        const eventType = control.tagName === 'SELECT' || isChoice(control) ? 'change' : 'input';
        control.dispatchEvent(new Event(eventType, { bubbles: true }));
      }
      update();
      row.dispatchEvent(new Event('query-filters-cleared', { bubbles: true }));
    });
  });
});
