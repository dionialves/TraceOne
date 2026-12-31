const { install: installPagination } = require('./support/table-pagination.cjs');
const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const source = fs.readFileSync(require('node:path').join(__dirname, '../../main/resources/static/availability.js'), 'utf8');
function surface(search = '', groupTable = false) {
  class Element {
    constructor(text = '', value = '') { this.textContent = text; this.value = value; this.children = []; this.listeners = {}; this.dataset = {}; this.style = {}; this.classList={add(){},toggle(){},contains(){return false;}}; }
    get options() { return this._options || this.children; }
    get selectedOptions() { return this.options.filter(option => option.selected); }
    set options(value) { this._options = value; }
    append(...items) { this.children.push(...items); }
    focus() {}
    add(item) { this.options.push(item); }
    dispatchEvent(event) { this.emit(event.type); }
    replaceChildren(...items) { this.children = items; }
    setAttribute(key, value) { this[key] = value; }
    getBoundingClientRect() { return {width:600,left:0}; }
    addEventListener(name, fn) { this.listeners[name] = fn; }
    emit(name) { this.listeners[name]?.({preventDefault() {}}); }
  }
  const elements = new Proxy({}, {get(target, key) { return target[key] ||= new Element(); }});
  elements['.availability-page'].dataset.groupTable = String(groupTable);
  Object.assign(elements['.availability-page'].dataset, {days: '731', fresh: '180000', refresh: '10000'});
  elements.period.value = '2880';
  elements.period.options = ['5','15','30','60','180','360','720','1440','2880','10080','43200','129600','259200','525600','1051200'].map(value=>({value}));
  const requests = [], timers = new Map(); let serial = 0;
  const sortButtons = ['name', 'technical', 'operational', 'loss', 'latency'].map(sort => Object.assign(new Element(), {dataset: {sort}, parentElement: new Element()}));
  const location = {search, pathname:'/disponibilidade', href: 'http://localhost/disponibilidade' + search};
  const context = {document: {createTextNode:text=>text,body:new Element(),addEventListener(){},createDocumentFragment:()=>new Element(),getElementById: id => elements[id], querySelector: id => elements[id], querySelectorAll: selector => selector === '[data-sort]' ? sortButtons : [], createElement: tagName => Object.assign(new Element(), {tagName}), createElementNS: () => new Element()}, location, history: {replaceState(a,b,url) { location.href = String(url); }}, URL, URLSearchParams, AbortController, Date, Event, Option: class extends Element { constructor(text, value, defaultSelected, selected) { super(text, value); this.selected = !!selected; } }, AppIcon:()=>new Element(),
    setTimeout(fn, ms) { timers.set(++serial, {fn, ms}); return serial; }, clearTimeout(id) { timers.delete(id); },
    fetch(url, options) { return new Promise((resolve, reject) => {requests.push({url, resolve, reject, options});}); }
  };
  installPagination(context, elements, {'availability-pagination': ['hosts', 'previous', 'page-status', 'next']});
  context.window = context;
  let pickerChange;
  context.setupMultiPicker = (kind, select, label, onChange) => {
    pickerChange = onChange;
    return {dispose() {}};
  };
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/chart-tooltip.js', 'utf8'), context);
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/availability-chart.js', 'utf8'), context);
  let chart;
  context.AvailabilityChart.Chart = class { constructor() { chart = this; } update() {} clear() {} };
  vm.runInNewContext(fs.readFileSync(require('node:path').join(__dirname,'../../main/resources/static/availability-view.js'),'utf8'),context);
  vm.runInNewContext(require('node:fs').readFileSync('src/main/resources/static/host-menu.js', 'utf8'), context);
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/performance-chart.js', 'utf8'), context);
  vm.runInNewContext(source,context);
  return {elements, requests, timers, location, chart, sortButtons, changeGroupSelection: () => pickerChange(), respond(i, body, status = 200) {requests[i].resolve({ok: status === 200, status, json: async () => body});}};
}
const flush = () => new Promise(resolve => setImmediate(resolve));
function data(technical = 99) {
  const now = Date.now(), metrics = {technical, operational: 95, loss: 1, latency: 15};
  return {page:{number:1,pages:2,total:21,selectedTotal:21,size:20},collectionStatus:'RECEBENDO',groups: [{id: 'g1', name: 'Grupo 1'}], view: {hosts: Array.from({length: 20}, (_, i) => ({id: String(i), name: 'Host ' + i, metrics})), report: {from: now - 300000, to: now, evaluatedAt: now, retainedFrom: now - 172800000, lastSampleAt: now - 1, total: metrics, series: [{from: now - 300000, to: now, metrics}], load: {phase: 'COMPLETE'}}}};
}
test('defaults to 48 hours and all hosts; renders cards and paginates without changing totals', async () => {
  const ui = surface(); assert.match(ui.requests[0].url, /minutes=2880&groupId=&page=1/);
  ui.respond(0, data()); await flush();
  assert.equal(ui.elements.technical.textContent, '99,00%');
  const svg = ui.elements['latency-chart'].children[0];
  assert.ok(svg.children.some(node => node.stroke === '#06b6d4' && node.d));
  assert.ok(svg.children.some(node => node.stroke === '#f59e0b' && node.d));
  assert.equal(ui.elements['availability-hosts'].children[0].children.length, 20);
  ui.elements.next.emit('click'); assert.match(ui.requests[1].url,/page=2/); const next=data();next.page.number=2;next.view.hosts=next.view.hosts.slice(0,1);ui.respond(1,next);await flush();assert.equal(ui.elements['availability-hosts'].children[0].children.length,1);
  assert.equal(ui.elements.technical.textContent, '99,00%');
  assert.ok([...ui.timers.values()].some(t => t.ms === 10000));
});
test('filter changes abort old requests and discard stale responses', async () => {
  const ui = surface('?groupId=g1');
  ui.elements.period.value = '5';
  ui.elements.period.emit('change');
  assert.equal(ui.requests[0].options.signal.aborted, true);
  assert.match(ui.requests[1].url, /minutes=5&groupId=g1/);
  ui.respond(1, data(80)); await flush(); ui.respond(0, data(100)); await flush();
  assert.equal(ui.elements.technical.textContent, '80,00%'); assert.match(ui.location.href, /groupId=g1/);
});
test('failed refresh preserves data and schedules recovery; loading does not invent zero', async () => {
  const ui = surface(); ui.respond(0, {groups: [], view: null}); await flush();
  assert.equal(ui.elements['availability-status'].textContent, '');
  assert.equal(ui.elements['collection-state'].textContent, 'Carregando indicadores');
  [...ui.timers.values()].find(t => t.ms === 10000).fn(); ui.respond(1, data()); await flush();
  [...ui.timers.values()].find(t => t.ms === 10000).fn(); ui.respond(2, {}, 500); await flush();
  assert.equal(ui.elements.technical.textContent, '99,00%');
  assert.match(ui.elements['availability-status'].textContent, /últimos dados/);
});
test('search is debounced on the server and preserves filter context', async () => {
  const ui=surface('?minutes=60&groupId=g1');ui.respond(0,data());await flush();
  ui.elements['host-search'].value='roteador';ui.elements['host-search'].emit('input');
  ui.elements['host-search'].value='10.0.0.1';ui.elements['host-search'].emit('input');
  assert.equal(ui.requests.length,1);
  [...ui.timers.values()].find(t=>t.ms===300).fn();
  assert.match(ui.requests[1].url,/minutes=60&groupId=g1&page=1/);
  assert.match(ui.requests[1].url,/q=10.0.0.1/);
});
test('availability times use report period and complementary rounded seconds', async () => {
  const ui = surface(), report = data(99.49);
  report.view.report.from = report.view.report.to - 48 * 3600000;
  report.view.report.total.operational = 97.70;
  report.view.report.series[0].from = report.view.report.from;
  ui.respond(0, report); await flush();
  assert.equal(ui.elements['operational-available'].textContent, '46 h 53 min 46 s');
  assert.equal(ui.elements['operational-unavailable'].textContent, '1 h 6 min 14 s');
  assert.equal(ui.elements['technical-available'].textContent, '47 h 45 min 19 s');
  assert.equal(ui.elements['technical-unavailable'].textContent, '14 min 41 s');
  ui.elements.period.value = '5'; ui.elements.period.emit('change');
  assert.equal(ui.elements['technical-available'].textContent, '—');
  ui.respond(1, data(100)); await flush();
  assert.equal(ui.elements['technical-available'].textContent, '5 min');
  assert.equal(ui.elements['technical-unavailable'].textContent, '0 s');
});
test('missing measurements do not become downtime and zero availability remains valid', async () => {
  const ui = surface(), report = data(null);
  report.view.report.total.operational = null;
  ui.respond(0, report); await flush();
  assert.equal(ui.elements['technical-available'].textContent, 'Sem dados');
  assert.equal(ui.elements['technical-unavailable'].textContent, 'Sem dados');
  assert.equal(ui.elements['operational-available'].textContent, 'Sem dados');
  [...ui.timers.values()].find(t => t.ms === 10000).fn();
  const zero = data(0); zero.view.report.total.operational = 0;
  ui.respond(1, zero); await flush();
  assert.equal(ui.elements['operational-available'].textContent, '0 s');
  assert.equal(ui.elements['operational-unavailable'].textContent, '5 min');
});
test('48-hour selection ignores 47 hours without measurements', async () => {
  const ui = surface(), payload = data(50), r = payload.view.report;
  r.from = r.to - 48 * 3600000;
  r.series = [
    {from:r.from, to:r.to - 3600000, metrics:{technical:null}},
    {from:r.to - 3600000, to:r.to, metrics:r.total}
  ];
  ui.respond(0, payload); await flush();
  assert.equal(ui.elements['technical-available'].textContent, '30 min');
  assert.equal(ui.elements['technical-unavailable'].textContent, '30 min');
});
test('one-hour selection clips older data without discounting covered time', async () => {
  const ui = surface('?minutes=60'), payload = data(75), r = payload.view.report;
  r.from = r.to - 3600000;
  r.series = [{from:r.to - 8 * 3600000, to:r.to, metrics:r.total}];
  ui.respond(0, payload); await flush();
  assert.equal(ui.elements['technical-available'].textContent, '45 min');
  assert.equal(ui.elements['technical-unavailable'].textContent, '15 min');
});
test('internal gaps and collection errors are excluded; lost pings count as covered time', async () => {
  const ui = surface(), payload = data(0), r = payload.view.report;
  r.series = [
    {from:r.from, to:r.to - 120000, metrics:{technical:null, errors:10}},
    {from:r.to - 120000, to:r.to - 60000, metrics:{technical:null}},
    {from:r.to - 60000, to:r.to, metrics:r.total}
  ];
  ui.respond(0, payload); await flush();
  assert.equal(ui.elements['technical-available'].textContent, '0 s');
  assert.equal(ui.elements['technical-unavailable'].textContent, '1 min');
});

