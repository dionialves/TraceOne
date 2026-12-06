const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

test('the AP action button opens the shared host menu with local latency assessment', () => {
  class Element {
    constructor() { this.children = []; this.handlers = {}; this.style = {}; }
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
  let latencyOpened = false, connectionToggled = false;
  const context = {
    document: {
      getElementById: id => id === 'ap-settings' ? trigger : { click() { connectionToggled = true; } },
      querySelector: () => ({ dataset:{ hostId:'42', managementIp:'192.0.2.1', manufacturer:'Ubiquiti', api:'unavailable' } }),
      createElement: () => new Element(),
    },
    innerWidth:1000,
    innerHeight:700,
    ApLatency: { open() { latencyOpened = true; } },
  };
  context.window = context;
  for (const script of ['host-menu', 'ap-actions']) {
    vm.runInNewContext(fs.readFileSync('src/main/resources/static/' + script + '.js', 'utf8'), context);
  }
  trigger.handlers.click({ preventDefault() {} });
  const menu = trigger.parentElement.children[0];
  const [access, ap, host] = menu.children;
  assert.equal(menu.className, 'host-action-menu equipment-action-menu');
  assert.equal(access.children[1].href, 'http://192.0.2.1');
  assert.equal(access.children[1].target, '_blank');
  assert.ok(access.children.slice(1).every(item => item.children[0].textContent !== 'WinBox'));
  assert.equal(ap.children[1].id, 'ap-menu-connect');
  assert.equal(ap.children[1].children[0].textContent, 'Conectar');
  ap.children[1].handlers.click();
  assert.equal(connectionToggled, true);
  assert.equal(host.children[3].href, '/disponibilidade?hostId=42');
  assert.equal(host.children[4].href, '/incidentes?hostId=42');
  assert.equal(host.children[6].children[0].textContent, 'Configurações');
  ap.children[2].handlers.click();
  assert.equal(menu.open, false);
  assert.equal(latencyOpened, true);
});
