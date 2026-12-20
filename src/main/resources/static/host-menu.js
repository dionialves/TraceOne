/* Shared host actions, using the native popover for dismissal and focus handling. */
window.HostMenu = (() => {
  // Query the native popover state so outside clicks, Escape and removed menus
  // release the scroll lock automatically, including during a map redraw.
  function blockBackgroundScroll(event) {
    const menu = document.querySelector('.host-action-menu:popover-open');
    if (!menu || menu.contains(event.target)) return;
    event.preventDefault();
    event.stopPropagation();
  }

  const scrollKeys = new Set(['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight',
    'PageUp', 'PageDown', 'Home', 'End', ' ']);
  for (const type of ['wheel', 'touchmove']) {
    document.addEventListener?.(type, blockBackgroundScroll, { capture: true, passive: false });
  }
  document.addEventListener?.('keydown', event => {
    if (scrollKeys.has(event.key)) blockBackgroundScroll(event);
  }, { capture: true });

  function winboxUrl(ip) {
    const address = String(ip || '').trim();
    // Inventory values must remain an address, never URL credentials, paths or parameters.
    if (!address || !/^[a-zA-Z0-9:.%-]+$/.test(address)) return null;
    return `winbox://${address.includes(':') ? `[${address}]` : address}`;
  }
  function terminalUrl(protocol, address, port) {
    if (!['ssh', 'telnet'].includes(protocol) || !Number.isInteger(port) || port < 1 || port > 65535) return null;
    const host = String(address || '').trim();
    const ipv6 = host.includes(':');
    if (!(ipv6 ? /^[a-f0-9:.]+$/i : /^[a-z0-9][a-z0-9.-]*$/i).test(host)) return null;
    const authority = ipv6 ? `[${host}]` : host;
    try { new URL(`http://${authority}`); }
    catch { return null; }
    return `${protocol}://${authority}:${port}`;
  }

  async function openTerminal(protocol, hostId) {
    try {
      const response = await fetch(`/api/hosts/${encodeURIComponent(hostId)}/terminal-access`);
      if (!response.ok) throw new Error('Não foi possível carregar o endereço e as portas do host.');
      const access = await response.json();
      const url = terminalUrl(protocol, access.address, protocol === 'ssh' ? access.sshPort : access.telnetPort);
      if (!url) throw new Error('Endereço ou porta inválidos para abrir o terminal.');
      window.location.href = url;
    } catch (error) {
      window.notify?.(error.message, 'error');
    }
  }

  async function openHostGroup(hostId) {
    try {
      const response = await fetch(`/api/hosts/${encodeURIComponent(hostId)}/groups`);
      if (!response.ok) throw new Error('Não foi possível consultar os grupos do host.');
      const groups = await response.json();
      const groupId = groups[0]?.id;
      if (!groupId) throw new Error('Este host não pertence a um grupo.');
      window.location.href = `/diagnostico/grupos/${encodeURIComponent(groupId)}`;
    } catch (error) {
      window.notify?.(error.message, 'error');
    }
  }

  function attach(link, container, {
    ip, groupUrl, fallbackUrl = groupUrl, hostId, groupId, canConfigure = true, onSubmap, onOpen,
    availabilityUrl, groupDetailsUrl, onOltRefresh, onApRefresh, onApLatency, onDelete, insidePanel = false
  } = {}) {
    const menu = document.createElement('div');
    menu.className = 'host-action-menu equipment-action-menu';
    menu.setAttribute('popover', 'auto');
    menu.setAttribute('role', 'menu');
    menu.setAttribute('aria-label', groupId ? 'Ações do grupo de hosts' : 'Ações do host');
    const actions = [];
    let refreshPanel;
    function section(label) {
      const group = document.createElement('div');
      group.setAttribute('role', 'group');
      group.setAttribute('aria-label', label);
      const heading = document.createElement('p');
      heading.className = 'equipment-action-label';
      heading.textContent = label;
      group.append(heading);
      menu.append(group);
      return group;
    }
    const icons = {
      browser: '<circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3a18 18 0 0 1 0 18 18 18 0 0 1 0-18Z"/>',
      window: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M3 8h18"/>',
      terminal: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="m7 9 3 3-3 3m6 0h4"/>',
      copy: '<rect x="8" y="7" width="12" height="15" rx="2"/><path d="M16 7V4H4v13h4"/>',
      inventory: '<rect x="4" y="3" width="16" height="18" rx="2"/><path d="M8 8h8M8 12h8M8 16h5"/>',
      settings: '<circle cx="12" cy="12" r="3"/><path d="M12 2v3m0 14v3M2 12h3m14 0h3M5 5l2 2m10 10 2 2M5 19l2-2M17 7l2-2"/>',
      map: '<path d="m3 6 6-3 6 3 6-3v15l-6 3-6-3-6 3ZM9 3v15m6-12v15"/>',
      activity: '<use href="/icons.svg#activity"></use>',
      alert: '<use href="/icons.svg#alert"></use>',
      refresh: '<use href="/icons.svg#refresh"></use>',
      trash: '<use href="/icons.svg#trash"></use>',
      pulse: '<path d="M2 12h5l3-9 4 18 3-9h5"/>'
    };
    function action(group, label, href, icon, handler) {
      const item = document.createElement(href ? 'a' : 'button');
      if (href) item.href = href;
      else item.type = 'button';
      item.setAttribute('role', 'menuitem');
      item.setAttribute('tabindex', '-1');
      item.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${icons[icon]}</svg>`;
      const text = document.createElement('span');
      text.textContent = label;
      item.append(text);
      item.actionGroup = group;
      group.append(item); actions.push(item);
      item.addEventListener('click', event => {
        if (item.disabled) { event?.preventDefault(); return; }
        menu.hidePopover();
        link.focus();
        handler?.();
      });
      return item;
    }
    if (groupId) {
      const group = section('Grupo de Host');
      const id = encodeURIComponent(groupId);
      action(group, 'Disponibilidade', availabilityUrl || '/disponibilidade?groupId=' + id, 'activity');
      action(group, 'Incidentes', '/incidentes?groupId=' + id, 'alert');
      action(group, 'Abrir Grupo', groupDetailsUrl || '/diagnostico/grupos/' + id, 'inventory');
      const submap = action(group, 'Submapa', null, 'map', onSubmap);
      submap.disabled = !onSubmap;
      if (!onSubmap) submap.title = 'Nenhum submapa configurado.';
      action(group, 'Configurações', null, 'settings').disabled = true;
    } else {
      const access = section('Acesso');
      const url = winboxUrl(ip);
      const browser = action(access, 'Navegador', url?.replace(/^winbox:/, 'http:'), 'browser');
      if (url) { browser.target = '_blank'; browser.rel = 'noopener noreferrer'; }
      action(access, 'WinBox', url, 'window').disabled = !url;
      for (const [label, protocol] of [['SSH', 'ssh'], ['Telnet', 'telnet']]) {
        const item = action(access, label, null, 'terminal', () => openTerminal(protocol, hostId));
        item.disabled = !hostId;
        item.title = hostId ? `Requer um cliente local associado ao protocolo ${protocol}.` : 'Ação disponível para hosts cadastrados.';
      }
      const copy = action(access, 'Copiar IP do equipamento', null, 'copy', async () => {
        try { await navigator.clipboard.writeText(String(ip).trim()); window.notify?.('IP copiado'); }
        catch { window.notify?.('Não foi possível copiar o IP. Verifique a permissão da área de transferência.', 'error'); }
      });
      for (const item of [browser, copy]) item.disabled = !url;
      const host = section('HOST');
      const id = encodeURIComponent(hostId || '');
      for (const [label, icon] of [['Inventário', 'inventory'], ['Dados Recentes', 'pulse']]) {
        const item = action(host, label, null, icon);
        item.disabled = true;
        item.title = 'Será implementado em breve.';
      }
      action(host, 'Disponibilidade', hostId ? availabilityUrl || '/disponibilidade?hostId=' + id : null, 'activity').disabled = !hostId;
      action(host, 'Incidentes', hostId ? '/incidentes?hostId=' + id : null, 'alert').disabled = !hostId;
      action(host, 'Grupo', groupUrl, 'activity', groupUrl ? undefined : () => openHostGroup(hostId)).disabled = !hostId;
      let panelUrl;
      const panel = action(host, 'Painel', null, 'window', () => {
        if (panelUrl) window.location.href = panelUrl;
      });
      panel.hidden = insidePanel;
      panel.disabled = true;
      panel.title = 'Disponível para OLTs e Access Points cadastrados.';
      let equipmentType;
      const isAdmin = document.querySelector?.('meta[name="host-menu-can-configure"]')?.content !== 'false';
      const refresh = action(host, 'Atualizar', null, 'refresh', () => {
        if (equipmentType === 'AP') {
          if (onApRefresh) onApRefresh();
          else window.location.href = '/ap/' + id + '#atualizar-ap';
        } else if (onOltRefresh) onOltRefresh();
        else window.location.href = '/olt/' + id + '#atualizar-olt';
      });
      refresh.hidden = refresh.disabled = true;
      if (!isAdmin) refresh.title = 'Apenas administradores podem atualizar equipamentos.';
      const latency = action(host, 'Executar avaliação de latência', null, 'pulse', () => {
        if (onApLatency) onApLatency();
        else window.location.href = '/ap/' + id + '#avaliacao-latencia';
      });
      latency.hidden = latency.disabled = true;
      const settings = action(host, 'Configurações', null, 'settings', () => window.HostConfiguration.open(hostId, link));
      settings.disabled = !hostId || !canConfigure || !isAdmin;
      if (insidePanel && isAdmin && hostId && typeof onDelete === 'function') {
        action(host, 'Excluir', null, 'trash', onDelete).classList.add('equipment-action-danger');
      }
      let pending;
      refreshPanel = () => {
        if (!hostId || pending) return;
        panelUrl = null;
        equipmentType = null;
        panel.disabled = true;
        refresh.hidden = refresh.disabled = true;
        latency.hidden = latency.disabled = true;
        panel.title = 'Consultando cadastro do equipamento…';
        pending = Promise.resolve().then(async () => {
          try {
            const response = await fetch('/api/hosts/' + id + '/panel');
            if (!response.ok) throw new Error();
            const { type } = await response.json();
            equipmentType = type;
            panelUrl = type === 'OLT' ? '/olt/' + id : type === 'AP' ? '/ap/' + id : null;
            panel.disabled = insidePanel || !panelUrl;
            refresh.hidden = type !== 'OLT' && type !== 'AP';
            refresh.disabled = refresh.hidden || !isAdmin;
            latency.hidden = latency.disabled = type !== 'AP';
            if (menu.matches?.(':popover-open')) positionMenu();
            panel.title = panelUrl ? '' : 'Disponível para OLTs e Access Points cadastrados.';
          } catch {
            panel.title = 'Não foi possível consultar o cadastro do equipamento.';
          } finally {
            pending = null;
          }
        });
      };
    }
    const enabled = () => actions.filter(item => !item.disabled && !item.hidden && !item.actionGroup.hidden);
    menu.addEventListener('keydown', event => {
      if (event.key === 'Escape') { event.preventDefault(); menu.hidePopover(); link.focus(); return; }
      if (event.key === 'Tab') { menu.hidePopover(); return; }
      const items = enabled();
      const index = items.indexOf(document.activeElement);
      let next;
      if (event.key === 'ArrowDown') next = (index + 1) % items.length;
      if (event.key === 'ArrowUp') next = (index - 1 + items.length) % items.length;
      if (event.key === 'Home') next = 0;
      if (event.key === 'End') next = items.length - 1;
      if (next !== undefined) { event.preventDefault(); items[next]?.focus(); }
    });
    function positionMenu() {
      const bounds = link.getBoundingClientRect();
      menu.style.left = `${Math.max(8, Math.min(bounds.left, window.innerWidth - 306))}px`;
      menu.style.top = `${bounds.bottom + 6}px`;
      menu.style.maxHeight = `${Math.max(0, window.innerHeight - 16)}px`;
      if (menu.getBoundingClientRect().bottom > window.innerHeight) {
        menu.style.top = `${Math.max(8, bounds.top - menu.offsetHeight - 6)}px`;
      }
    }
    if (link.tagName !== 'BUTTON') link.href = fallbackUrl || '#';
    link.setAttribute('class', `${link.getAttribute?.('class') || link.className?.baseVal || link.className || ''} host-action-link`);
    link.setAttribute('aria-haspopup', 'menu');
    link.setAttribute('aria-expanded', 'false');
    link.addEventListener('click', event => {
      if (fallbackUrl && (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)) return;
      event.preventDefault();
      if (menu.matches?.(':popover-open')) { menu.hidePopover(); return; }
      onOpen?.();
      menu.showPopover();
      positionMenu();
      refreshPanel?.();
      enabled()[0]?.focus();
    });
    menu.addEventListener('toggle', event => {
      link.setAttribute('aria-expanded', String(event.newState === 'open'));
    });
    container.append(menu);
    return menu;
  }
  function attachTableLinks(tableBody) {
    const canConfigure = Boolean(document.getElementById('host-dialog'));
    for (const link of tableBody.querySelectorAll('[data-ipam-host-link]')) {
      attach(link, link.parentElement, {
        ip: link.dataset.ipamHostAddress,
        hostId: link.dataset.ipamHostLink,
        fallbackUrl: link.href,
        canConfigure,
      });
    }
  }

  function bindLinks(root) {
    root?.addEventListener('click', event => {
      const link = event.target.closest('[data-host-menu-id]');
      if (!link || link.hasAttribute('aria-expanded')) return;
      attach(link, link.parentElement, {
        hostId: link.dataset.hostMenuId,
        ip: link.dataset.managementIp,
        fallbackUrl: link.href
      });
    }, { capture: true });
  }

  return { attach, attachTableLinks, bindLinks, winboxUrl, openTerminal };
})();