test('minute aggregation preserves pending backlog status', async () => {
  const ui=surface(), payload=data();
  payload.view.report.load.phase='CATCHING_UP';
  payload.view.report.to=Math.floor(Date.now()/60000)*60000;
  ui.respond(0,payload);await flush();
  assert.equal(ui.elements['collection-state'].textContent,'Processando histórico pendente');
  assert.equal(ui.elements['availability-status'].textContent, '');
});

test('normal minute aggregation interval is not treated as an outdated ten-second publication', async () => {
  const ui=surface(), payload=data();
  payload.view.report.evaluatedAt=Date.now()-90000;
  ui.respond(0,payload);await flush();
  assert.equal(ui.elements['collection-state'].textContent,'Coleta recebendo medições');
});

test('network rejection preserves previous measurements and schedules another attempt', async () => {
  const ui = surface();
  ui.respond(0, data(87));
  await flush();
  [...ui.timers.values()].find(timer => timer.ms === 10000).fn();
  ui.requests[1].reject(new TypeError('Network unavailable'));
  await flush();
  assert.equal(ui.elements.technical.textContent, '87,00%');
  assert.match(ui.elements['availability-status'].textContent, /últimos dados/);
  assert.ok([...ui.timers.values()].some(timer => timer.ms === 10000));
});

