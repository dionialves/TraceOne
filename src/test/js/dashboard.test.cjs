const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');

const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/dashboard.js'), 'utf8');

for (const [current, next] of [
  ['/dashboard', '/dashboard/agregacao'],
  ['/dashboard/agregacao', '/dashboard'],
]) {
  test(`dashboard selection navigates from ${current} and restores on back`, () => {
    const handlers = {};
    const navigations = [];
    const selector = {
      value: current,
      options: [
        { value: current, defaultSelected: true },
        { value: next, defaultSelected: false },
      ],
      addEventListener(name, handler) { handlers[name] = handler; },
    };
    vm.runInNewContext(source, {
      document: { getElementById: () => selector },
      window: {
        location: { assign: url => navigations.push(url) },
        addEventListener(name, handler) { handlers[name] = handler; },
      },
    });
    selector.value = next;
    handlers.change();
    assert.deepEqual(navigations, [next]);
    handlers.pageshow();
    assert.equal(selector.value, current);
  });
}
