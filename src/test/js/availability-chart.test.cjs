const test = require('node:test');
const assert = require('node:assert/strict');
const {aggregate, paths, Chart, RangeBrush} = require('../../main/resources/static/availability-chart.js');
const point = (from, healthy, degraded, lost) => ({from, to: from + 60000, metrics: {healthy, degraded, lost}});
test('weighted counts preserve operational criteria, chronological gaps and partial edges', () => {
  const report = {from: 30000, to: 930000, series: [point(30000, 1, 0, 0), point(60000, 0, 1, 8), point(900000, 2, 0, 0)]};
  const result = aggregate(report, 5);
  assert.equal(result.length, 4);
  assert.equal(result[0].from, 30000);
  assert.equal(result[0].technical, 20);
  assert.equal(result[0].operational, 10);
  assert.equal(result[1].technical, null);
  assert.equal(result[2].operational, null);
  assert.equal(result[3].to, 930000);
  assert.equal(result[3].technical, 100);
  for (const minutes of [1,5,15,60]) {
    const buckets = aggregate(report, minutes);
    assert.equal(buckets.reduce((n, p) => n + p.healthy + p.degraded + p.lost, 0), 12);
  }
});
test('empty intervals break both the line and the area without inventing points', () => {
  const points = [{from:0,to:1,operational:90},{from:1,to:2,operational:null},{from:2,to:3,operational:80}];
  const result = paths(points, 'operational', x => x, y => y, 100);
  assert.equal((result.line.match(/M/g)||[]).length, 2);
  assert.equal((result.area.match(/Z/g)||[]).length, 2);
  assert.ok(!result.line.includes('NaN'));
});
class Element {
  constructor(tag) { this.tag = tag; this.children = []; this.attributes = {}; this.style = {}; this.listeners = {}; this.value = '1'; }
  append(...els) { this.children.push(...els); }
  replaceChildren(...els) { this.children = els; }
  setAttribute(key, value) { this.attributes[key] = value; }
  addEventListener(type, fn) { this.listeners[type] = fn; }
  getBoundingClientRect() { return this.tag === 'div' ? {left:0,top:0,width:270,height:110} : {left:0,top:0,width:800,height:360}; }
}
test('pointer, touch, keyboard and exit control shared tooltip', () => {
  global.document = {createElementNS: (ns, tag) => new Element(tag), createElement: tag => new Element(tag)};
  const container = new Element('container'), select = new Element('select');
  const chart = new Chart(container, select);
  chart.update({from:0,to:180000,evaluatedAt:180000,series:[point(0,9,1,0),point(60000,0,0,0),point(120000,5,0,5)]});
  const [svg, tooltip] = container.children;
  svg.listeners.pointermove({clientX:100,clientY:100});
  assert.equal(tooltip.hidden, false);
  assert.equal(tooltip.children[0].children[1].textContent, '10 medições');
  assert.equal(tooltip.children[1].children[0].children[1].textContent, '100,00%');
  assert.equal(tooltip.children[1].children[1].children[1].textContent, '90,00%');
  svg.listeners.pointerdown({clientX:420,clientY:100,pointerType:'touch'});
  assert.equal(tooltip.children[1].children[0].children[1].textContent, 'Sem dados');
  svg.listeners.pointermove({clientX:780,clientY:300});
  svg.listeners.pointerleave(); assert.equal(tooltip.hidden, true);
  svg.listeners.keydown({key:'Home',preventDefault(){}}); assert.equal(tooltip.hidden, false);
  svg.listeners.keydown({key:'Escape'}); assert.equal(tooltip.hidden, true);
  chart.update({from:0,to:2880*60000,evaluatedAt:1,series:Array.from({length:2880},(_,i)=>point(i*60000,1,0,0))});
  select.value='60'; select.listeners.change();
  assert.equal(chart.report.to,2880*60000);
  delete global.document;
});

test('server calendar buckets preserve boundaries, gaps, partial flags and weighted values', () => {
  const report = {grouping:'Mensal',from:Date.UTC(2024,0,15),to:Date.UTC(2024,2,1),series:[
    {from:Date.UTC(2024,0,15),to:Date.UTC(2024,1,1),partial:true,metrics:{healthy:1,degraded:1,lost:2,technical:50,operational:25,totalPings:4}},
    {from:Date.UTC(2024,1,1),to:Date.UTC(2024,2,1),partial:false,metrics:{technical:null,operational:null,totalPings:0}}
  ]};
  const points = aggregate(report,1);
  assert.equal(points.length,2);
  assert.equal(points[0].from,report.from);
  assert.equal(points[0].partial,true);
  assert.equal(points[0].technical,50);
  assert.equal(points[1].technical,null);
  assert.equal(points[1].to,report.to);
});

test('dragging backwards in one chart previews both and commits the same minute range once', () => {
  const previous = {document: global.document, DOMPoint: global.DOMPoint};
  global.document = {createElementNS: (ns, tag) => Object.assign(new Element(tag), {isConnected: true})};
  global.DOMPoint = class {
    constructor(x, y) { Object.assign(this, {x, y}); }
    matrixTransform() { return this; }
  };
  try {
    const commits = [];
    const brush = new RangeBrush((...range) => commits.push(range));
    const report = {from: 0, to: 600000};
    const bounds = {left: 50, right: 150, top: 10, bottom: 50};
    const chart = () => Object.assign(new Element('svg'), {
      classList: {add() {}}, getScreenCTM: () => ({inverse() {}}),
      setPointerCapture() {}, hasPointerCapture: () => true, releasePointerCapture() {}
    });
    const availability = chart(), performance = chart();
    brush.attach({}, availability, report, bounds, () => {});
    brush.attach({}, performance, report, bounds, () => {});
    const event = clientX => ({clientX, clientY: 30, pointerId: 1, isPrimary: true,
      button: 0, pointerType: 'mouse', stopImmediatePropagation() {}});
    performance.listeners.pointerdown(event(130));
    performance.listeners.pointermove(event(90));
    assert.equal(availability.children[0].attributes.visibility, 'visible');
    assert.equal(performance.children[0].attributes.width, 40);
    assert.deepEqual(commits, []);
    performance.listeners.pointerup(event(90));
    assert.deepEqual(commits, [[240000, 480000]]);
    assert.equal(availability.children[0].attributes.visibility, 'hidden');
    performance.listeners.pointerdown(event(130));
    performance.listeners.pointercancel(event(90));
    performance.listeners.pointerup(event(90));
    assert.equal(commits.length, 1);
  } finally {
    Object.assign(global, previous);
  }
});
