const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const script = fs.readFileSync(
  path.join(__dirname, '../../main/resources/static/availability-settings.js'), 'utf8',
);

function preview(name, first, second) {
  const cells = [{}, {}, {}];
  const list = { querySelectorAll: () => cells };
  const message = {};
  const inputs = [first, second].map((valueAsNumber) => ({
    name, valueAsNumber, validity: { valid: true },
  }));
  const events = {};
  const rule = {
    querySelectorAll: () => inputs,
    querySelector: (tag) => tag === 'dl' ? list : message,
    addEventListener: (type, fn) => { events[type] = fn; },
  };
  const form = { addEventListener() {}, querySelectorAll: (selector) => selector === '.availability-rule' ? [rule] : [] };
  vm.runInNewContext(script, {
    document: { getElementById: () => form },
    window: { addEventListener() {} },
  });
  return { inputs, list, message, events, labels: () => cells.map((cell) => cell.textContent) };
}

test('A prévia da latência acompanha a edição e mantém os extremos de atenção inclusivos', () => {
  const view = preview('warning', 12, 21);
  assert.deepEqual(view.labels(), ['< 12 ms', '12 a 21 ms', '> 21 ms']);
  view.inputs[1].valueAsNumber = 25.5;
  view.events.input();
  assert.deepEqual(view.labels(), ['< 12 ms', '12 a 25,5 ms', '> 25,5 ms']);
});

test('Perda e disponibilidade usam sentidos e inclusões distintos', () => {
  assert.deepEqual(preview('normalLoss', 0.45, 2).labels(), ['≤ 0,45%', '> 0,45% e < 2%', '≥ 2%']);
  assert.deepEqual(preview('normalAvailability', 99.95, 98).labels(),
    ['≥ 99,95%', '≥ 98% e < 99,95%', '< 98%']);
});

test('A prévia oculta faixas inválidas e volta após a correção', () => {
  const view = preview('normalAvailability', 97, 98);
  assert.equal(view.list.hidden, true);
  view.inputs[0].valueAsNumber = 99;
  view.inputs[0].validity.valid = false;
  view.events.input();
  assert.equal(view.message.hidden, false);
  view.inputs[0].validity.valid = true;
  view.events.input();
  assert.equal(view.list.hidden, false);
  assert.equal(view.message.hidden, true);
});

test('A dica abre com foco, cabe na borda direita e fecha com Escape', () => {
  const events = {};
  const help = {
    dataset: {},
    style: { setProperty(name, value) { this[name] = value; } },
    addEventListener(type, fn) { events[type] = fn; },
    querySelector: () => ({ offsetWidth: 200 }),
    getBoundingClientRect: () => ({ left: 300 }),
  };
  const form = { addEventListener() {}, querySelectorAll: (selector) => selector === '.field-help' ? [help] : [] };
  vm.runInNewContext(script, {
    window: { addEventListener() {} },
    document: { getElementById: () => form, documentElement: { clientWidth: 360 } },
  });
  events.focus();
  assert.equal(help.style['--help-left'], '-152px');
  events.keydown({ key: 'Escape' });
  assert.equal(help.dataset.dismissed, '');
  events.focus();
  assert.equal(help.dataset.dismissed, undefined);
});

test('Rodapé conta alterações de várias seções e reconhece valores revertidos', () => {
  const summary = {};
  const inputs = { timeout: { value: '2000' }, critical: { value: '25' } };
  const events = {};
  const form = {
    elements: { namedItem: (key) => inputs[key] },
    addEventListener(type, fn) { events[type] = fn; },
    querySelectorAll: (selector) => selector === '[data-saved]' ? [
      { dataset: { key: 'timeout', saved: '2000.0' } },
      { dataset: { key: 'critical', saved: '20.0' } },
    ] : [],
  };
  vm.runInNewContext(script, {
    document: { getElementById: (id) => id === 'availability-config' ? form : summary },
    window: { addEventListener() {} },
  });
  assert.equal(summary.textContent, '1 parâmetro alterado');
  inputs.timeout.value = '2300';
  events.input();
  assert.equal(summary.textContent, '2 parâmetros alterados');
  inputs.timeout.value = '2000';
  inputs.critical.value = '20';
  events.input();
  assert.equal(summary.textContent, '0 parâmetros alterados');
});
