const { test } = require('node:test');
const assert = require('node:assert/strict');
const { format } = require('../../main/resources/static/radio-clients.js');
const collection = { host_id:'AP 1', observed_from:1000, observed_to:12000, mac:'AA:BB:CC:DD:EE:FF',
  data:{ metrics:{ signal:{ mean:-70, count:2 } }, observedLogin:null } };
const { tableValues, compareClients, filterClients } = require('../../main/resources/static/radio-clients.js');
const client = (id, severity, signal, ap = 'ap1') => ({ id, login:id, lastSeen:{ mac:id, host_id:ap }, latest:{ ...collection, host_id:ap, data:{ ...collection.data, connectionSeverity:severity, metrics:{ signal:{ mean:signal }, 'signal-to-noise':{ mean:30 }, 'tx-ccq':{ mean:95 } } } } });
test('table separates wireless metrics and missing latency from zero packet loss', () => {
  const c = client('alice', 0, -60); c.latest.latency = { data:{ latency:null, loss:0 } };
  const v = tableValues(c); assert.equal(v.snr,30); assert.equal(v.ccq,95); assert.equal(v.latency,null); assert.equal(v.loss,0);
  assert.equal(tableValues({ id:'p', provisional_mac:'AA' }).signal,null);
});
test('client and status multi-selection filters combine', () => {
  const rows = [client('a',0,-60), client('b',1,-70), client('c',3,-90,'ap2'), client('d',2,-80)];
  assert.deepEqual(filterClients(rows, new Set(['a','b','c']), new Set(['normal','attention'])).map(c => c.id), ['a','b']);
  assert.equal(tableValues(rows[3]).status, 'attention');
  assert.equal(tableValues(client('unknown', null, null)).status,'unknown');
});
test('numeric sorting works in both directions and keeps missing values last', () => {
  const rows = [client('a',0,-60), client('b',3,-90), client('c',null,null)];
  assert.deepEqual([...rows].sort((a,b) => compareClients(a,b,'signal',1)).map(c => c.id),['b','a','c']);
  assert.deepEqual([...rows].sort((a,b) => compareClients(a,b,'signal',-1)).map(c => c.id),['a','b','c']);
});

test('connection label preserves the AP diagnosis independently from signal', () => {
  const c = client('alice', 2, -40);
  c.latest.data.connectionDiagnosis = { label:'Ruim', reason:'SNR comprometido.', at:1000 };
  assert.equal(tableValues(c).statusLabel, 'Ruim');
  assert.equal(tableValues(c).status, 'attention');
});

const { overviewFields, historyValues } = require('../../main/resources/static/radio-clients.js');
test('overview contains only the requested identity fields', () => {
  const c = client('alice', 0, -60); c.latest.data['radio-name'] = 'Radio Casa';
  c.groups = [{ id:'g1', name:'Grupo real' }];
  c.latest.data['ip-address'] = '192.0.2.10'; c.latest.data.uptime = '2d14h32m';
  const values = overviewFields(c);
  assert.deepEqual(values.map(([label]) => label), ['MAC','Login','IP (última coleta)','Tempo conectado']);
  const fields = Object.fromEntries(values);
  assert.equal(fields['IP (última coleta)'], '192.0.2.10');
  assert.equal(fields['Tempo conectado'], '2d14h32m');
  assert.equal(Object.fromEntries(overviewFields({}))['IP (última coleta)'], '-');
});
test('history presents one row of metrics and keeps total loss distinct from no test', () => {
  const c = { ...collection, latency:{ data:{ latency:null, loss:100 } } };
  const values = historyValues(c);
  assert.equal(values.length,7); assert.equal(values[1],'—'); assert.equal(values[2],'-70 dBm');
  assert.equal(values[5],'—'); assert.equal(values[6],'100 %');
  assert.equal(historyValues(collection)[6],'—');
});