test('a late failed request cannot overwrite the successful current filter', async () => {
  const ui = surface();
  ui.elements.period.value = '5';
  ui.elements.period.emit('change');
  ui.respond(1, data(75));
  await flush();
  const status = ui.elements['availability-status'].textContent;
  ui.requests[0].reject(new TypeError('Old request failed'));
  await flush();
  assert.equal(ui.elements.technical.textContent, '75,00%');
  assert.equal(ui.elements['availability-status'].textContent, status);
});

 test('annual links use server grouping and measured coverage instead of a whole month', async () => {
  const ui = surface('?minutes=525600'), payload = data(50), r = payload.view.report;
  assert.match(ui.requests[0].url, /minutes=525600/);
  r.grouping='Mensal'; r.observedMillis=120000;
  r.from=r.to-365*86400000;
  r.series=[{from:r.from,to:r.to,metrics:r.total}];
  ui.respond(0,payload); await flush();
  assert.equal(ui.elements['technical-available'].textContent,'1 min');
  assert.equal(ui.elements['technical-unavailable'].textContent,'1 min');
 });

test('chart selection shows Personalizado and recent presets remain available', async () => {
  const ui = surface();
  const report = data();
  ui.respond(0, report);
  await flush();
  ui.chart.brush.commit(Date.parse('2025-11-04T21:00:00Z'), Date.parse('2025-11-05T01:00:00Z'));
  assert.equal(ui.elements.period.value, 'custom');
  const custom = ui.elements.period.options.find(option => option.value === 'custom');
  assert.equal(custom.textContent, 'Personalizado');
  assert.equal(ui.elements['period-from'].value, '2025-11-04T18:00');
  assert.equal(ui.elements['period-to'].value, '2025-11-04T22:00');
  assert.equal(ui.elements.period.options.length, 16);
  const params = index => new URL(ui.requests[index].url, 'http://localhost').searchParams;
  assert.equal(params(1).get('from'), String(Date.parse('2025-11-04T21:00:00Z')));
  assert.equal(params(1).get('to'), String(Date.parse('2025-11-05T01:00:00Z')));
  assert.equal(params(1).has('bucket'), false);
  ui.elements.period.value = '720';
  ui.elements.period.emit('change');
  assert.equal(params(2).has('from'), false);
  assert.equal(params(2).has('to'), false);
  assert.equal(params(2).get('minutes'), '720');
  assert.equal(params(2).has('bucket'), false);
});

