const test = require('node:test');
const assert = require('node:assert/strict');
const { tab, wait } = require('./notification-fixture.cjs');

test('first opening plays a single sound across tabs and expires without marking as read', async () => {
  const storage = new Map();
  const a = await tab(storage);
  const b = await tab(storage);
  await a.receive(1);
  await b.receive(1);
  assert.equal(a.sounds() + b.sounds(), 1);
  assert.equal(b.stack.childElementCount, 0);
  const card = a.stack.children[0];
  assert.equal(card.children[0].children[1].children[1].textContent, '<b>Link</b>');
  card.onmouseenter();
  assert.equal(a.timers.has(6000), false);
  card.onmouseleave();
  [...a.timers].find(([ms]) => ms <= 6000)[1]();
  assert.equal(a.stack.childElementCount, 0);
  assert.equal(a.elements['notice-count'].textContent, 1);
});

test('a burst creates one card, silence and unselected severities are respected', async () => {
  const ui = await tab();
  ui.state.preferences.sound = 'silent';
  await ui.receive(5);
  assert.equal(ui.stack.childElementCount, 1);
  assert.equal(ui.sounds(), 0);
  ui.state.preferences.levels = [];
  await ui.receive(1);
  assert.equal(ui.stack.childElementCount, 1);
});

test('envelope reads one without navigating, card opens the event, bulk read clears the inbox', async () => {
  const ui = await tab();
  await ui.receive(3);
  const get = (id) => ui.elements['notice-' + id];
  const menu = get('menu');
  menu.open = true;
  menu.ontoggle();
  await wait();
  const list = get('list');
  const event = { stopPropagation() {}, preventDefault() {} };
  assert.equal(get('summary').textContent, '3 não lidas');
  await list.children[0].children[1].onclick(event);
  assert.equal(menu.open, true);
  assert.equal(ui.state.redirect, undefined);
  assert.equal(list.childElementCount, 2);
  assert.equal(get('unread-label').textContent, 'Não lidas (2)');
  get('all').onclick();
  await wait();
  assert.equal(list.childElementCount, 3);
  assert.equal(list.children[0].childElementCount, 1);
  ui.state.fail = true;
  await list.children[1].children[0].onclick(event);
  assert.ok(ui.state.error);
  assert.equal(ui.state.redirect, undefined);
  assert.equal(get('count').textContent, 2);
  assert.equal(menu.open, true);
  ui.state.fail = false;
  await list.children[1].children[0].onclick(event);
  assert.equal(ui.state.redirect, '/incidentes?notificationEvent=102');
  assert.equal(get('count').textContent, 1);
  assert.equal(menu.open, false);
  menu.open = true;
  menu.ontoggle();
  await wait();
  await get('read').onclick();
  assert.equal(get('read').disabled, true);
  assert.equal(get('count').hidden, true);
  assert.equal(list.childElementCount, 0);
  assert.equal(get('status').children.at(-1).textContent, 'Você está em dia com suas notificações.');
});

