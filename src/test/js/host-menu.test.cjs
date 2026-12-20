const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
function surface() {
  class Element {
    constructor() { this.children = []; this.listeners = {}; this.attributes = {}; this.style = {}; this.className = ''; this.classList = { add: name => { this.className += ' ' + name; } }; }
    append(...items) { this.children.push(...items); }
    setAttribute(key, value) { this.attributes[key] = value; }
    addEventListener(key, fn) { this.listeners[key] = fn; }
    getBoundingClientRect() { return { left: 950, top: 650, bottom: 680 }; }
    showPopover() { this.open = true; }
    hidePopover() { this.open = false; }
    focus() { this.focused = true; }
  }
  const handlers = {};
  const context = { document: {
    createElement: () => new Element(),
    addEventListener(type, callback, options) { handlers[type] = { callback, options }; }
  }, innerWidth: 1000, innerHeight: 700, URL, location: {} };
  context.window = context;
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/host-menu.js', 'utf8'), context);
  return { context, api: context.HostMenu, link: new Element(), container: new Element(), handlers };
}
test('host menu offers access actions and launches WinBox only on explicit action', () => {
  const { api, link, container } = surface();
  api.attach(link, container, { ip: '10.0.0.1', groupUrl: '/diagnostico/grupos/g' });
  const menu = container.children[0];
  const access = menu.children[0];
  assert.equal(access.children[1].href, 'http://10.0.0.1');
  assert.equal(access.children[2].href, 'winbox://10.0.0.1');
  assert.equal(access.children[3].href, undefined);
  assert.equal(access.children[3].type, 'button');
  assert.equal(access.children[3].disabled, true);
  assert.equal(access.children[4].disabled, true);
  assert.equal(access.children[5].disabled, false);
  let prevented = false;
  link.listeners.click({ preventDefault() { prevented = true; } });
  assert.equal(prevented, true);
  assert.equal(menu.open, true);
  assert.equal(access.children[1].focused, true);
  menu.listeners.toggle({ newState: 'open' });
  assert.equal(link.attributes['aria-expanded'], 'true');
  access.children[2].listeners.click();
  assert.equal(menu.open, false);
});
test('missing and malformed addresses never produce a WinBox action', () => {
  const { api } = surface();
  for (const ip of ['', null, '10.0.0.1/path', 'user@host', '10.0.0.1?x', '<script>']) {
    assert.equal(api.winboxUrl(ip), null);
  }
  assert.equal(api.winboxUrl(' 10.0.0.1 '), 'winbox://10.0.0.1');
  assert.equal(api.winboxUrl('2001:db8::1'), 'winbox://[2001:db8::1]');
});
for (const [type, prefix] of [['AP', 'ap'], ['OLT', 'olt'], ['NONE', null]]) {
  test(`Painel is resolved from local registration (${type}) on menu open`, async () => {
    const { context, api, link, container } = surface();
    let requests = 0;
    context.fetch = async url => {
      assert.equal(url, '/api/hosts/host%2F42/panel');
      requests++;
      return { ok: true, json: async () => ({ type }) };
    };
    api.attach(link, container, { ip: '10.0.0.1', hostId: 'host/42' });
    const [access, host] = container.children[0].children;
    assert.equal(container.children[0].children.length, 2);
    assert.deepEqual(access.children.slice(1).map(item => item.children[0].textContent),
      ['Navegador', 'WinBox', 'SSH', 'Telnet', 'Copiar IP do equipamento']);
    assert.deepEqual(host.children.slice(1).filter(item => !item.hidden).map(item => item.children[0].textContent),
      ['Inventário', 'Dados Recentes', 'Disponibilidade', 'Incidentes', 'Grupo', 'Painel', 'Configurações']);
    const panel = host.children[6];
    assert.equal(panel.disabled, true);
    assert.equal(requests, 0);
    link.listeners.click({ preventDefault() {} });
    await new Promise(setImmediate);
    assert.equal(requests, 1);
    assert.equal(panel.disabled, !prefix);
    panel.listeners.click();
    assert.equal(context.location.href, prefix ? '/' + prefix + '/host%2F42' : undefined);
    const refresh = host.children[7], latency = host.children[8];
    assert.equal(refresh.children[0].textContent, 'Atualizar');
    assert.equal(refresh.hidden, type !== 'OLT' && type !== 'AP');
    assert.equal(latency.children[0].textContent, 'Executar avaliação de latência');
    assert.equal(latency.hidden, type !== 'AP');
    if (type === 'OLT') {
      assert.deepEqual(host.children.slice(1).filter(item => !item.hidden).map(item => item.children[0].textContent).slice(-3), ['Painel', 'Atualizar', 'Configurações']);
      refresh.listeners.click();
      assert.equal(context.location.href, '/olt/host%2F42#atualizar-olt');
    }
    if (type === 'AP') {
      assert.deepEqual(host.children.slice(1).filter(item => !item.hidden).map(item => item.children[0].textContent).slice(-4),
        ['Painel', 'Atualizar', 'Executar avaliação de latência', 'Configurações']);
      refresh.listeners.click();
      assert.equal(context.location.href, '/ap/host%2F42#atualizar-ap');
      latency.listeners.click();
      assert.equal(context.location.href, '/ap/host%2F42#avaliacao-latencia');
    }
  });
}

