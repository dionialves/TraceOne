const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/services.js'), 'utf8');
const settle = () => new Promise(resolve => setImmediate(resolve));

test('service detail page loads and saves disabled configuration without polling over edits', async () => {
  class Element {
    constructor() {
      this.listeners = {};
      this.classList = { add() {}, remove() {} };
      this.children = [];
    }
    addEventListener(name, fn) { this.listeners[name] = fn; }
    append(node) { this.children.push(node); }
    replaceChildren(...nodes) { this.children = nodes; }
    setAttribute() {}
    removeAttribute() {}
  }
  const elements = new Map();
  const $ = id => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  };
  const config = { revision: 1, enabled: true, intervalMs: 120000, batchSize: 10000, initialDelayMs: 1000 };
  const requests = [];
  let poll;
  vm.runInNewContext(source, {
    document: { getElementById: $, createElement: () => new Element(), querySelector: () => null },
    window: { notify() {} },
    TableState: { loading() {}, done() {}, error() {} },
    TablePagination: { render() {} },
    AbortController,
    setTimeout(fn) { poll = fn; return 1; }, clearTimeout() {},
    fetch: async (url, options) => {
      requests.push({ url, options });
      if (options.method === 'POST') {
        Object.assign(config, JSON.parse(options.body), { revision: 2 });
        return { ok: true, json: async () => ({ ...config }) };
      }
      return { ok: true, json: async () => ({
        configuration: { ...config }, latest: null, history: [], page: 1, size: 10, total: 0,
      }) };
    },
  });
  await settle();
  assert.equal($('service-state').textContent, 'Ativo');
  assert.equal($('aggregation-enabled').checked, true);
  assert.equal($('aggregation-interval').value, 2);
  assert.equal($('aggregation-delay').value, 0.01666667);
  assert.match(requests[0].url, /\/agregacao\/api/);
  $('aggregation-enabled').checked = false;
  $('aggregation-interval').value = '0.5';
  poll();
  await settle();
  assert.equal($('aggregation-enabled').checked, false);
  assert.equal($('aggregation-interval').value, '0.5');
  await $('aggregation-service-form').listeners.submit({ preventDefault() {} });
  await settle();
  const save = requests.find(request => request.options.method === 'POST');
  assert.deepEqual(JSON.parse(save.options.body), {
    revision: 1, enabled: false, intervalMs: 30000, batchSize: 10000, initialDelayMs: 1000,
  });
  assert.equal($('service-state').textContent, 'Desativado');
  $('aggregation-interval').value = '1.5';
  $('service-cancel').listeners.click();
  await settle();
  assert.equal($('aggregation-interval').value, 0.5);
  $('aggregation-delay').value = '1.25';
  await $('aggregation-service-form').listeners.submit({ preventDefault() {} });
  await settle();
  const delaySave = requests.filter(request => request.options.method === 'POST').at(-1);
  assert.equal(JSON.parse(delaySave.options.body).initialDelayMs, 75000);
  assert.equal($('aggregation-delay').value, 1.25);
});


test('service list updates status without requiring the configuration form', async () => {
  const elements = new Map(['service-rows', 'service-state', 'service-last'].map(id => [id, {}]));
  vm.runInNewContext(source, {
    document: { getElementById: id => elements.get(id) || null },
    AbortController,
    setTimeout() { return 1; }, clearTimeout() {},
    fetch: async () => ({ ok: true, json: async () => ({
      configuration: { enabled: true }, latest: null, history: [],
    }) }),
  });
  await settle();
  assert.equal(elements.get('service-state').textContent, 'Ativo');
  assert.equal(elements.get('service-last').textContent, '—');
});

