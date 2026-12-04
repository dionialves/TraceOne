const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

function surface(kind = 'group', labels = {}) {
  class Element {
    constructor() { this.children = []; this.listeners = {}; this.value = ''; }
    append(...nodes) { this.children = this.children.filter(child => !nodes.includes(child)); this.children.push(...nodes); }
    addEventListener(type, listener) { this.listeners[type] = listener; }
    focus() { this.focused = true; }
    querySelector() { return this.summary ||= new Element(); }
  }
  const elements = new Proxy({}, { get: (target, id) => target[id] ||= new Element() });
  const context = { document: { getElementById: id => elements[id], createElement: () => new Element(), addEventListener() {} } };
  context.window = context;
  vm.runInNewContext(fs.readFileSync(path.join(__dirname, '../../main/resources/static/multi-picker.js'), 'utf8'), context);
  const options = [
    { textContent: 'POP A', selected: false },
    { textContent: 'POP B', selected: false },
    { textContent: 'Outro', selected: true },
    { textContent: 'POP indisponível', disabled: true, selected: false },
  ];
  let changes = 0;
  context.setupMultiPicker(kind, { options }, 'Todos', () => changes++, labels);
  const search = elements[`incident-${kind}-search`];
  const menu = elements[`incident-${kind}-picker`];
  const enter = extra => {
    const event = { key: 'Enter', preventDefault() { this.prevented = true; }, stopPropagation() { this.stopped = true; }, ...extra };
    search.listeners.keydown(event);
    return event;
  };
  return { options, search, menu, enter, container: elements[`incident-${kind}-options`], changes: () => changes };
}

for (const kind of ['group', 'host']) {
  test(`Enter selects visible ${kind} results, replaces previous selections and closes the picker`, () => {
    const ui = surface(kind);
    ui.menu.open = true;
    ui.search.value = 'pop';
    const event = ui.enter();
    assert.deepEqual(ui.options.map(option => option.selected), [true, true, false, false]);
    assert.equal(ui.changes(), 1);
    assert.equal(ui.menu.open, false);
    assert.equal(ui.menu.querySelector().focused, true);
    assert.equal(event.prevented, true);
    assert.equal(event.stopped, true);
    ui.menu.open = true;
    ui.menu.listeners.toggle();
    assert.equal(ui.search.value, '');
    assert.equal(ui.container.children.find(row => row.children[1].textContent === 'Outro').hidden, false);
    assert.equal(ui.changes(), 1);
  });
}

test('reopening after a mouse selection clears the search and keeps the selected options', () => {
  const ui = surface();
  ui.menu.open = true;
  ui.search.value = 'POP A';
  ui.search.listeners.input();
  const row = ui.container.children.find(label => label.children[1].textContent === 'POP A');
  row.children[0].checked = true;
  row.children[0].listeners.change();
  assert.equal(ui.menu.open, true);
  assert.equal(ui.search.value, 'POP A');

  ui.menu.open = false;
  ui.menu.listeners.toggle();
  ui.menu.open = true;
  ui.menu.listeners.toggle();

  assert.equal(ui.search.value, '');
  assert.deepEqual(ui.options.map(option => option.selected), [true, false, true, false]);
  assert.equal(ui.container.children.find(label => label.children[1].textContent === 'POP B').hidden, false);
  assert.equal(ui.changes(), 1);
});

test('Enter with no matches preserves the selection without triggering a change', () => {
  const ui = surface();
  ui.menu.open = true;
  ui.search.value = 'inexistente';
  ui.enter();
  assert.deepEqual(ui.options.map(option => option.selected), [false, false, true, false]);
  assert.equal(ui.changes(), 0);
  assert.equal(ui.menu.open, false);
});

test('Enter during text composition does not confirm the selection', () => {
  const ui = surface();
  ui.menu.open = true;
  ui.enter({ isComposing: true });
  assert.equal(ui.changes(), 0);
  assert.equal(ui.menu.open, true);
});

test('Enter narrows an existing selection of every option to the search matches', () => {
  const ui = surface();
  ui.options.filter(option => !option.disabled).forEach(option => option.selected = true);
  ui.search.value = 'POP A';
  ui.enter();
  assert.deepEqual(ui.options.map(option => option.selected), [true, false, false, false]);
  assert.equal(ui.changes(), 1);
});

 test('generic radio checklist preserves hidden selections and stays open on Enter', () => {
  const ui = surface('radio-client', { allText:'Todos os clientes', selectedLabel:'clientes selecionados', preserveSelection:true });
  ui.menu.open = true; ui.search.value = 'POP A'; ui.enter();
  assert.deepEqual(ui.options.map(option => option.selected), [true, false, true, false]);
  assert.equal(ui.menu.open, true);
});

test('selected options stay first through selection, deselection and accent-insensitive search', () => {
  const ui = surface();
  const rows = () => ui.container.children.slice(1).map(label => label.children[1].textContent);
  assert.deepEqual(rows(), ['Outro', 'POP A', 'POP B', 'POP indisponível']);
  const row = ui.container.children.find(label => label.children[1].textContent === 'POP B');
  row.children[0].checked = true;
  row.children[0].listeners.change();
  assert.deepEqual(rows(), ['POP B', 'Outro', 'POP A', 'POP indisponível']);
  row.children[0].checked = false;
  row.children[0].listeners.change();
  assert.deepEqual(rows(), ['Outro', 'POP A', 'POP B', 'POP indisponível']);
  ui.search.value = 'óutro';
  ui.search.listeners.input();
  assert.equal(ui.container.children[1].hidden, false);
  assert.equal(ui.container.children[2].hidden, true);
});
