const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const source = fs.readFileSync('src/main/resources/static/query-filters.js', 'utf8');
function surface(pathname, controls = [], clearFilters, clearOnStart = true) {
  const removed = [], navigated = [];
  for (const control of controls) control.closest ??= () => null;
  const row = { dataset: {clearFilters}, children: [], listeners: {}, matches: () => true, append(node) { this.children.push(node); },
    addEventListener(key, callback) { this.listeners[key] = callback; },
    querySelectorAll: () => controls, dispatchEvent(event) { this.event = event.type; } };
  const node = () => ({ children: [], attributes: {}, listeners: {}, append(child) { this.children.push(child); },
    toggleAttribute(key, active) { if (active) this.attributes[key] = ''; else delete this.attributes[key]; },
    setAttribute(key, value) { this.attributes[key] = value; }, addEventListener(key, callback) { this.listeners[key] = callback; } });
  vm.runInNewContext(source, {
    document: { addEventListener: (_, callback) => callback(), querySelectorAll: () => [row],
      createElement: node, createElementNS: node },
    location: { pathname, assign: url => navigated.push(url) },
    MutationObserver: class { observe() {} },
    localStorage: { removeItem: key => removed.push(key) }, Event: class { constructor(type) { this.type = type; } },
  });
  const button = row.children[0];
  if (button && clearOnStart) button.listeners.click();
  return { row, button, removed, navigated };
}
test('clearing incident deep links removes saved filters and navigates without the event query', () => {
  const ui = surface('/incidentes');
  assert.deepEqual(ui.removed, ['routiva.incidents.filters']);
  assert.deepEqual(ui.navigated, ['/incidentes']);
  assert.equal(ui.button.attributes['aria-label'], 'Limpar todos os filtros');
  assert.equal(ui.button.children.length, 1);
});
test('period filters clear only their own persisted state and retain the current group route', () => {
  const ui = surface('/diagnostico/grupos/123');
  assert.deepEqual(ui.removed, ['routiva.diagnostics.period']);
  assert.deepEqual(ui.navigated, ['/diagnostico/grupos/123']);
});
test('AP list clears locally and AP detail omits the clear-filters action', () => {
  const list = surface('/ap');
  assert.ok(list.button);
  assert.deepEqual(list.navigated, []);
  const detail = surface('/ap/123');
  assert.equal(detail.button, undefined);
  assert.deepEqual(detail.navigated, []);
});
test('local searches and period controls reset before notifying their page', () => {
  const events = [];
  const search = { tagName: 'INPUT', value: 'router', dispatchEvent(event) { events.push([event.type, this.value]); } };
  const select = { tagName: 'SELECT', dataset: {}, value: '60', options: [{ value: '60' }, { value: '1440', defaultSelected: true }],
    dispatchEvent(event) { events.push([event.type, this.value]); } };
  const ui = surface('/clientes/radio', [search, select]);
  assert.equal(search.value, '');
  assert.equal(select.value, '1440');
  assert.deepEqual(events, [['input', ''], ['change', '1440']]);
  assert.equal(ui.row.event, 'query-filters-cleared');
  assert.deepEqual(ui.navigated, []);
});

test('any active field highlights the clear action, excluding searches inside pickers', () => {
  const search = { tagName: 'INPUT', type: 'search', value: '' };
  const pickerSearch = { ...search, value: 'router', closest: () => ({}) };
  const severity = { tagName: 'INPUT', type: 'checkbox', defaultChecked: true, checked: false };
  const host = { value: '123', selected: false, defaultSelected: false };
  const select = { tagName: 'SELECT', multiple: true, options: [host] };
  const { row, button } = surface('/incidentes', [search, pickerSearch, severity, select], undefined, false);
  const highlighted = () => Object.hasOwn(button.attributes, 'data-filters-active');
  assert.equal(highlighted(), true);
  severity.checked = true;
  row.listeners.change();
  assert.equal(highlighted(), false);
  host.selected = true;
  row.listeners.change();
  assert.equal(highlighted(), true);
  host.selected = false;
  search.value = 'router';
  row.listeners.input();
  assert.equal(highlighted(), true);
  search.value = '';
  row.listeners.input();
  assert.equal(highlighted(), false);
});

test('map visualization controls omit the clear-filters action', () => {
  const ui = surface('/mapas', [], 'false');
  assert.equal(ui.row.children.length, 0);
  assert.deepEqual(ui.navigated, []);
});

test('fiber filter tooltips wait one second and cancel when the pointer leaves', () => {
  const listeners = {};
  let pending;
  let shown;
  const icon = {
    getAttribute: () => 'ONUs online',
    removeAttribute() {},
    addEventListener: (event, callback) => { listeners[event] = callback; },
    getBoundingClientRect: () => ({ left: 100, top: 100, width: 36 }),
  };
  const actions = { hasAttribute: () => true, querySelectorAll: () => [icon], append() {} };
  const row = {
    dataset: {},
    matches: () => true,
    querySelector: () => actions,
    querySelectorAll: () => [],
    addEventListener() {},
  };
  const node = () => ({
    style: {},
    append() {},
    setAttribute() {},
    addEventListener() {},
    toggleAttribute() {},
    remove() { shown = undefined; },
    getBoundingClientRect: () => ({ width: 90, height: 24 }),
  });
  vm.runInNewContext(source, {
    document: {
      addEventListener: (event, callback) => { if (event === 'DOMContentLoaded') callback(); },
      querySelectorAll: () => [row],
      createElement: node,
      createElementNS: node,
      body: { append: tooltip => { shown = tooltip; } },
    },
    location: { pathname: '/clientes/fibra' },
    MutationObserver: class { observe() {} },
    window: { innerWidth: 400, innerHeight: 300, addEventListener() {} },
    setTimeout(callback, delay) { pending = { callback, delay }; },
    clearTimeout() { pending = undefined; },
  });
  listeners.pointerenter({ pointerType: 'mouse' });
  assert.equal(pending.delay, 1000);
  assert.equal(shown, undefined);
  listeners.pointerleave();
  assert.equal(pending, undefined);
  listeners.pointerenter({ pointerType: 'mouse' });
  pending.callback();
  assert.equal(shown.textContent, 'ONUs online');
  listeners.pointerleave();
  assert.equal(shown, undefined);
});
