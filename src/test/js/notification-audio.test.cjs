const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const assert = require('node:assert/strict');
const { tab, wait } = require('./notification-fixture.cjs');

test('preview and incoming alerts use the same bundled recordings', async () => {
  const ui = await tab();
  await ui.elements['notice-configure'].onclick();
  for (const sound of ['cristal', 'elo', 'gota', 'pulso', 'radar']) {
    const url = '/notification-sounds/' + sound + '.mp3';
    assert.ok(fs.statSync(path.join(__dirname, '../../main/resources/static', url)).size > 0);
    ui.elements['notice-form'].elements.sound.value = sound;
    await ui.elements['notice-test'].onclick();
    assert.equal(ui.state.played, url);
    await ui.elements['notice-test'].onclick();
    ui.state.played = null;
    ui.state.preferences.sound = sound;
    ui.stack.replaceChildren();
    await ui.receive(1);
    await wait();
    assert.equal(ui.state.played, url);
  }
});

test('a failed audio preview can be retried', async () => {
  const ui = await tab();
  await ui.elements['notice-configure'].onclick();
  ui.elements['notice-form'].elements.sound.value = 'cristal';
  ui.state.audioFail = true;
  await ui.elements['notice-test'].onclick();
  assert.match(ui.elements['notice-feedback'].textContent, /Não foi possível/);
  ui.state.audioFail = false;
  await ui.elements['notice-test'].onclick();
  assert.equal(ui.sounds(), 1);
});

test('preview stops on another preview, manual stop, mode change and close', async () => {
  const ui = await tab();
  const get = (name) => ui.elements['notice-' + name];
  Object.assign(ui.state.preferences, { sound: 'elo', soundMode: 'PER_SEVERITY' });
  await get('configure').onclick();
  await get('test-4').onclick();
  await get('test-5').onclick();
  assert.equal(ui.state.stops, 1);
  await get('test-5').onclick();
  assert.equal(ui.state.stops, 2);
  await get('test-4').onclick();
  get('default').checked = true;
  get('individual').checked = false;
  get('form').oninput({ target: get('default') });
  assert.equal(ui.state.stops, 3);
  await get('test').onclick();
  ui.state.source.onended();
  await get('test').onclick();
  get('close').onclick();
  assert.equal(ui.state.stops, 4);
});

test('selected severity resolves volume, muted alerts remain visible and unselected events are ignored', async () => {
  const ui = await tab();
  Object.assign(ui.state.preferences, {
    soundMode: 'PER_SEVERITY', severitySounds: {
      4: { sound: 'pulso', volume: 0 }, 5: { sound: 'radar', volume: 35 },
    },
  });
  await ui.receive(1, 3);
  assert.equal(ui.stack.childElementCount, 0);
  await ui.receive(1, 4);
  assert.equal(ui.stack.childElementCount, 1);
  assert.equal(ui.sounds(), 0);
  await ui.receive(1, 5);
  await wait();
  assert.equal(ui.state.played, '/notification-sounds/radar.mp3');
  assert.equal(ui.state.volume, 0.35);
  ui.state.preferences.levels = [];
  await ui.receive(1, 5);
  assert.equal(ui.stack.childElementCount, 2);
  assert.equal(ui.sounds(), 1);
});

test('recording failure does not suppress a visual alert', async () => {
  const ui = await tab();
  ui.state.audioFail = true;
  ui.state.preferences.sound = 'gota';
  await ui.receive(1);
  assert.equal(ui.stack.childElementCount, 1);
});