test('chart selection updates metrics in the existing host table', async () => {
  const ui = surface('?groupId=g1');
  ui.respond(0, data(99));
  await flush();
  const table = ui.elements['availability-hosts'];
  const technical = () => table.children[0].children[0].children[3].children[0].children.at(-1).textContent;
  assert.equal(technical(), '99,00%');
  const from = Date.parse('2025-11-04T21:00:00Z'), to = from + 4 * 3600000;
  ui.chart.brush.commit(from, to);
  const params = new URL(ui.requests[1].url, 'http://localhost').searchParams;
  assert.equal(params.get('groupId'), 'g1');
  assert.equal(params.get('from'), String(from));
  assert.equal(params.get('to'), String(to));
  ui.respond(1, data(80));
  await flush();
  assert.equal(technical(), '80,00%');
});

test('preset dates stay editable and applying them selects Personalizado', async () => {
  const ui = surface();
  const payload = data();
  Object.assign(payload.view.report, {from: Date.parse('2025-11-03T21:00:00Z'), to: Date.parse('2025-11-05T01:00:00Z')});
  ui.respond(0, payload);
  await flush();
  assert.equal(ui.elements['period-from'].value, '2025-11-03T18:00');
  assert.equal(ui.elements['period-to'].value, '2025-11-04T22:00');
  assert.equal(ui.requests.length, 1);
  assert.equal(ui.elements['period-apply'].disabled, true);
  ui.elements['period-to'].value = '2025-11-04T21:00';
  ui.elements['period-to'].emit('input');
  assert.equal(ui.elements['period-apply'].disabled, false);
  ui.elements['period-to'].value = '2025-11-04T22:00';
  ui.elements['period-to'].emit('input');
  assert.equal(ui.elements['period-apply'].disabled, true);
  ui.elements['period-from'].value = '2025-11-04T18:00';
  ui.elements['period-to'].value = '2025-11-04T22:00';
  ui.elements['period-from'].emit('input');
  [...ui.timers.values()].find(timer => timer.ms === 10000).fn();
  ui.respond(1, payload);
  await flush();
  assert.equal(ui.elements['period-from'].value, '2025-11-04T18:00');
  assert.equal(ui.elements.period.value, '2880');
  assert.equal(ui.elements['period-apply'].disabled, false);
  ui.elements['.availability-filters'].emit('submit');
  assert.equal(ui.elements.period.value, 'custom');
  assert.equal(ui.elements['period-apply'].disabled, true);
  const params = new URL(ui.requests[2].url, 'http://localhost').searchParams;
  assert.equal(params.get('from'), String(Date.parse('2025-11-04T21:00:00Z')));
  assert.equal(params.get('to'), String(Date.parse('2025-11-05T01:00:00Z')));
});

