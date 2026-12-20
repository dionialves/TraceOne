const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

function surface(hash = '', admin = true) {
  const trigger = { parentElement: { dataset: { hostId: '42', managementIp: '192.0.2.42' } } };
  let opens = 0, options;
  const dialog = { open: false, showModal() { this.open = true; opens++; } };
  const replacements = [];
  const context = {
    document: {
      getElementById: id => ({
        'olt-actions': trigger,
        'olt-refresh-dialog': admin ? dialog : null
      })[id] || null,
    },
    HostMenu: { bindLinks() {}, attach(_trigger, _container, config) { options = config; } },
    location: { hash, pathname: '/olt/42', search: '?view=detail' },
    history: { state: null, replaceState(...args) { replacements.push(args); } },
  };
  context.window = context;
  vm.runInNewContext(fs.readFileSync('src/main/resources/static/fiber.js', 'utf8'), context);
  return { options, dialog, replacements, opens: () => opens };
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