test('collection details retain information omitted from the compact history', () => {
  const { collectionFields } = require('../../main/resources/static/radio-clients.js');
  const details = Object.fromEntries(collectionFields({ ...collection, data:{ ...collection.data, uptime:'2h', 'radio-name':'Casa', distance:'3' } }));
  assert.equal(details['Nome do rádio'],'Casa'); assert.equal(details['Tempo conectado'],'2h');
  assert.equal(details['Distância'],'3 km'); assert.equal(details['Amostras de Sinal'],2);
});

test('client pagination limits pages to 50 and clamps after filtering', () => {
  const { paginateClients } = require('../../main/resources/static/radio-clients.js');
  const rows = Array.from({ length:133 }, (_, id) => ({ id }));
  const first = paginateClients(rows,1); assert.equal(first.rows.length,50); assert.equal(first.start,1); assert.equal(first.end,50); assert.equal(first.previous,false); assert.equal(first.next,true);
  const last = paginateClients(rows,3); assert.equal(last.rows.length,33); assert.equal(last.start,101); assert.equal(last.end,133); assert.equal(last.next,false);
  const filtered = paginateClients(rows.slice(0,12),3); assert.equal(filtered.page,1); assert.equal(filtered.rows.length,12);
  const empty = paginateClients([],1); assert.equal(empty.start,0); assert.equal(empty.end,0); assert.equal(empty.next,false);
});

const { observationPeriod, icmpDetails } = require('../../main/resources/static/radio-clients.js');
test('observation period retains dates when the collection crosses midnight', () => {
  const first = new Date(2026, 10, 15, 23, 59).getTime(), next = new Date(2026, 10, 16, 0, 1).getTime();
  assert.match(observationPeriod({ observed_from:first, observed_to:next }), /15\/11\/2026/);
  assert.match(observationPeriod({ observed_from:first, observed_to:next }), /16\/11\/2026/);
  assert.doesNotMatch(observationPeriod({ observed_from:first - 1000, observed_to:first }), /2026/);
});
test('ICMP distinguishes no test from partial data and retains real zero values', () => {
  assert.equal(icmpDetails(collection).message,'Teste ICMP não realizado nesta coleta.');
  const partial = icmpDetails({ ...collection, latency:{ tested_at:1000, data:{ loss:0, replies:0 } } });
  assert.equal(partial.message,'');
  assert.equal(Object.fromEntries(partial.fields)['Perda de pacote'],'0 %');
  assert.equal(Object.fromEntries(partial.fields).Respostas,0);
  assert.ok(partial.unavailable.includes('Latência'));
  const loss = icmpDetails({ latency:{ data:{ loss:100, latency:null, lost:5, replies:0 } } });
  assert.equal(Object.fromEntries(loss.fields)['Perda de pacote'],'100 %');
  assert.ok(loss.unavailable.includes('Latência'));
});

test('host selection combines with client, connection and operational status by AP ID', () => {
  const a = client('a', 0, -60, 'ap1');
  const b = client('b', 0, -60, 'ap2');
  const c = { ...client('c', null, null, 'ap1'), status: 'DOWN' };
  const d = { id:'d', login:'d' };
  const rows = [a,b,c,d];
  assert.deepEqual(filterClients(rows, new Set(), new Set(), new Set(['ap1','ap2'])).map(c => c.id), ['a','b','c']);
  assert.deepEqual(filterClients(rows, new Set(['a','b']), new Set(['normal']), new Set(['ap1'])).map(c => c.id), ['a']);
  assert.deepEqual(filterClients(rows, new Set(), new Set(), new Set(['ap1']), null, new Set(), new Set(['DOWN'])), [c]);
  assert.equal(filterClients(rows, new Set(), new Set(), new Set(['ap3'])).length, 0);
  assert.equal(filterClients(rows, new Set(), new Set(), new Set()).length, 4);
});

