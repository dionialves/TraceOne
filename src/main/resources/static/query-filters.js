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
  function setupActionTooltips(actions) {
    let timer;
    let tooltip;
    const hide = () => {
      clearTimeout(timer);
      tooltip?.remove();
      tooltip = null;
    };
    const show = button => {
      tooltip = document.createElement('div');
      tooltip.className = 'query-filter-tooltip';
      tooltip.setAttribute('role', 'tooltip');
      tooltip.textContent = button.getAttribute('aria-label');
      document.body.append(tooltip);
      const anchor = button.getBoundingClientRect();
      const { width, height } = tooltip.getBoundingClientRect();
      const edge = 8;
      const left = anchor.left + (anchor.width - width) / 2;
      const above = anchor.top - height - edge;
      tooltip.style.left = `${Math.max(edge, Math.min(left, window.innerWidth - width - edge))}px`;
      tooltip.style.top = `${above >= edge ? above : Math.max(edge,
        Math.min(anchor.bottom + edge, window.innerHeight - height - edge))}px`;
    };
    for (const button of actions.querySelectorAll('button[aria-label]')) {
      button.removeAttribute('title');
      button.addEventListener('pointerenter', event => {
        if (event.pointerType === 'touch') return;
        hide();
        timer = setTimeout(() => show(button), 1000);
      });
      button.addEventListener('pointerleave', hide);
      button.addEventListener('focus', () => {
        if (!button.matches(':focus-visible')) return;
        hide();
        show(button);
      });
      button.addEventListener('blur', hide);
      button.addEventListener('click', hide);
    }
    document.addEventListener('keydown', event => {
      if (event.key === 'Escape') hide();
    });
    window.addEventListener('scroll', hide, { capture: true, passive: true });
    window.addEventListener('resize', hide);
  }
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
    if (actions.hasAttribute?.('data-filter-tooltips')) setupActionTooltips(actions);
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