test('group table filters rows and links to the same historical period for a single group', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000;
  const from = to - 3600000;
  const ui = surface(`?from=${from}&to=${to}`, true);
  assert.equal(new URL(ui.requests[0].url, 'http://localhost').searchParams.get('groupTable'), 'true');
  const result = data();
  result.view.hosts = [{id: 'g1', name: 'Grupo 1', metrics: result.view.report.total, status: 'NORMAL'}];
  ui.respond(0, result);
  await flush();

  const cell = ui.elements['availability-hosts'].children[0].children[0].children[0];
  const [link, menu] = cell.children;
  const detail = new URL(link.href, 'http://localhost');
  assert.equal(detail.searchParams.get('groupId'), 'g1');
  assert.equal(detail.searchParams.get('from'), String(from));
  assert.equal(detail.searchParams.get('to'), String(to));
  const [title, ...items] = menu.children[0].children;
  assert.equal(title.textContent, 'Grupo de Host');
  assert.deepEqual(items.map(item => item.children[0].textContent),
    ['Disponibilidade', 'Incidentes', 'Abrir Grupo', 'Submapa', 'Configurações']);
  assert.match(items[1].innerHTML, /href="\/icons\.svg#alert"/);
  assert.equal(items[3].disabled, true);
  assert.equal(items[4].disabled, true);

  ui.elements['incident-group'].options[0].selected = true;
  ui.changeGroupSelection();
  const filter = new URL(ui.requests[1].url, 'http://localhost').searchParams;
  assert.equal(filter.get('tableGroups'), 'g1');
  assert.equal(filter.get('groupId'), '');
});

test('host action preserves the selected period and opens charts without paginated rows', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000;
  const from = to - 3600000;
  const group = surface(`?groupId=g1&from=${from}&to=${to}`);
  group.respond(0, data());
  await flush();

  const cell = group.elements['availability-hosts'].children[0].children[0].children[0];
  const menu = cell.children.at(-1);
  const action = menu.children.at(-1).children.find(item => item.children[0]?.textContent === 'Disponibilidade');
  const detail = new URL(action.href, 'http://localhost');
  assert.equal(detail.searchParams.get('hostId'), '0');
  assert.equal(detail.searchParams.get('from'), String(from));
  assert.equal(detail.searchParams.get('to'), String(to));
  assert.equal(detail.searchParams.has('groupId'), false);

  const host = surface(detail.search);
  const request = new URL(host.requests[0].url, 'http://localhost');
  assert.equal(request.search, detail.search);
  const result = data(75);
  result.hostName = 'Host 0';
  result.view.hosts = [];
  result.page = null;
  host.respond(0, result);
  await flush();
  assert.equal(host.elements['availability-title'].textContent, 'Disponibilidade · Host 0');
  assert.equal(host.elements.technical.textContent, '75,00%');
  assert.equal(host.elements['availability-hosts'].children.length, 0);

  host.elements.period.value = '60';
  host.elements.period.emit('change');
  assert.match(host.requests[1].url, /minutes=60&hostId=0$/);
});

test('automatic refresh checks the published version and keeps rows on HTTP 204', async () => {
  const ui = surface();
  const value = data();
  value.view.report.version = '120000-2-1:2880:[]';
  ui.respond(0, value);
  await flush();
  [...ui.timers.values()].find(t => t.ms === 10000).fn();
  assert.match(ui.requests[1].url, /knownVersion=120000-2-1/);
  ui.respond(1, null, 204);
  await flush();
  assert.equal(ui.elements.technical.textContent, '99,00%');
  ui.elements.next.emit('click');
  assert.doesNotMatch(ui.requests[2].url, /knownVersion/);
});


