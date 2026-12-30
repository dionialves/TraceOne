const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/cleanup-service.js'), 'utf8');
const settle = () => new Promise(resolve => setImmediate(resolve));

test('cleanup polls committed counts and never overwrites unsaved settings', async () => {
  class Element {
    constructor() { this.children = []; this.dataset = {}; }
    append(child) { this.children.push(child); }
    replaceChildren(...children) { this.children = children; }
  }
  const elements = new Map();
  const $ = id => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  };
  const item = { startedAt: 1000, finishedAt: 7201000, status: 'COMPLETED',
    triggerType: 'MANUAL', rawDeleted: 5, receiptDeleted: 4, aggregateDeleted: 3,
    minuteDeleted: 2, rollupDeleted: 1, retries: 1, batches: 6, scanId: 100, boundaryId: 200 };
  let poll, pageChange, enabled = true, running = false, fail = false;
  const requests = [];
  vm.runInNewContext(source, {
    document: { getElementById: $, createElement: () => new Element() },
    TableState: { loading() {}, done() {}, error() {} },
    TablePagination: { render(id, p, s, t, change) { pageChange = change; } },
    setTimeout(fn) { poll = fn; return 1; }, clearTimeout() {},
    fetch: async url => {
      requests.push(url);
      const page = Number(url.split('=')[1]);
      return { ok: !fail, json: async () => ({ enabled, running, latest: item,
        history: [item], page, size: 10, total: 20 }) };
    },
  });
  await settle();
  assert.equal($('cleanup-current-total').textContent, '15');
  assert.equal($('cleanup-current-duration').textContent, '2 h 0 s');
  assert.equal($('cleanup-history-rows').children[0].children[7].textContent, '2');
  assert.equal($('cleanup-run-button').disabled, false);
  $('cleanup-enabled').checked = false;
  running = true;
  poll();
  await settle();
  assert.equal($('cleanup-enabled').checked, false);
  assert.equal($('cleanup-run-button').disabled, true);
  pageChange(2);
  await settle();
  assert.match(requests.at(-1), /page=2$/);
  assert.equal($('cleanup-state').textContent, 'Em execução');
  fail = true;
  poll();
  await settle();
  assert.equal($('cleanup-state').textContent, 'Consulta indisponível');
  assert.equal($('cleanup-run-button').disabled, true);
});
