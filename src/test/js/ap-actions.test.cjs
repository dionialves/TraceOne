const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

for (const isAdmin of [false, true]) {
  test(`the AP uses the unified host menu with delete as the final action (delete permission admin=${isAdmin})`, async () => {
    class Element {
      constructor() { this.children = []; this.handlers = {}; this.style = {}; }
      classList = new Set();
      append(item) { this.children.push(item); }
      setAttribute() {}
      addEventListener(type, callback) { this.handlers[type] = callback; }
      getBoundingClientRect() { return { left:20, top:20, bottom:56 }; }
      showPopover() { this.open = true; }
      hidePopover() { this.open = false; }
      focus() {}
    }
    const trigger = new Element();
    trigger.tagName = 'BUTTON';
    trigger.parentElement = new Element();
    let latencyOpened = false, refreshOpened = false;
    const dialog = { showModal() { refreshOpened = true; this.open = true; } };
    let confirmed = false, redirect;
    const requests = [];
    const context = {
      document: {
        getElementById: id => ({ 'ap-settings': trigger, 'ap-refresh-dialog': isAdmin ? dialog : null })[id],
        querySelector: selector => selector.startsWith('meta') ? { content: String(isAdmin) } : ({ dataset:{
          hostId:'42', managementIp:'192.0.2.1', manufacturer:'Ubiquiti', canDeleteAp:String(isAdmin),
        } }),
        createElement: () => new Element(),
      },
      innerWidth:1000,
      innerHeight:700,
      ApLatency: { open() { latencyOpened = true; } },
      confirm: () => confirmed,
      fetch: async (url, options) => {
        if (url.endsWith('/panel')) return { ok: true, json: async () => ({ type: 'AP' }) };
        requests.push([url, options?.method]); return { ok:true };
      },
      location: { assign(url) { redirect = url; } },
    };
    context.window = context;
    for (const script of ['host-menu', 'ap-actions']) {
      vm.runInNewContext(fs.readFileSync('src/main/resources/static/' + script + '.js', 'utf8'), context);
    }
    trigger.handlers.click({ preventDefault() {} });
    const menu = trigger.parentElement.children[0];
    const [access, host] = menu.children;
    assert.equal(menu.children.length, 2);
    assert.equal(menu.className, 'host-action-menu equipment-action-menu');
    assert.equal(access.children[1].href, 'http://192.0.2.1');
    assert.equal(access.children[1].target, '_blank');
    assert.equal(access.children[2].children[0].textContent, 'WinBox');
    assert.equal(host.children[3].href, '/disponibilidade?hostId=42');
    assert.equal(host.children[4].href, '/incidentes?hostId=42');
    assert.equal(host.children[6].children[0].textContent, 'Painel');
    assert.equal(host.children[6].hidden, true);
    assert.equal(host.children[9].children[0].textContent, 'Configurações');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(host.children[7].hidden, false);
    assert.equal(host.children[7].children[0].textContent, 'Atualizar');
    assert.equal(host.children[7].disabled, !isAdmin);
    host.children[7].handlers.click();
    assert.equal(refreshOpened, isAdmin);
    assert.equal(host.children[8].hidden, false);
    assert.equal(host.children[8].children[0].textContent, 'Executar avaliação de latência');
    host.children[8].handlers.click();
    assert.equal(latencyOpened, true);
    const remove = host.children.find(item => item.children[0]?.textContent === 'Excluir');
    if (!isAdmin) {
      assert.equal(remove, undefined);
      return;
    }
    assert.equal(remove, host.children.at(-1));
    assert.ok(remove.classList.has('equipment-action-danger'));
    remove.handlers.click();
    assert.equal(requests.length, 0);
    confirmed = true;
    remove.handlers.click();
    remove.handlers.click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(requests, [['/api/ap/42', 'DELETE']]);
    assert.equal(redirect, '/ap');
  });
}
