const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const script = fs.readFileSync('src/main/resources/static/equipment-refresh.js', 'utf8');
const timestamp = '2026-12-20T17:10:31Z';

function fixture(kind, outcome, { pauseFollowing = false, logs, onRead } = {}) {
  class Element {
    constructor(tag = '') {
      this.tag = tag;
      this.children = [];
      this.handlers = {};
      this.dataset = {};
      this.attributes = {};
      this.hidden = false;
      this.disabled = false;
      this.classList = { toggle() {} };
    }
    addEventListener(event, callback) { this.handlers[event] = callback; }
    append(...children) { this.children.push(...children); }
    replaceChildren() { this.children = []; }
    setAttribute(key, value) { this.attributes[key] = value; }
    querySelector(tag) {
      for (const child of this.children) {
        if (child.tag === tag) return child;
        const nested = child.querySelector(tag);
        if (nested) return nested;
      }
      return null;
    }
    focus() {}
  }

  const fields = Object.fromEntries(
    ['dialog', 'form', 'submit', 'close', 'done', 'progress', 'instruction', 'events']
      .map(name => [name, new Element(name)])
  );
  fields.done.append(new Element('use'), new Element('span'));
  fields.progress.hidden = fields.events.hidden = true;
  const scroll = {
    clientHeight: 480,
    top: 0,
    get scrollHeight() { return 240 + fields.events.children.length * 32; },
    get scrollTop() { return this.top; },
    set scrollTop(value) { this.top = Math.max(0, Math.min(value, this.scrollHeight - this.clientHeight)); },
  };
  fields.dialog.open = true;
  fields.dialog.querySelector = selector => {
    assert.equal(selector, '.form-dialog-content');
    return scroll;
  };
  fields.dialog.close = () => {
    fields.dialog.open = false;
    fields.dialog.handlers.close();
  };
  const prefix = kind.toLowerCase() + '-refresh';
  let reloads = 0;
  const rows = logs || [...Array.from({ length: 40 }, (_, index) => ({
    state: 'running', message: 'Etapa ' + (index + 1), timestamp,
  })), { state: outcome, message: 'Resultado final', timestamp }];
  let index = 0;
  const context = {
    document: {
      querySelector(selector) {
        return selector === '[data-equipment-refresh]' ? {
          dataset: { equipmentRefresh: prefix, equipmentKind: kind, scanUrl: '/logs' },
        } : null;
      },
      getElementById(id) { return fields[id.slice(prefix.length + 1)]; },
      createElement: tag => new Element(tag),
      createElementNS: (_, tag) => new Element(tag),
    },
    fetch: async () => ({
      ok: true,
      headers: { get: () => 'application/x-ndjson' },
      body: { pipeThrough: () => ({ getReader: () => ({
        async read() {
          onRead?.(index, fields.events.children);
          if (pauseFollowing && index === 20) scroll.scrollTop = 0;
          return index < rows.length
            ? { done: false, value: JSON.stringify(rows[index++]) + '\n' } : { done: true };
        },
        releaseLock() {},
      }) }) },
    }),
    crypto: { getRandomValues: bytes => bytes.fill(1) },
    Uint8Array,
    URLSearchParams,
    TextDecoderStream: class {},
    window: { location: { reload() { reloads++; } } },
  };
  vm.runInNewContext(script, context);
  return { fields, scroll, reloadCount: () => reloads,
    start: () => fields.form.handlers.submit({ preventDefault() {} }) };
}

for (const kind of ['AP', 'OLT']) {
  test(kind + ' leaves a long successful log visible until the modal is closed', async () => {
    const { fields, scroll, reloadCount, start } = fixture(kind, 'success');
    await start();
    assert.equal(fields.dialog.open, true);
    assert.equal(fields.progress.hidden, false);
    assert.equal(fields.events.hidden, false);
    assert.equal(fields.events.children.length, 41);
    assert.equal(fields.events.children.at(-1).dataset.state, 'success');
    assert.equal(fields.events.children.at(-1).children.at(-1).textContent, 'Resultado final');
    assert.equal(scroll.scrollTop, scroll.scrollHeight - scroll.clientHeight);
    assert.equal(fields.done.querySelector('span').textContent, 'Fechar');
    assert.equal(fields.done.disabled, false);
    assert.equal(fields.close.disabled, false);
    assert.equal(reloadCount(), 0);
    fields.done.handlers.click();
    assert.equal(reloadCount(), 1);
  });
}