test('operational status is distinct from wireless diagnosis and can be filtered', () => {
  const a = { ...client('a', 3, -90), status: 'UP' };
  const b = { ...client('b', 0, -60), status: 'DOWN' };
  assert.equal(tableValues(a).operational, 'UP');
  assert.equal(tableValues(a).status, 'critical');
  assert.deepEqual(filterClients([a,b], new Set(), new Set(), new Set(), null, new Set(), new Set(['DOWN'])), [b]);
});

const fs = require('node:fs');
const vm = require('node:vm');

async function radioPageFixture({ admin, erp }) {
  class Element {
    constructor(tag = '') {
      this.tag = tag;
      this.children = [];
      this.handlers = {};
      this.dataset = {};
      this.attributes = {};
      this.textContent = '';
    }
    showModal() { this.open = true; }
    get selectedOptions() { return this.children.filter(option => option.selected); }
    append(...items) { this.children.push(...items); }
    replaceChildren(...items) { this.children = items; }
    setAttribute(key, value) { this.attributes[key] = value; }
    addEventListener(event, fn) { this.handlers[event] = fn; }
    dispatchEvent(event) { this.handlers[event.type]?.(event); }
    querySelectorAll(selector) {
      if (selector === 'button') return this.children.filter(child => child.tag === 'button');
      if (selector === 'input[type="checkbox"]') return this.children.flatMap(row =>
        row.children.flatMap(cell => cell.children.filter(child => child.type === 'checkbox')));
      return [];
    }
  }
  const elements = new Map();
  const node = id => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  };
  const optional = new Set([
    ...(!admin ? ['radio-select-all', 'radio-delete', 'radio-client-delete'] : []),
    ...(!erp ? ['radio-mac-column', 'radio-login-value', 'radio-login-filter', 'radio-client-add-login'] : []),
  ]);
  function group(id, values) {
    const selection = node(id + '-value');
    selection.value = 'all';
    const buttons = values.map(value => Object.assign(new Element('button'), { value }));
    node(id + '-filter').append(...buttons);
    return { selection, buttons };
  }
  const status = group('radio-operational', ['UP', 'DOWN']);
  const login = erp ? group('radio-login', ['linked', 'unlinked']) : null;
  const rows = [
    { ...client('alice', 0, -62), status: 'UP' },
    { ...client('bob', 3, -85, 'ap2'), status: 'DOWN' },
    { ...client('carol', null, null), status: null },
  ];
  const history = [{ ...collection, status: 'UP', data: { ...collection.data, signalSeverity: 2, connectionSeverity: 2 } }];
  const historyRequests = [];
  let sortHistory;
  const pickerChanges = new Map();
  const context = {
    URLSearchParams,
    document: {
      getElementById: id => optional.has(id) ? null : node(id),
      querySelector: () => null,
      querySelectorAll: () => [],
      createElement: tag => new Element(tag),
    },
    Event: class { constructor(type) { this.type = type; } },
    fetch: async url => {
      const isHistory = url.includes('/history?');
      if (isHistory) historyRequests.push(url);
      return { ok: true, json: async () => isHistory ? history : rows };
    },
    TablePagination: { render() {} },
    TableSort: { bind(id, callback) { sortHistory = callback; } },
    TableState: { loading() {}, done() {}, error(id, message) { throw new Error(message); } },
    setupMultiPicker: (kind, select, label, change) => { pickerChanges.set(kind, change); return { dispose() {} }; },
    HostMenu: { attach() {} },
  };
  context.window = context;
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/radio-clients.js', 'utf8'), context);
  await new Promise(resolve => setImmediate(resolve));
  return { body: node('radio-rows'), status, login, rows, node, historyRequests, sortHistory, pickerChanges };
}