test('execution modal shows selected cycle details and stages, follows polling and closes cleanly', async () => {
  class Element {
    constructor() {
      this.listeners = {};
      this.children = [];
      this.classList = { add() {}, remove() {} };
    }
    addEventListener(name, handler) { this.listeners[name] = handler; }
    append(node) { this.children.push(node); }
    replaceChildren(...nodes) { this.children = nodes; }
    setAttribute() {}
    showModal() { this.open = true; }
    close() { this.open = false; this.listeners.close?.(); }
    focus() { this.focused = true; }
  }
  const elements = new Map();
  const $ = id => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  };
  const requests = [];
  const messages = new Map();
  const latest = { id: 3, startedAt: 1000, status: 'RUNNING', phase: 'HISTORY', resolutionMinutes: 1, rawPings: 10 };
  const older = { id: 2, startedAt: 500, finishedAt: 600, status: 'COMPLETED', rawPings: 42 };
  const raw = { sourceMinutes: 0, destinationMinutes: 1, startedAt: 1000, finishedAt: 1010,
    status: 'NO_DATA', sourceRows: 0, destinationRows: 0, batches: 1 };
  const active = { sourceMinutes: 1, destinationMinutes: 2, startedAt: 1010,
    status: 'RUNNING', sourceRows: 10, destinationRows: 5, batches: 1 };
  const last = { sourceMinutes: 2, destinationMinutes: 5, status: 'WAITING',
    sourceRows: 0, destinationRows: 0, batches: 0 };
  let poll;
  vm.runInNewContext(source, {
    document: { getElementById: $, createElement: () => new Element() },
    AbortController,
    TableState: { loading() {}, done(id, message) { messages.set(id, message); }, error() {} },
    TablePagination: { render() {} },
    setTimeout(fn) { poll = fn; return 1; }, clearTimeout() {},
    fetch: async url => {
      requests.push(url);
      const selected = url.includes('executionId=2');
      return { ok: true, json: async () => ({
        configuration: { enabled: true, revision: 1 },
        latest, history: [latest, older], page: 1, size: 10, total: 2,
        stageExecution: selected ? older : latest, stages: selected ? [] : [raw, active, last, { sourceMinutes: 5, destinationMinutes: 10, status: 'WAITING' }, { sourceMinutes: 2880, destinationMinutes: null, status: 'WAITING' }],
        currentStage: active,
      }) };
    },
  });
  await settle();
  const rows = () => $('service-stage-rows').children.map(row => row.children.map(cell => cell.textContent));
  const modal = $('aggregation-execution-dialog');
  const historyLink = index => $('service-history-rows').children[index].children[0].children[0];
  assert.equal(modal.open, undefined);
  assert.doesNotMatch(requests.at(-1), /executionId=/);
  historyLink(0).listeners.click();
  await settle();
  assert.equal(modal.open, true);
  assert.match(requests.at(-1), /executionId=3/);
  assert.equal(rows()[0].length, 6);
  assert.equal(rows()[0][0], '→ 1 min');
  assert.equal(rows()[0][1], 'Sem processamento');
  assert.equal(rows()[1][0], '→ 2 min');
  assert.equal(rows()[1][3], '10');
  assert.equal(rows()[1][4], '5');
  assert.equal(rows().length, 3);
  assert.equal(rows()[2][0], '→ 5 min');
  assert.equal(rows()[2][3], '—');
  assert.equal($('cycle-phase').textContent, '1 min → 2 min');
  assert.equal($('cycle-pings').textContent, '10');
  $('service-execution-dismiss').listeners.click();
  await settle();
  assert.equal(modal.open, false);
  assert.doesNotMatch(requests.at(-1), /executionId=/);
  historyLink(1).listeners.click();
  await settle();
  assert.equal(modal.open, true);
  assert.match(requests.at(-1), /executionId=2/);
  assert.equal(rows().length, 0);
  assert.match(messages.get('service-stage-rows'), /antes das estatísticas/);
  assert.equal($('cycle-phase').textContent, 'Finalizado');
  assert.equal($('cycle-pings').textContent, '42');
  poll();
  await settle();
  assert.match(requests.at(-1), /executionId=2/);
  assert.equal($('cycle-pings').textContent, '42');
  $('service-execution-close').listeners.click();
  await settle();
  assert.equal(modal.open, false);
  assert.doesNotMatch(requests.at(-1), /executionId=/);
});

test('history durations switch units at one minute and one hour without changing stored values', () => {
  const exposed = {};
  const extract = source.slice(source.indexOf('  const number ='), source.indexOf('  let page ='));
  vm.runInNewContext(extract + 'this.format = tableDuration;', exposed);
  const format = elapsed => exposed.format({ startedAt: 100, finishedAt: 100 + elapsed });
  assert.equal(format(135), '135 ms');
  assert.equal(format(1200), '1,2 s');
  assert.equal(format(60000), '1 min');
  assert.equal(format(2204500), '36 min 44,5 s');
  assert.equal(format(3600000), '1 h');
  assert.equal(format(5814300), '1 h 36 min 54,3 s');
});
