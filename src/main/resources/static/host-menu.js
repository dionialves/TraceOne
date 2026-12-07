/* Shared host actions, using the native popover for dismissal and focus handling. */
window.HostMenu = (() => {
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
    availabilityUrl, onApConnection, onApLatency, onApDelete, oltPanelUrl, onOltRefresh, onOltDelete, showWinBox = true
  } = {}) {
    const menu = document.createElement('div');
    menu.className = 'host-action-menu equipment-action-menu';
    menu.setAttribute('popover', 'auto');
    menu.setAttribute('role', 'menu');
    menu.setAttribute('aria-label', onOltRefresh ? 'Ações da OLT' : groupId ? 'Ações do grupo de hosts' : 'Ações do host');
    const actions = [];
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
      item.addEventListener('click', () => {
        menu.hidePopover();
        link.focus();
        handler?.();
      });
      return item;
    }
    if (groupId) {
      const group = section(availabilityUrl ? 'Grupo de Host' : 'Grupo de hosts');
      if (availabilityUrl) action(group, 'Disponibilidade', availabilityUrl, 'activity');
      action(group, 'Incidentes', `/incidentes?groupId=${encodeURIComponent(groupId)}`, 'alert');
      action(group, availabilityUrl ? 'Abrir Grupo' : 'Hosts do Grupo',
        `/diagnostico/grupos/${encodeURIComponent(groupId)}`, 'inventory');
      if (availabilityUrl) {
        action(group, 'Configurações', null, 'settings').disabled = true;
      } else {
        const submap = action(group, 'Submapa', null, 'map', onSubmap);
        submap.disabled = !onSubmap;
        if (!onSubmap) submap.title = 'Nenhum submapa configurado.';
      }
    } else {
      const access = section('Acesso');
      const url = winboxUrl(ip);
      const browser = action(access, 'Navegador', url?.replace(/^winbox:/, 'http:'), 'browser');
      if (url) { browser.target = '_blank'; browser.rel = 'noopener noreferrer'; }
      if (showWinBox) action(access, 'WinBox', url, 'window').disabled = !url;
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
      if (hostId) {
        const host = section('HOST');
        for (const [label, icon] of [['Inventário', 'inventory'], ['Dados Recentes', 'pulse']]) {
          const item = action(host, label, null, icon);
          item.disabled = true;
          item.title = 'Será implementado em breve.';
        }
        if (availabilityUrl) action(host, 'Disponibilidade', availabilityUrl, 'activity');
        action(host, 'Incidentes', `/incidentes?hostId=${encodeURIComponent(hostId)}`, 'alert');
        action(host, 'Grupo', groupUrl, 'activity', groupUrl ? undefined : () => openHostGroup(hostId));
        if (canConfigure) {
          action(host, 'Configurações', null, 'settings', () => window.HostConfiguration.open(hostId, link));
        }
      }
    }
    if (oltPanelUrl || onOltRefresh || onOltDelete) {
      const olt = section('OLT');
      if (oltPanelUrl) action(olt, 'Abrir painel', oltPanelUrl, 'window');
      if (onOltRefresh) action(olt, 'Atualizar', null, 'refresh', onOltRefresh);
      if (onOltDelete) {
        action(olt, 'Excluir', null, 'trash', onOltDelete).classList.add('equipment-action-danger');
      }
    }
    if (!groupId && hostId && onApConnection) {
      const ap = section('Access Point');
      action(ap, 'Conectar', null, 'refresh', onApConnection).id = 'ap-menu-connect';
      action(ap, 'Executar avaliação de latência', null, 'pulse', onApLatency);
      if (onApDelete) {
        action(ap, 'Excluir', null, 'trash', onApDelete).classList.add('equipment-action-danger');
      }
    } else if (!groupId && hostId && window.AccessPointLinks) {
      const ap = section('Access Point');
      ap.hidden = true;
      const details = action(ap, 'Abrir painel', '#', 'window');
      const latency = action(ap, 'Executar avaliação de latência', '#', 'pulse');
      window.AccessPointLinks.attach(details, hostId, href => {
        latency.href = href + '#avaliacao-latencia';
        ap.hidden = false;
      });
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
    if (link.tagName !== 'BUTTON') link.href = fallbackUrl || '#';
    link.setAttribute('class', `${link.getAttribute?.('class') || link.className?.baseVal || link.className || ''} host-action-link`);
    link.setAttribute('aria-haspopup', 'menu');
    link.setAttribute('aria-expanded', 'false');
    link.addEventListener('click', event => {
      if (fallbackUrl && (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)) return;
      event.preventDefault();
      if (menu.matches?.(':popover-open')) { menu.hidePopover(); return; }
      const bounds = link.getBoundingClientRect();
      menu.style.left = `${Math.max(8, Math.min(bounds.left, window.innerWidth - 306))}px`;
      menu.style.top = `${bounds.bottom + 6}px`;
      menu.style.maxHeight = `${Math.max(0, window.innerHeight - 16)}px`;
      onOpen?.();
      menu.showPopover();
      if (menu.getBoundingClientRect().bottom > window.innerHeight) {
        menu.style.top = `${Math.max(8, bounds.top - menu.offsetHeight - 6)}px`;
      }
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

  return { attach, attachTableLinks, winboxUrl, openTerminal };
})();