test('panel lookup failure does not enable the action; reopening can retry', async () => {
  const { context, api, link, container } = surface();
  let fail = true;
  context.fetch = async () => fail ? { ok: false } : { ok: true, json: async () => ({ type: 'OLT' }) };
  api.attach(link, container, { hostId: '42', canConfigure: false });
  const host = container.children[0].children[1];
  assert.equal(host.children[9].disabled, true);
  link.listeners.click({ preventDefault() {} });
  await new Promise(setImmediate);
  assert.equal(host.children[6].disabled, true);
  assert.match(host.children[6].title, /Não foi possível/);
  fail = false;
  link.listeners.click({ preventDefault() {} });
  await new Promise(setImmediate);
  assert.equal(host.children[6].disabled, false);
});

test('host section disables future features and offers incidents, group and settings', () => {
  const { context, api, link, container } = surface();
  let opened;
  context.HostConfiguration = { open(id, trigger) { opened = { id, trigger }; } };
  api.attach(link, container, { hostId: 'host/42', ip: '192.0.2.42', groupUrl: '/diagnostico/grupos/12' });
  const host = container.children[0].children[1];
  assert.equal(host.children[0].textContent, 'HOST');
  assert.equal(host.children[1].disabled, true);
  assert.equal(host.children[2].disabled, true);
  assert.equal(host.children[3].href, '/disponibilidade?hostId=host%2F42');
  assert.equal(host.children[4].href, '/incidentes?hostId=host%2F42');
  assert.equal(host.children[5].children[0].textContent, 'Grupo');
  assert.equal(host.children[5].href, '/diagnostico/grupos/12');
  assert.equal(host.children[9].type, 'button');
  host.children[9].listeners.click();
  assert.equal(opened.id, 'host/42');
  assert.equal(opened.trigger, link);
});

test('Grupo looks up the host group on demand when the page has no group link', async () => {
  const { context, api, link, container } = surface();
  let requests = 0;
  context.fetch = async path => {
    assert.equal(path, '/api/hosts/42/groups');
    requests++;
    return { ok: true, json: async () => [{ id: 'g/12' }, { id: 'g/13' }] };
  };
  api.attach(link, container, { hostId: '42' });
  assert.equal(requests, 0);
  const group = container.children[0].children[1].children[5];
  group.listeners.click();
  await new Promise(setImmediate);
  assert.equal(requests, 1);
  assert.equal(context.location.href, '/diagnostico/grupos/g%2F12');
});