for (const outcome of ['error', 'cancelled']) {
  test('preserves the ' + outcome + ' result and allows another attempt', async () => {
    const { fields, reloadCount, start } = fixture('AP', outcome);
    await start();
    assert.equal(fields.events.hidden, false);
    assert.equal(fields.events.children.at(-1).dataset.state, outcome);
    assert.equal(fields.submit.disabled, false);
    assert.equal(fields.done.querySelector('span').textContent, 'Fechar');
    assert.equal(reloadCount(), 0);
    fields.done.handlers.click();
    assert.equal(fields.events.children.length, 0);
    assert.equal(reloadCount(), 0);
  });
}

test('does not force the view to the latest line when reviewing earlier logs', async () => {
  const { fields, scroll, start } = fixture('AP', 'success', { pauseFollowing: true });
  await start();
  assert.equal(scroll.scrollTop, 0);
  assert.equal(fields.events.children.at(-1).dataset.state, 'success');
});

test('shared modal frame never wraps the body and footer into a second column', () => {
  const shared = fs.readFileSync('src/main/resources/static/form-dialog.css', 'utf8');
  const host = fs.readFileSync('src/main/resources/static/host.css', 'utf8');
  assert.match(shared, /\.form-dialog \.form-dialog-frame\s*\{[^}]*flex-wrap:\s*nowrap/);
  assert.match(host, /\.host-page form:not\(:where\(dialog \*\)\)\s*\{/);
});

test('the thirty wireless samples update one live row, preserving intervening warnings', async () => {
  const samples = Array.from({ length: 30 }, (_, index) => ({
    state: 'running', progressKey: 'wireless-samples',
    message: 'Coletando amostra wireless ' + (index + 1) + ' de 30.', timestamp,
  }));
  const logs = [
    { state: 'running', message: 'Conectando', timestamp },
    ...samples.slice(0, 3),
    { state: 'warning', message: 'Rodada wireless sem leitura válida.', timestamp },
    ...samples.slice(3),
    { state: 'running', message: 'Consolidando', timestamp },
    { state: 'success', message: 'Concluído', timestamp },
  ];
  let original;
  const { fields, start } = fixture('AP', 'success', { logs, onRead(index, rows) {
    if (index === 2) {
      original = rows[1];
      assert.equal(original.querySelector('span').textContent, samples[0].message);
      assert.equal(original.dataset.state, 'running');
    }
    if (index >= 3 && index <= 32) {
      assert.equal(rows[1], original);
      assert.equal(original.dataset.state, 'running');
      assert.equal(rows.length, index >= 5 ? 3 : 2);
      const completed = Math.min(30, index - (index >= 5 ? 2 : 1));
      assert.equal(original.querySelector('span').textContent, samples[completed - 1].message);
    }
  } });
  await start();
  assert.equal(fields.events.children.length, 5);
  assert.equal(original.querySelector('span').textContent, samples.at(-1).message);
  assert.equal(original.dataset.state, 'success');
  assert.equal(fields.events.children[2].dataset.state, 'error');
  assert.equal(fields.events.children[2].querySelector('span').textContent, logs[4].message);
});

test('cancelling a named progress step retains its last count', async () => {
  const logs = [
    { state: 'running', progressKey: 'wireless-samples', message: '1 de 30', timestamp },
    { state: 'running', progressKey: 'wireless-samples', message: '2 de 30', timestamp },
    { state: 'cancelled', message: 'Cancelado', timestamp },
  ];
  const { fields, start } = fixture('AP', 'cancelled', { logs });
  await start();
  assert.equal(fields.events.children.length, 2);
  assert.equal(fields.events.children[0].querySelector('span').textContent, '2 de 30');
  assert.equal(fields.events.children[0].dataset.state, 'cancelled');
  assert.equal(fields.submit.disabled, false);
});