test('complete personalized rows paginate and search locally without recalculating indicators', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000;
  const from = to - 3600000;
  const ui = surface(`?from=${from}&to=${to}`);
  const request = new URL(ui.requests[0].url, 'http://localhost');
  assert.equal(request.searchParams.get('allRows'), 'true');
  const result = data();
  result.view.hosts.push({id: '21', name: 'Último roteador', metrics: result.view.report.total});
  ui.respond(0, result);
  await flush();
  const rows = () => ui.elements['availability-hosts'].children[0].children;
  assert.equal(rows().length, 20);
  ui.elements.next.emit('click');
  assert.equal(rows().length, 1);
  assert.equal(ui.requests.length, 1);
  ui.elements['host-search'].value = 'ultimo';
  ui.elements['host-search'].emit('input');
  [...ui.timers.values()].find(timer => timer.ms === 300).fn();
  assert.equal(rows().length, 1);
  assert.equal(rows()[0].children[0].children[0].textContent, 'Último roteador');
  assert.equal(ui.requests.length, 1);
  assert.equal(ui.elements.technical.textContent, '99,00%');
  ui.elements['host-search'].value = 'inexistente';
  ui.elements['host-search'].emit('input');
  [...ui.timers.values()].find(timer => timer.ms === 300).fn();
  assert.equal(rows().length, 0);
  assert.equal(ui.requests.length, 1);
});


test('personalized sorting is local and keeps missing metrics last in both directions', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000;
  const ui = surface(`?from=${to-3600000}&to=${to}`);
  const result = data();
  result.page = {...result.page, total: 3, selectedTotal: 3, pages: 1};
  result.view.hosts = [
    {id: 'a', name: 'A', metrics: {...result.view.report.total, technical: 90}},
    {id: 'b', name: 'B', metrics: {...result.view.report.total, technical: null}},
    {id: 'c', name: 'C', metrics: {...result.view.report.total, technical: 75}}
  ];
  ui.respond(0, result); await flush();
  const names = () => ui.elements['availability-hosts'].children[0].children.map(row => row.children[0].children[0].textContent);
  const sort = ui.sortButtons.find(button => button.dataset.sort === 'technical');
  sort.emit('click');
  assert.deepEqual(Array.from(names()), ['C', 'A', 'B']);
  sort.emit('click');
  assert.deepEqual(Array.from(names()), ['A', 'C', 'B']);
  assert.equal(ui.requests.length, 1);
  assert.equal(ui.elements.technical.textContent, '99,00%');
});

test('historical edge adjustment renders indicators without the interval notice', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000, from = to - 3600000;
  const ui = surface(`?from=${from}&to=${to}`);
  const result = data();
  Object.assign(result.view.report, {from: from + 60000, to});
  ui.respond(0, result); await flush();
  assert.equal(ui.elements.technical.textContent, '99,00%');
  assert.equal(ui.elements['availability-status'].textContent, '');
  assert.equal(ui.timers.size, 0);
});

test('transient historical failures retry once automatically without a reload action', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000, from = to - 3600000;
  const ui = surface(`?from=${from}&to=${to}`);
  ui.respond(0, {}, 429); await flush();
  assert.match(ui.elements['availability-status'].textContent, /consultas em andamento/);
  assert.equal(ui.elements.retry.listeners.click, undefined);
  const retry = [...ui.timers.values()].find(timer => timer.ms === 30000);
  assert.ok(retry);
  retry.fn();
  ui.respond(1, {}, 500); await flush();
  assert.equal(ui.timers.size, 0);
  assert.equal(ui.requests.length, 2);
});

test('invalid historical filters do not trigger an automatic retry', async () => {
  const to = Math.floor(Date.now() / 60000) * 60000, from = to - 3600000;
  const ui = surface(`?from=${from}&to=${to}`);
  ui.respond(0, {}, 400); await flush();
  assert.match(ui.elements['availability-status'].textContent, /Período ou agrupamento inválido/);
  assert.equal(ui.timers.size, 0);
});
