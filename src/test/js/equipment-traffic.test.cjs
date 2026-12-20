const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const script = fs.readFileSync('src/main/resources/static/equipment-traffic.js', 'utf8');
const flush = () => new Promise(resolve => setImmediate(resolve));

function surface(url, fetch) {
  class Element {
    constructor() {
      this.children = [];
      this.events = {};
      this.style = { setProperty() {} };
    }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
    add(option) { this.append(option); }
    addEventListener(type, callback) { this.events[type] = callback; }
  }
  const elements = Object.fromEntries(
    ['select', 'canvas', '.interface-traffic-guide', '[data-values]', '[data-history]']
      .map(key => [key, new Element()])
  );
  const card = Object.assign(new Element(), {
    dataset: { url },
    querySelector: key => elements[key],
  });
  const window = {
    addEventListener() {},
    ChartTooltip: { create: () => new Element() },
  };
  vm.runInNewContext(script, {
    window, fetch, URL, AbortController, location: { href: 'https://traceone.test/ap/42' },
    document: { createElement: () => new Element() },
    ResizeObserver: class { observe() {} unobserve() {} },
    Option: class { constructor(text, value) { Object.assign(this, { text, value }); } },
  });
  window.EquipmentTrafficChart.init(card);
  return elements;
}
const response = data => ({
  ok: true, headers: { get: () => 'application/json' }, json: async () => data,
});

test('shared equipment chart selects the busiest interface returned by the backend and reloads on change', async () => {
  for (const endpoint of ['/api/ap/42/monitoramento', '/olt/42/monitoramento']) {
    const calls = [];
    const elements = surface(endpoint, async url => {
      calls.push(url);
      return response({
        interfaces: [{ id: '1', name: 'ether1' }, { id: '2', name: 'wlan1' }],
        selectedInterface: '2',
        metrics: { traffic: [{ name: 'Download (RX)', units: 'bps', points: [] }] },
        historyUnavailable: false,
      });
    });
    await flush();
    assert.equal(calls[0].pathname, endpoint);
    assert.equal(elements.select.value, '2');
    assert.equal(elements.select.disabled, false);
    assert.equal(elements.select.children.length, 2);
    elements.select.value = '1';
    await elements.select.events.change();
    assert.equal(calls[1].searchParams.get('interfaceId'), '1');
    assert.equal(elements.canvas.hidden, true);
    assert.match(elements['[data-history]'].textContent, /24 horas/);
  }
});

test('shared equipment chart handles unavailable Zabbix without drawing a zero reading', async () => {
  const elements = surface('/api/ap/42/monitoramento', async () => { throw new Error('offline'); });
  await flush();
  assert.match(elements['[data-values]'].textContent, /Não foi possível consultar o Zabbix/);
});