for (const options of [{ admin: false, erp: false }, { admin: true, erp: true }]) {
  test('compact radio table and online/offline icon filtering (admin=' + options.admin + ', ERP=' + options.erp + ')', async () => {
    const { body, status, node, pickerChanges } = await radioPageFixture(options);
    assert.equal(body.children.length, 3);
    const apIndex = 1 + Number(options.admin) + Number(options.erp);
    assert.equal(body.children[0].children.length, 8 + Number(options.admin) + Number(options.erp));
    assert.equal(body.children[0].children[apIndex].children[0].textContent, 'ap1');
    assert.equal(body.children[0].children[apIndex + 1].textContent, 'UP');
    assert.equal(body.children[0].children[apIndex + 2].textContent, '-62 dBm');
    assert.equal(body.children[0].children[apIndex + 2].children.length, 0);
    assert.equal(body.children[0].children[apIndex + 2].dataset.connection, 'normal');

    const hosts = node('incident-radio-host').children;
    assert.deepEqual(hosts.map(option => option.value), ['ap1', 'ap2']);
    hosts[1].selected = true;
    pickerChanges.get('radio-host')();
    assert.equal(body.children.length, 1);
    assert.equal(body.children[0].children[apIndex].children[0].textContent, 'ap2');
    hosts[1].selected = false;
    pickerChanges.get('radio-host')();
    assert.equal(body.children.length, 3);

    status.buttons[1].handlers.click();
    assert.equal(body.children.length, 1);
    assert.equal(body.children[0].children[apIndex + 1].textContent, 'DOWN');
    assert.equal(status.buttons[1].attributes['aria-pressed'], 'true');

    status.buttons[0].handlers.click();
    assert.equal(body.children.length, 1);
    assert.equal(body.children[0].children[apIndex + 1].textContent, 'UP');
    assert.equal(status.buttons[1].attributes['aria-pressed'], 'false');

    status.buttons[0].handlers.click();
    assert.equal(body.children.length, 3);
    assert.equal(status.buttons[0].attributes['aria-pressed'], 'false');

    status.buttons[1].handlers.click();
    // Shared "Limpar filtros" resets the hidden select and dispatches change.
    status.selection.value = 'all';
    status.selection.dispatchEvent({ type: 'change' });
    assert.equal(body.children.length, 3);
    assert.equal(status.buttons[1].attributes['aria-pressed'], 'false');
    assert.ok(node('incident-radio-status').children.length > 0);
  });
}

test('offline history has a recorded DOWN status and no wireless or ICMP indicators', () => {
  const offline = { observed_from:100, observed_to:100, status:'DOWN', host_id:'ap1', data:{ apName:'AP' } };
  assert.deepEqual(historyValues(offline).slice(1), ['DOWN', '—', '—', '—', '—', '—']);
  const details = Object.fromEntries(require('../../main/resources/static/radio-clients.js').collectionFields(offline));
  assert.equal(details.Status, 'DOWN');
  assert.equal(details.AP, 'AP');
  for (const key of ['Sinal', 'SNR', 'TX CCQ', 'Latência', 'Perda de pacote', 'Total de leituras']) assert.equal(details[key], '-');
  assert.equal(tableValues({ status:'DOWN', latest:offline }).signal, null);
});

test('client modal history renders seven cells without AP or signal bars and sorts the changed columns', async () => {
  const { body, node, historyRequests, sortHistory } = await radioPageFixture({ admin:false, erp:false });
  body.children[0].children[0].children[0].onclick({ preventDefault() {} });
  await new Promise(resolve => setImmediate(resolve));
  const row = node('radio-history-items').children[0];
  assert.equal(row.children.length, 7);
  assert.equal(row.children[1].textContent, 'UP');
  assert.equal(row.children[1].dataset.operational, 'UP');
  assert.equal(row.children[2].textContent, '-70 dBm');
  assert.equal(row.children[2].children.length, 0);
  assert.equal(row.children[3].textContent, 'Ruim');
  assert.equal(row.children[3].dataset.severity, 2);
  for (const [column, key] of ['observed', 'operational', 'signal', 'status', 'ccq', 'latency', 'loss'].entries()) {
    sortHistory({ column, direction:'ascending' });
    await new Promise(resolve => setImmediate(resolve));
    assert.match(historyRequests.at(-1), new RegExp('sort=' + key + '&direction=ascending$'));
  }
});
