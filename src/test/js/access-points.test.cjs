const { install: installPagination } = require('./support/table-pagination.cjs');
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const flush = () => new Promise(resolve => setImmediate(resolve));
async function surface(initialRows = [], cookie = '') {
  class Element {
    constructor() { this.children = []; this.value = ''; this.handlers = {}; this.disabled = false; }
    addEventListener(type, handler) { this.handlers[type] = handler; }
    setAttribute(name, value) { this[name] = value; }
    prepend(...children) { this.children.unshift(...children); }
    get parentElement() { return this.parent ||= new Element(); }
    get lastElementChild() { return this.last ||= new Element(); }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
    get selectedOptions() { return this.children.filter(child => child.selected); }
    showModal() { this.open = true; }
    close() { this.open = false; }
  }
  const elements = new Proxy({}, { get: (object, key) => object[key] ||= new Element() });
  const requests = [];
  const context = {
    window: { setupMultiPicker(kind, select, label, onChange) { select.addEventListener('change', onChange); return () => {}; } },
    location: { protocol: 'https:' },
    document: { cookie, querySelectorAll: () => [], addEventListener() {}, getElementById: id => elements[id], createElement: () => new Element(), createDocumentFragment: () => new Element() },
    fetch: async (url, options) => {
      requests.push({ url, options });
      return { ok: true, json: async () => initialRows };
    }
  };
  installPagination(context, elements, {'ap-pagination': ['APs', 'ap-previous', 'ap-page-count', 'ap-next']});
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/access-points.js', 'utf8'), context);
  await flush();
  return { elements, requests, cookie: () => context.document.cookie, click: async id => { await elements['ap-' + id].handlers.click(); await flush(); } };
}
test('host selection, numeric sorting and pagination compose without new requests', async () => {
  const rows = Array.from({ length: 55 }, (_, index) => ({ hostId: String(index), name: `AP ${index + 1}`, ip: `192.0.2.${index + 1}`, available: true, groups: [{ id: index < 52 ? 'a' : 'b', name: index < 52 ? 'Grupo A' : 'Grupo B' }] }));
  const ui = await surface(rows), e = ui.elements;
  assert.equal(e['ap-page-count'].textContent, 'Exibindo 1–50 de 55 APs');
  assert.equal(e['ap-rows'].children[0].children.length, 50);
  const firstLink = e['ap-rows'].children[0].children[0].children[0].children[0];
  assert.equal(firstLink.href, '/ap/0');
  assert.equal(firstLink.handlers.click, undefined);
  await ui.click('next');
  assert.equal(e['ap-page-count'].textContent, 'Exibindo 51–55 de 55 APs');
  for (const option of e['incident-host'].children.slice(0, 52)) option.selected = true;
  e['incident-host'].handlers.change();
  assert.equal(e['ap-page-count'].textContent, 'Exibindo 1–50 de 52 APs');
  await ui.click('sort-ip'); await ui.click('sort-ip');
  const firstRow = () => e['ap-rows'].children[0].children[0];
  assert.equal(firstRow().children[1].textContent, '192.0.2.52');
  await ui.click('next');
  assert.equal(firstRow().children[1].textContent, '192.0.2.2');
  for (const option of e['incident-host'].children) option.selected = option.value === '21';
  e['incident-host'].handlers.change();
  assert.equal(e['ap-page-count'].textContent, 'Exibindo 1–1 de 1 APs');
  assert.equal(e['ap-next'].disabled, true);
  assert.equal(ui.requests.length, 1);
});


test('host groups filter APs before combining host selection and reset pagination', async () => {
  const rows = Array.from({ length:55 }, (_, i) => ({
    hostId:String(i), name:`AP ${i}`, ip:`192.0.2.${i}`, available:true,
    groups:i === 54 ? [] : [{ id:i < 52 ? 'a' : 'b', name:i < 52 ? 'Água' : 'Centro' }],
  }));
  const ui = await surface(rows), e = ui.elements;
  assert.equal(e['incident-group'].children.length, 2);
  await ui.click('next');
  e['incident-group'].children.find(option => option.value === 'b').selected = true;
  e['incident-group'].handlers.change();
  assert.equal(e['ap-page-count'].textContent, 'Exibindo 1–2 de 2 APs');
  assert.equal(e['ap-rows'].children[0].children.length, 2);
  e['incident-host'].children.find(option => option.value === '52').selected = true;
  e['incident-host'].handlers.change();
  assert.equal(e['ap-rows'].children[0].children.length, 1);
  e['incident-host'].children.find(option => option.value === '0').selected = true;
  e['incident-host'].handlers.change();
  assert.equal(e['ap-rows'].children[0].children.length, 1);
  e['incident-group'].children.forEach(option => { option.selected = false; });
  e['incident-group'].handlers.change();
  assert.equal(e['ap-rows'].children[0].children.length, 2);
  assert.equal(ui.requests.length, 1);
});

test('restores both AP filters from the cookie and expires it when cleared', async () => {
  const rows = [
    { hostId: '42', name: 'AP A', groups: [{ id: 'a', name: 'Grupo A' }] },
    { hostId: '43', name: 'AP B', groups: [{ id: 'b', name: 'Grupo B' }] },
  ];
  const value = encodeURIComponent(JSON.stringify({ groups: ['a'], hosts: ['42'] }));
  const ui = await surface(rows, 'routiva.ap.filters=' + value);
  const group = ui.elements['incident-group'];
  const host = ui.elements['incident-host'];
  assert.equal(group.selectedOptions[0].value, 'a');
  assert.equal(host.selectedOptions[0].value, '42');
  host.handlers.change();
  assert.match(ui.cookie(), /Path=\/ap; Max-Age=2592000; SameSite=Lax; Secure/);
  group.selectedOptions[0].selected = false;
  host.selectedOptions[0].selected = false;
  ui.elements['ap-filters'].handlers['query-filters-cleared']();
  assert.match(ui.cookie(), /^routiva.ap.filters=; Path=\/ap; Max-Age=0/);
  assert.equal(ui.elements['ap-page-count'].textContent, 'Exibindo 1–2 de 2 APs');
});
