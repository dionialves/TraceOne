const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

function fixture(id = 'onus-offline', prefix = 'offline-onu') {
  const button = { disabled: true, getAttribute: () => null };
  const body = {
    id: `${prefix}-rows`,
    rows: [],
    replaceChildren(fragment) { this.rows = fragment.rows; },
  };
  const error = {};
  const calls = [];
  const requests = [];
  const context = {
    document: {
      querySelectorAll: () => [],
      querySelector: () => button,
      getElementById(id) {
        return { [`${prefix}-rows`]: body, [`${prefix}-download-error`]: error }[id];
      },
      createDocumentFragment() {
        return { rows: [], append(row) { this.rows.push(row); } };
      },
      createElement() {
        return { cells: [], insertCell() { const cell = { dataset: {} }; this.cells.push(cell); return cell; } };
      },
    },
    TableState: {
      loading: id => calls.push(['loading', id]),
      done: id => calls.push(['done', id]),
      error: id => calls.push(['error', id]),
    },
    TablePagination: { reset: id => calls.push(['reset', id]) },
    fetch: url => new Promise(resolve => requests.push({ url, resolve })),
  };
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/reports.js', 'utf8'), context);
  return { load: () => context.loadOfflineReport(id), body, button, calls, requests };
}

test('offline report loads the current data and keeps zero days distinct from an unknown duration', async () => {
  const { load, body, button, calls, requests } = fixture();
  const loading = load();
  assert.equal(button.disabled, true);
  assert.equal(requests[0].url, '/relatorios/onus-offline');
  requests[0].resolve({ ok: true, json: async () => ({ rows: [
    { login: 'cliente', olt: 'OLT', position: '1 - 2', offlineSince: 100, offlineSinceLabel: '20/12/2026',
      days: 0, lastReadAt: 100, lastReadLabel: '20/12/2026' },
    { login: 'AA', olt: 'OLT', position: '1 - 3', offlineSinceLabel: '—', days: null, lastReadLabel: '—' },
  ] }) });
  await loading;
  assert.equal(body.rows[0].cells[4].textContent, 0);
  assert.equal(body.rows[0].cells[4].dataset.sortValue, 0);
  assert.equal(body.rows[1].cells[4].textContent, '—');
  assert.equal(button.disabled, false);
  assert.deepEqual(calls, [['loading', body.id], ['reset', 'offline-onu-pagination'], ['done', body.id]]);
});

test('offline report ignores a superseded response and prevents downloading after a failed refresh', async () => {
  const { load, body, button, calls, requests } = fixture();
  const first = load();
  const second = load();
  requests[1].resolve({ ok: false });
  await second;
  requests[0].resolve({ ok: true, json: async () => ({ rows: [] }) });
  await first;
  assert.equal(button.disabled, true);
  assert.deepEqual(calls, [['loading', body.id], ['loading', body.id], ['error', body.id]]);
});


test('radio offline report uses the same loader without a PON column', async () => {
  const { load, body, button, calls, requests } = fixture('clientes-radio-offline', 'offline-radio');
  const loading = load();
  assert.equal(requests[0].url, '/relatorios/clientes-radio-offline');
  requests[0].resolve({ ok: true, json: async () => ({ rows: [
    { login: 'cliente.radio', ap: 'AP Centro', offlineSince: 100, offlineSinceLabel: '20/12/2026',
      days: 0, lastReadAt: 100, lastReadLabel: '20/12/2026' },
  ] }) });
  await loading;
  assert.equal(body.rows[0].cells.length, 5);
  assert.equal(body.rows[0].cells[1].textContent, 'AP Centro');
  assert.equal(body.rows[0].cells[3].dataset.sortValue, 0);
  assert.equal(button.disabled, false);
  assert.deepEqual(calls, [['loading', body.id], ['reset', 'offline-radio-pagination'], ['done', body.id]]);
});
