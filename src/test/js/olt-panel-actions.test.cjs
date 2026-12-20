const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

function surface(hash = '', admin = true, blocked = '') {
  const trigger = { parentElement: { dataset: { hostId: '42', managementIp: '192.0.2.42' } } };
  let opens = 0, options;
  const dialog = { open: false, showModal() { this.open = true; opens++; } };
  const replacements = [];
  const notifications = [];
  let confirmed = false, submissions = 0;
  const deleteForm = {
    dataset: { deleteBlockedMessage: blocked, confirmMessage: 'Excluir OLT?' },
    requestSubmit() { submissions++; }
  };
  const context = {
    document: {
      getElementById: id => ({
        'olt-actions': trigger,
        'olt-refresh-dialog': admin ? dialog : null,
        'olt-delete-form': admin ? deleteForm : null
      })[id] || null,
    },
    HostMenu: { bindLinks() {}, attach(_trigger, _container, config) { options = config; } },
    confirm(message) { assert.equal(message, 'Excluir OLT?'); return confirmed; },
    notify(...args) { notifications.push(args); },
    location: { hash, pathname: '/olt/42', search: '?view=detail' },
    history: { state: null, replaceState(...args) { replacements.push(args); } },
  };
  context.window = context;
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/fiber.js', 'utf8'), context);
  return { options, dialog, replacements, notifications, opens: () => opens,
    confirm: () => { confirmed = true; }, submissions: () => submissions };
}

test('the OLT menu opens the existing update modal without navigation or starting a scan', () => {
  const ui = surface();
  assert.equal(ui.opens(), 0);
  assert.equal(ui.options.insidePanel, true);
  ui.options.onOltRefresh();
  ui.options.onOltRefresh();
  assert.equal(ui.opens(), 1);
  assert.deepEqual(ui.replacements, []);
});

test('update navigation opens the modal once and consumes the hash', () => {
  const ui = surface('#atualizar-olt');
  assert.equal(ui.opens(), 1);
  assert.deepEqual(ui.replacements, [[null, '', '/olt/42?view=detail']]);
});

test('read-only users cannot open the update modal even by URL hash', () => {
  const ui = surface('#atualizar-olt', false);
  assert.equal(ui.options.onOltRefresh, undefined);
  assert.equal(ui.opens(), 0);
});

test('OLT deletion from the menu requires confirmation and preserves the linked ONU protection', () => {
  const ui = surface();
  ui.options.onDelete();
  assert.equal(ui.submissions(), 0);
  ui.confirm();
  ui.options.onDelete();
  assert.equal(ui.submissions(), 1);

  const blocked = surface('', true, 'ONUs vinculadas');
  blocked.confirm();
  blocked.options.onDelete();
  assert.equal(blocked.submissions(), 0);
  assert.deepEqual(blocked.notifications, [['ONUs vinculadas', 'error']]);

  assert.equal(surface('', false).options.onDelete, undefined);
});
