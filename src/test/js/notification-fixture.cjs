const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const script = fs.readFileSync(path.join(__dirname, '../../main/resources/static/notifications.js'), 'utf8');
const wait = () => new Promise((resolve) => setImmediate(resolve));

class Element {
  children = [];
  style = { setProperty() {} };
  classList = { add() {}, remove() {} };
  focus() {}
  showModal() { this.open = true; }
  close() { this.open = false; this.onclose?.(); }
  removeAttribute(key) { delete this[key]; }
  dataset = {};
  get childElementCount() { return this.children.length; }
  append(...items) {
    this.children.push(...items);
    for (const item of items) item.parent = this;
  }
  remove() { this.parent.children = this.parent.children.filter((item) => item !== this); }
  replaceChildren() { this.children = []; }
  setAttribute(key, value) { this[key] = value; }
  addEventListener(key, fn) { this['on' + key] = fn; }
  matches() { return false; }
}

async function tab(storage = new Map()) {
  const elements = {};
  const body = new Element();
  const timers = new Map();
  const state = {
    user: 1, latest: 0, unread: 0, items: [],
    preferences: { enabled: true, levels: [4, 5], sound: 'signal', volume: 70 },
  };
  let sounds = 0;
  class AudioContext {
    state = 'running';
    async resume() {}
    currentTime = 0;
    destination = {};
    async decodeAudioData(bytes) { return bytes; }
    createBufferSource() {
      return {
        connect(gain) { state.volume = gain.gain.value; return gain; },
        start() { state.played = this.buffer; state.source = this; sounds++; },
        stop() { state.stops = (state.stops || 0) + 1; },
      };
    }
    createOscillator() {
      return { frequency: {}, connect: (gain) => gain, start() { sounds++; }, stop() {} };
    }
    createGain() {
      return { connect() {}, gain: {
        setValueAtTime() {}, linearRampToValueAtTime() {}, exponentialRampToValueAtTime() {},
      } };
    }
  }
  const document = {
    body,
    createElement: () => new Element(),
    createElementNS: () => new Element(),
    getElementById: (id) => (elements[id] ??= new Element()),
    addEventListener(type, fn) { if (type === 'pointerdown') fn(); },
  };
  document.getElementById('notice-form').elements = {
    sound: document.getElementById('notice-sound'), volume: document.getElementById('notice-range'),
  };
  vm.runInNewContext(script, {
    location: { assign(url) { state.redirect = url; } },
    window: { AudioContext, notify(message) { state.error = message; } }, AudioContext, document, AbortSignal, performance,
    localStorage: { getItem: (k) => storage.get(k), setItem: (k, v) => storage.set(k, v) },
    navigator: { locks: { request: (_, fn) => fn() } },
    setTimeout(fn, delay) { timers.set(delay, fn); return delay; },
    clearTimeout(id) { timers.delete(id); },
    fetch: async (url, options) => {
      if (url.startsWith('/notification-sounds/')) {
        return { ok: !state.audioFail, arrayBuffer: async () => url };
      }
      if (state.loadFail && url.includes('summary=true')) return { ok: false };
      if (options.method === 'PUT') {
        if (state.saveFail) return { ok: false };
        state.preferences = JSON.parse(options.body);
        return { ok: true, status: 204 };
      }
      if (options.method === 'POST') {
        if (state.fail) return { ok: false };
        const id = Number(url.split('/')[3]);
        for (const item of state.items) {
          if (!item.read && (item.id === id || url.endsWith('all=true'))) {
            item.read = true;
            state.unread--;
          }
        }
      }
      const data = structuredClone({ ...state, source: undefined });
      if (!url.includes('all=true')) data.items = data.items.filter((item) => !item.read);
      return { ok: true, json: async () => data };
    },
  });
  await wait();
  return {
    stack: body.children[0], elements, timers, sounds: () => sounds, state,
    async receive(count, severity = 4) {
      state.items = Array.from({ length: count }, () => ({
        id: ++state.latest, eventId: String(100 + state.latest), title: '<b>Link</b>', severity, hosts: 'POP', openedAt: Date.now(),
      }));
      state.unread += count;
      await timers.get(10000)();
    },
  };
}

module.exports = { tab, wait };