test('SSH and Telnet launch separate local protocols using only the configured address and port', async () => {
  const { context, api, link, container } = surface();
  let requests = 0;
  context.fetch = async path => {
    assert.equal(path, '/api/hosts/42/terminal-access');
    requests++;
    return { ok: true, json: async () => ({ address: '2001:db8::42', sshPort: 2222, telnetPort: 2323, login: 'ignored' }) };
  };
  api.attach(link, container, { ip: '192.0.2.42', hostId: '42' });
  assert.equal(requests, 0);
  const [, , , ssh, telnet] = container.children[0].children[0].children;
  assert.equal(ssh.disabled, false);
  assert.equal(telnet.disabled, false);
  ssh.listeners.click();
  await new Promise(setImmediate);
  assert.equal(context.location.href, 'ssh://[2001:db8::42]:2222');
  telnet.listeners.click();
  await new Promise(setImmediate);
  assert.equal(context.location.href, 'telnet://[2001:db8::42]:2323');
  assert.equal(requests, 2);
});

test('terminal actions reject URL credentials, malformed hosts and invalid ports', async () => {
  const { context, api } = surface();
  const errors = [];
  context.notify = message => errors.push(message);
  for (const access of [
    { address: 'admin@router.example', sshPort: 22 },
    { address: 'a:b', sshPort: 22 },
    { address: 'router.example', sshPort: 65536 }
  ]) {
    context.fetch = async () => ({ ok: true, json: async () => access });
    await api.openTerminal('ssh', '42');
  }
  assert.equal(context.location.href, undefined);
  assert.equal(errors.length, 3);
});

test('group menu offers only group actions and opens configured submap explicitly', () => {
  for (const configured of [false, true]) {
    const { api, link, container } = surface();
    let opened = 0, navigated = 0;
    api.attach(link, container, { groupId: 'g/42', onOpen: () => opened++,
      onSubmap: configured ? () => navigated++ : undefined });
    const menu = container.children[0];
    assert.equal(menu.attributes['aria-label'], 'Ações do grupo de hosts');
    assert.equal(menu.children.length, 1);
    const items = menu.children[0].children.slice(1);
    assert.deepEqual(items.map(item => item.children[0].textContent),
      ['Disponibilidade', 'Incidentes', 'Abrir Grupo', 'Submapa', 'Configurações']);
    assert.equal(items[3].disabled, !configured);
    assert.equal(items[4].disabled, true);
    assert.equal(items[0].href, '/disponibilidade?groupId=g%2F42');
    assert.equal(items[1].href, '/incidentes?groupId=g%2F42');
    assert.equal(items[2].href, '/diagnostico/grupos/g%2F42');
    link.listeners.click({ preventDefault() {} });
    assert.equal(opened, 1);
    assert.equal(navigated, 0);
    assert.equal(items[0].focused, true);
    if (configured) {
      items[3].listeners.click();
      assert.equal(navigated, 1);
      assert.equal(menu.open, false);
    }
  }
});

test('users can open an OLT panel but cannot launch its update', async () => {
  const { context, api, link, container } = surface();
  context.document.querySelector = () => ({ content: 'false' });
  context.fetch = async () => ({ ok: true, json: async () => ({ type: 'OLT' }) });
  api.attach(link, container, { hostId: '42' });
  link.listeners.click({ preventDefault() {} });
  await new Promise(setImmediate);
  const host = container.children[0].children[1];
  assert.equal(host.children[6].disabled, false);
  assert.equal(host.children[7].hidden, false);
  assert.equal(host.children[7].disabled, true);
  host.children[7].listeners.click();
  assert.equal(context.location.href, undefined);
});

test('the equipment panel menu hides Painel and retains its specific action', async () => {
  for (const [type, label] of [['OLT', 'Atualizar'], ['AP', 'Executar avaliação de latência']]) {
    const { context, api, link, container } = surface();
    context.fetch = async () => ({ ok: true, json: async () => ({ type }) });
    api.attach(link, container, { hostId: '42', insidePanel: true });
    const host = container.children[0].children[1];
    assert.equal(host.children[6].hidden, true);
    link.listeners.click({ preventDefault() {} });
    await new Promise(setImmediate);
    assert.equal(host.children[6].disabled, true);
    assert.deepEqual(host.children.slice(1).filter(item => !item.hidden).map(item => item.children[0].textContent).slice(type === 'AP' ? -4 : -3),
      type === 'AP' ? ['Grupo', 'Atualizar', label, 'Configurações'] : ['Grupo', label, 'Configurações']);
  }
});

