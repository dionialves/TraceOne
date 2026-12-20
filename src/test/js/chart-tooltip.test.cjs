const test = require('node:test');
const assert = require('node:assert/strict');
const { heading, measurementCount, create, render, position } = require('../../main/resources/static/chart-tooltip.js');

test('date and time share a header with one visible date even for intervals spanning days', () => {
  const start = Date.parse('2026-12-20T03:10:00Z');
  assert.equal(heading(start, start + 600000), '20/12/2026 · 00:10 – 00:20');
  assert.equal(heading(start), '20/12/2026 · 00:10:00');
  assert.equal(heading(start, start + 1000), '20/12/2026 · 00:10:00 – 00:10:01');
  assert.equal(heading(start, start + 86400000), '20/12/2026 · 00:10 – 00:10');
  assert.equal(heading(start, start + 86400000, true), '20/12/2026 · 00:10 – 21/12/2026 · 00:10');
  const midnight = Date.parse('2026-11-25T03:00:00Z');
  assert.equal(heading(midnight, midnight + 86400000), '25/11/2026 · 00:00 – 00:00');
});

test('measurement counts preserve explicit totals and distinguish unknown from zero', () => {
  assert.equal(measurementCount({totalPings: 309600}), 309600);
  assert.equal(measurementCount({healthy: 4, degraded: 2, lost: 1, errors: 1}), 8);
  assert.equal(measurementCount({totalPings: 0}), 0);
  assert.equal(measurementCount({latency: 5}), null);
});

test('shared tooltip displays separate colored rows and stays within the viewport', () => {
  class Element {
    constructor() { this.children = []; this.style = {}; }
    setAttribute(k, v) { this[k] = v; }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
    getBoundingClientRect() { return {width: 330, height: 170}; }
  }
  global.document = {createElement: () => new Element(), createElementNS: () => new Element()};
  global.innerWidth = 800; global.innerHeight = 600;
  try {
    const tooltip = create();
    const from = Date.parse('2026-12-20T03:10:00Z');
    render(tooltip, {from, to:from + 600000, count:309600, rows:[
      {label:'Técnica', value:'99,36%', color:'#00d1ff'},
      {label:'Operacional', value:'98,85%', color:'#14b8a6'},
    ]});
    assert.equal(tooltip.className, 'chart-tooltip');
    assert.equal(tooltip.children[0].children[0].children.length, 1);
    assert.equal(tooltip.children[0].children[0].children[0].textContent, '20/12/2026 · 00:10 – 00:20');
    assert.equal(tooltip.children[0].children[1].textContent, '309.600 medições');
    assert.equal(tooltip.children[1].children[0].children[0].style.color, '#00d1ff');
    assert.equal(tooltip.children[1].children[0].children[1].textContent, '99,36%');
    position(tooltip, 780, 580);
    assert.equal(tooltip.style.left, '438px');
    assert.equal(tooltip.style.top, '398px');
    render(tooltip, {from, rows:[{label:'Download', value:'Sem dados', color:'#00d1ff'}]});
    assert.equal(tooltip.children[0].children.length, 1);
    assert.equal(tooltip.children[1].children[0].children[1].textContent, 'Sem dados');
  } finally {
    delete global.document; delete global.innerWidth; delete global.innerHeight;
  }
});
