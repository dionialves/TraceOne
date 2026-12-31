(() => {
  'use strict';
  const $ = (id) => document.getElementById('notice-' + id);
  const menu = $('menu');
  if (!menu) return;
  const levels = ['Não classificada', 'Informação', 'Atenção', 'Média', 'Alta', 'Desastre'];
  const form = $('form');
  const list = $('list');
  const endpoint = '/api/notifications';
  let latest = -1;
  let shownThrough = 0;
  let all = false;
  let version = 0;
  let audio;
  const dialog = $('dialog');
  let opening = 0;
  let saving = false;
  let preferenceRevision = 0;
  let unreadCount = 0;
  const stack = document.createElement('div');
  stack.id = 'notice-stack';
  stack.setAttribute('aria-live', 'polite');
  document.body.append(stack);

  function node(tag, text, className) {
    const element = document.createElement(tag);
    element.textContent = text;
    if (className) element.className = className;
    return element;
  }

  async function api(path, options) {
    const response = await fetch(endpoint + path, {
      cache: 'no-store', signal: AbortSignal.timeout(12000), ...options,
    });
    if (!response.ok) throw new Error('Falha na consulta de notificações');
    return response.status === 204 ? null : response.json();
  }

  // A user gesture unlocks Web Audio on browsers with autoplay restrictions.
  function unlock() {
    if (!window.AudioContext) return;
    audio ??= new AudioContext();
    if (audio.state === 'suspended') audio.resume().catch(() => {});
  }
  for (const event of ['pointerdown', 'keydown']) {
    document.addEventListener(event, unlock, { once: true, capture: true });
  }

  const recordings = new Set(['cristal', 'elo', 'gota', 'pulso', 'radar']);
  const buffers = new Map();

  async function loadRecording(sound) {
    const response = await fetch('/notification-sounds/' + sound + '.mp3', {
      signal: AbortSignal.timeout(5000),
    });
    if (!response.ok) throw new Error('Som indisponível');
    return audio.decodeAudioData(await response.arrayBuffer());
  }

  async function play({ sound, volume }, session = null) {
    if (sound === 'silent' || !volume || !window.AudioContext) return;
    audio ??= new AudioContext();
    if (audio.state !== 'running') return;
    if (recordings.has(sound)) {
      try {
        if (!buffers.has(sound)) buffers.set(sound, loadRecording(sound));
        const buffer = await buffers.get(sound);
        if (session && session !== preview) return;
        const source = audio.createBufferSource();
        const gain = audio.createGain();
        source.buffer = buffer;
        gain.gain.value = volume / 100;
        source.connect(gain).connect(audio.destination);
        trackSource(source, session);
        source.start();
        return;
      } catch (error) {
        buffers.delete(sound);
        if (session) throw error;
        sound = 'digital';
      }
    }
    const patterns = {
      digital: [[880, 0, 0.12], [1320, 0.15, 0.18]],
      soft: [[520, 0, 0.55]],
      urgent: [[1040, 0, 0.13], [1040, 0.18, 0.13], [1040, 0.36, 0.2]],
      signal: [[740, 0, 0.32]],
      bell: [[830, 0, 0.85], [1665, 0, 0.48], [2498, 0, 0.2]],
    };
    for (const [frequency, delay, duration] of patterns[sound]) {
      const oscillator = audio.createOscillator();
      const gain = audio.createGain();
      const start = audio.currentTime + delay;
      oscillator.frequency.value = frequency;
      oscillator.type = sound === 'urgent' ? 'triangle' : 'sine';
      gain.gain.setValueAtTime(0, start);
      gain.gain.linearRampToValueAtTime(volume * 0.0015, start + 0.01);
      gain.gain.exponentialRampToValueAtTime(0.0001, start + duration);
      oscillator.connect(gain).connect(audio.destination);
      trackSource(oscillator, session);
      oscillator.start(start);
      oscillator.stop(start + duration);
    }
  }

  const descriptions = [
    'Ocorrências sem severidade definida.',
    'Ocorrências de caráter informativo.',
    'Ocorrências que requerem acompanhamento.',
    'Problemas que podem afetar os serviços.',
    'Problemas que exigem atenção imediata.',
    'Ocorrências de criticidade máxima.',
  ];
  let preview = null;

  function previewLabel(button, playing) {
    button.replaceChildren();
    button.append(icon(playing ? 'stop' : 'play'), node('span', playing ? 'Parar' : 'Ouvir'));
  }

  function stopPreview() {
    const current = preview;
    if (!current) return;
    preview = null;
    for (const source of current.sources) source.stop();
    previewLabel(current.button, false);
  }

  function trackSource(source, session) {
    if (!session) return;
    session.sources.add(source);
    source.onended = () => {
      session.sources.delete(source);
      if (session === preview && !session.sources.size) stopPreview();
    };
  }

  async function togglePreview(button, settings) {
    const same = preview?.button === button;
    stopPreview();
    if (same || button.disabled) return;
    const session = { button, sources: new Set() };
    preview = session;
    previewLabel(button, true);
    $('feedback').textContent = '';
    try {
      unlock();
      if (audio) await audio.resume();
      if (preview !== session) return;
      if (audio?.state !== 'running') throw new Error('Áudio indisponível');
      await play(settings, session);
    } catch {
      if (session !== preview) return;
      stopPreview();
      $('feedback').textContent = 'Não foi possível reproduzir o som selecionado.';
    }
  }

  function soundRow(suffix, title) {
    const select = $('sound' + suffix);
    const range = $('range' + suffix);
    const button = $('test' + suffix);
    const row = $('row' + suffix);
    select.setAttribute('aria-label', 'Som — ' + title);
    range.setAttribute('aria-label', 'Volume — ' + title);
    previewLabel(button, false);
    const read = () => ({ sound: select.value, volume: Number(range.value) });
    button.onclick = () => togglePreview(button, read());
    return {
      row, read,
      fill(value) {
        select.value = value.sound;
        range.value = value.volume;
      },
      update(active) {
        const { sound, volume } = read();
        select.disabled = !active;
        range.disabled = !active || sound === 'silent';
        button.disabled = range.disabled || !volume;
        $('volume' + suffix).textContent = volume + '%';
        range.style.setProperty('--volume', volume + '%');
        const speaker = $('speaker' + suffix);
        speaker.replaceChildren();
        speaker.append(icon(volume && sound !== 'silent' ? 'volume-2' : 'volume-x'));
      },
    };
  }

  function setup(p) {
    $('levels').replaceChildren();
    const single = $('default');
    const individual = $('individual');
    individual.checked = p.soundMode === 'PER_SEVERITY';
    single.checked = !individual.checked;
    const standard = soundRow('', 'Padrão');
    standard.fill(p);
    const overrides = { ...p.severitySounds };
    const rows = levels.map((name, index) => {
      const label = node('label', '');
      const input = document.createElement('input');
      input.type = 'checkbox';
      input.name = 'level';
      input.value = index;
      input.checked = p.levels.includes(index);
      label.dataset.severity = index;
      label.title = descriptions[index];
      label.append(input, node('span', name));
      $('levels').append(label);
      const controls = soundRow('-' + index, name);
      const caption = $('name-' + index);
      caption.textContent = name;
      caption.dataset.severity = index;
      return { input, controls };
    });

    function update() {
      stopPreview();
      standard.update(single.checked);
      rows.forEach(({ input, controls }, index) => {
        controls.row.hidden = !input.checked;
        if (input.checked && individual.checked && !overrides[index]) {
          overrides[index] = standard.read();
        }
        controls.fill(overrides[index] ?? standard.read());
        controls.update(individual.checked && input.checked);
      });
    }
    form.oninput = (event) => {
      for (const [index, { controls }] of rows.entries()) {
        if (event.target === $('sound-' + index) || event.target === $('range-' + index)) {
          overrides[index] = controls.read();
        }
      }
      update();
    };
    form.onsubmit = async (event) => {
      event.preventDefault();
      if (saving || $('fields').disabled) return;
      stopPreview();
      const selected = rows.flatMap(({ input }, index) => input.checked ? [index] : []);
      const prefs = {
        enabled: true, levels: selected, ...standard.read(),
        soundMode: individual.checked ? 'PER_SEVERITY' : 'DEFAULT', severitySounds: overrides,
      };
      const valid = (value) => value && (recordings.has(value.sound) ||
        ['digital', 'soft', 'urgent', 'signal', 'bell', 'silent'].includes(value.sound))
        && Number.isInteger(value.volume) && value.volume >= 0 && value.volume <= 100;
      if (!valid(prefs) || !Object.values(overrides).every(valid) || single.checked === individual.checked
          || (individual.checked && !selected.every((index) => valid(overrides[index])))) {
        $('feedback').textContent = 'Confira os sons selecionados e os volumes de 0 a 100%.';
        return;
      }
      const button = $('save');
      saving = true;
      $('fields').disabled = $('cancel').disabled = $('close').disabled = true;
      button.classList.add('system-button-loading');
      button.setAttribute('aria-busy', 'true');
      button.disabled = true;
      try {
        await api('/settings', {
          method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(prefs),
        });
        preferenceRevision++;
        if (!selected.length) stack.replaceChildren();
        dialog.close();
        window.notify('Preferências de notificação salvas.');
      } catch {
        $('feedback').textContent = 'Não foi possível salvar. Tente novamente.';
      } finally {
        saving = false;
        $('fields').disabled = $('cancel').disabled = $('close').disabled = false;
        button.disabled = false;
        button.classList.remove('system-button-loading');
        button.removeAttribute('aria-busy');
      }
    };
    $('fields').disabled = $('save').disabled = false;
    $('feedback').textContent = '';
    update();
    $('fields').hidden = false;
    rows[0].input.focus();
  }

  if (form) {
    $('configure').onclick = async () => {
      const request = ++opening;
      menu.open = false;
      $('bell').focus();
      $('fields').disabled = $('save').disabled = true;
      $('fields').hidden = true;
      $('feedback').textContent = 'Carregando preferências…';
      dialog.showModal();
      try {
        const data = await api('?summary=true&after=-1');
        if (!dialog.open || request !== opening) return;
        setup(data.preferences);
      } catch {
        if (dialog.open && request === opening) {
          $('feedback').textContent = 'Não foi possível carregar as preferências. Feche e tente novamente.';
        }
      }
    };
    $('close').title = 'Fechar';
    $('cancel').onclick = $('close').onclick = () => {
      stopPreview();
      dialog.close();
    };
    dialog.addEventListener('cancel', (event) => {
      if (saving) event.preventDefault();
    });
    dialog.addEventListener('close', () => {
      stopPreview();
      $('bell').focus();
    });
  }

  function badge(data) {
    unreadCount = data.unread;
    $('count').hidden = !data.unread;
    $('count').textContent = data.unread > 99 ? '99+' : data.unread;
    $('bell').setAttribute('aria-label', 'Notificações, ' + data.unread + ' não lidas');
    $('summary').textContent = data.unread === 1 ? '1 não lida' : data.unread + ' não lidas';
    $('unread-label').textContent = 'Não lidas (' + data.unread + ')';
    $('read').disabled = !data.unread || !shownThrough;
  }

  async function mark(id, every = false) {
    try {
      const counts = await api('/' + id + '/read?all=' + every, { method: 'POST' });
      ++version;
      badge(counts);
      return true;
    } catch {
      window.notify('Não foi possível marcar como lida.', 'error');
      return false;
    }
  }

  function icon(name) {
    const ns = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(ns, 'svg');
    const use = document.createElementNS(ns, 'use');
    svg.setAttribute('class', 'ui-icon');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    use.setAttribute('href', '/icons.svg#' + name);
    svg.append(use);
    return svg;
  }

  function setTime(time) {
    const minutes = Math.floor((Date.now() - Number(time.dataset.at)) / 60000);
    const days = Math.floor(minutes / 1440);
    time.textContent = minutes < 1 ? 'Agora' : minutes < 60 ? minutes + ' min'
      : minutes < 1440 ? Math.floor(minutes / 60) + ' h' : days === 1 ? '1 dia' : days + ' dias';
  }

  function card(item, toast) {
    const box = node('article', '', 'notice-item');
    box.dataset.severity = item.severity;
    box.dataset.read = String(Boolean(item.read));
    const link = node(item.eventId ? 'a' : 'div', '', 'notice-content');
    const symbol = node('span', '', 'notice-symbol');
    symbol.append(icon(['help', 'info', 'alert', 'alert', 'circle-alert', 'octagon-alert'][item.severity]));
    const details = node('span', '', 'notice-details');
    details.append(node('span', levels[item.severity], 'notice-level'), node('strong', item.title),
      node('span', item.hosts, 'notice-host'));
    const time = node('time', '');
    const received = item.receivedAt ?? item.openedAt;
    time.dataset.at = received;
    time.dateTime = new Date(received).toISOString();
    time.title = new Date(received).toLocaleString('pt-BR', { timeZone: 'America/Sao_Paulo' });
    setTime(time);
    link.append(symbol, details, time);
    box.append(link);
    if (item.eventId) {
      link.href = '/incidentes?notificationEvent=' + encodeURIComponent(item.eventId);
      link.onclick = async (event) => {
        event.preventDefault();
        if (!item.read && !(await mark(item.id))) return;
        menu.open = false;
        location.assign(link.href);
      };
    }
    if (toast || !item.read) {
      const action = node('button', '', 'system-button system-button-icon-only system-button-quiet');
      action.type = 'button';
      action.title = toast ? 'Fechar notificação' : 'Marcar como lida';
      action.setAttribute('aria-label', action.title);
      action.append(icon(toast ? 'close' : 'mail'));
      action.onclick = async (event) => {
        event.stopPropagation();
        if (toast) return box.remove();
        action.disabled = true;
        if (await mark(item.id)) await load();
        action.disabled = false;
      };
      box.append(action);
    }
    return box;
  }

  async function load(more = false) {
    const request = ++version;
    const before = more ? '&before=' + list.dataset.before : '';
    $('more').disabled = true;
    $('status').textContent = 'Carregando…';
    try {
      const data = await api('?all=' + all + before);
      if (request !== version) return;
      shownThrough = data.latest;
      badge(data);
      if (!more) {
        list.replaceChildren();
        $('scroll').scrollTop = 0;
      }
      for (const item of data.items) list.append(card(item, false));
      list.dataset.before = data.items.at(-1)?.id || '';
      $('more').hidden = data.items.length < 20;
      $('status').textContent = '';
      if (!list.childElementCount) {
        $('status').append(icon('check-circle'), node('span', all
          ? 'Nenhuma notificação.' : 'Você está em dia com suas notificações.'));
      }
    } catch {
      if (request === version) $('status').textContent = 'Falha ao carregar. Reabra para tentar novamente.';
    } finally {
      if (request === version) $('more').disabled = false;
    }
  }
  function select(value) {
    all = value;
    $('all').setAttribute('aria-pressed', String(all));
    $('unread').setAttribute('aria-pressed', String(!all));
    load();
  }
  menu.ontoggle = () => {
    if (menu.open) select(false);
    else ++version;
  };
  $('all').onclick = () => select(true);
  $('unread').onclick = () => select(false);
  $('more').onclick = () => load(true);
  $('read').onclick = async () => {
    $('read').disabled = true;
    if (await mark(shownThrough, true)) await load();
    else $('read').disabled = !unreadCount;
  };

  function show(box) {
    while (stack.childElementCount >= 3) stack.firstElementChild.remove();
    stack.append(box);
    let remaining = 6000;
    let timer;
    let start;
    function resume() {
      if (timer || box.matches(':hover, :focus-within')) return;
      start = performance.now();
      timer = setTimeout(() => box.remove(), remaining);
    }
    function pause() {
      if (!timer) return;
      clearTimeout(timer);
      timer = null;
      remaining -= performance.now() - start;
    }
    box.onmouseenter = pause;
    box.addEventListener('focusin', pause);
    box.onmouseleave = resume;
    box.addEventListener('focusout', () => queueMicrotask(resume));
    resume();
  }

  function deliver(data) {
    const key = 'traceone:notifications:' + data.user;
    function display() {
      let previous = latest;
      try {
        previous = Math.max(previous, Number(localStorage.getItem(key) || 0));
        localStorage.setItem(key, String(Math.max(previous, data.latest)));
      } catch { /* Storage unavailable in private browsing. */ }
      const fresh = data.items.filter((item) => item.id > previous
        && data.preferences.levels.includes(item.severity));
      if (!fresh.length) return;
      if (fresh.length + stack.childElementCount > 3) {
        stack.replaceChildren();
        const group = node('article', '', 'notice-item');
        const open = node('button', 'Ver notificações', 'system-button');
        open.onclick = () => {
          group.remove();
          menu.open = true;
          $('bell').focus();
        };
        group.append(node('strong', 'Vários incidentes novos'), open);
        show(group);
      } else {
        for (const item of fresh) show(card(item, true));
      }
      // Preserve a single audible alert for a burst, prioritizing the highest audible severity.
      const settings = fresh.slice().sort((a, b) => b.severity - a.severity)
        .map((item) => data.preferences.soundMode === 'PER_SEVERITY'
          ? data.preferences.severitySounds?.[item.severity] : data.preferences)
        .find((value) => value?.volume && value.sound !== 'silent');
      if (!settings) return;
      if (audio?.state !== 'running' && window.AudioContext) {
        const activate = node('button', 'Ativar som neste navegador', 'system-button');
        activate.onclick = async () => {
          unlock();
          await audio.resume();
          play(settings).catch(() => {});
          activate.remove();
        };
        stack.lastElementChild.append(activate);
      } else {
        play(settings).catch(() => {});
      }
    }
    return navigator.locks ? navigator.locks.request(key, display) : display();
  }

  async function poll() {
    const startVersion = version;
    const revision = preferenceRevision;
    try {
      const data = await api('?summary=true&after=' + latest);
      if (revision !== preferenceRevision) return;
      const changed = data.latest !== latest || data.unread !== unreadCount;
      if (startVersion === version) {
        badge(data);
        if (changed && menu.open) load();
        else if (menu.open) list.querySelectorAll('time').forEach(setTime);
      }
      if (data.items.length) await deliver(data);
      latest = data.latest;
      $('bell').title = 'Notificações';
    } catch {
      $('bell').title = 'Notificações desatualizadas. Tentando reconectar…';
    } finally {
      setTimeout(poll, 10000);
    }
  }
  poll();
})();