test('Excluir is the last host action only inside an authorized equipment panel', () => {
  for (const [insidePanel, admin, callback, groupId] of [
    [true, true, true], [false, true, true], [true, false, true],
    [true, true, false], [true, true, true, 'group']
  ]) {
    const { context, api, link, container } = surface();
    context.document.querySelector = () => ({ content: String(admin) });
    let deleted = 0;
    api.attach(link, container, {
      hostId: '42', groupId, insidePanel, onDelete: callback ? () => deleted++ : undefined
    });
    const menu = container.children[0];
    const items = menu.children.flatMap(section => section.children.slice(1));
    const remove = items.find(item => item.children[0].textContent === 'Excluir');
    if (insidePanel && admin && callback && !groupId) {
      assert.equal(remove, items.at(-1));
      assert.match(remove.className, /equipment-action-danger/);
      menu.listeners.keydown({ key: 'End', preventDefault() {} });
      assert.equal(remove.focused, true);
      remove.listeners.click();
      assert.equal(deleted, 1);
      assert.equal(menu.open, false);
    } else {
      assert.equal(remove, undefined);
      assert.equal(deleted, 0);
    }
  }
});

test('every open host or group menu blocks background scrolling until its native popover closes', () => {
  for (const config of [
    { hostId: '42' }, { groupId: '9' },
    { hostId: '42', insidePanel: true, onDelete() {} }
  ]) {
    const { context, api, link, container, handlers } = surface();
    let activeMenu;
    context.document.querySelector = selector => selector === '.host-action-menu:popover-open'
      ? (activeMenu?.open ? activeMenu : null) : null;
    api.attach(link, container, config);
    const menu = container.children[0];
    const inside = {};
    const outside = {};
    menu.contains = target => target === inside;

    function dispatch(type, target, key) {
      let prevented = false, stopped = false;
      handlers[type].callback({
        target, key,
        preventDefault() { prevented = true; },
        stopPropagation() { stopped = true; }
      });
      return [prevented, stopped];
    }
    assert.equal(handlers.wheel.options.capture, true);
    assert.equal(handlers.wheel.options.passive, false);
    assert.equal(handlers.touchmove.options.passive, false);
    assert.deepEqual(dispatch('wheel', outside), [false, false]);
    activeMenu = menu;
    link.listeners.click({ preventDefault() {} });
    for (const [type, key] of [['wheel'], ['touchmove'], ['keydown', 'PageDown'], ['keydown', 'ArrowUp']]) {
      assert.deepEqual(dispatch(type, outside, key), [true, true]);
      assert.deepEqual(dispatch(type, inside, key), [false, false]);
    }
    assert.deepEqual(dispatch('keydown', outside, 'Escape'), [false, false]);
    menu.hidePopover(); // Native dismissal, including a click outside.
    assert.deepEqual(dispatch('wheel', outside), [false, false]);
    link.listeners.click({ preventDefault() {} });
    activeMenu = null; // A redraw can remove the open popover from the DOM.
    assert.deepEqual(dispatch('touchmove', outside), [false, false]);
  }
});

test('the shared stylesheet locks the document only during an open menu and contains internal scrolling', () => {
  const css = fs.readFileSync('src/main/resources/static/host-menu.css', 'utf8');
  assert.match(css, /html:has\(\.host-action-menu:popover-open\),\s*body:has\(\.host-action-menu:popover-open\)\s*\{\s*overflow:hidden/);
  assert.match(css, /\.host-action-menu\s*\{\s*overscroll-behavior:contain/);
});
