(() => {
  const configuration = document.querySelector('[data-equipment-refresh]');
  if (!configuration) return;
  const { equipmentRefresh: prefix, scanUrl: url, equipmentKind: kind } = configuration.dataset;
  const field = name => document.getElementById(prefix + '-' + name);
  const dialog = field('dialog');
  if (!dialog) return;

  const submit = field('submit');
  const close = field('close');
  const done = field('done');
  const progress = field('progress');
  const instruction = field('instruction');
  const events = field('events');
  const scroll = dialog.querySelector('.form-dialog-content');
  events.tabIndex = 0;
  const timeFormat = new Intl.DateTimeFormat('pt-BR', { timeStyle: 'medium' });
  const svgNamespace = 'http://www.w3.org/2000/svg';
  const icons = { running: 'refresh', success: 'check-circle', error: 'error', warning: 'error', cancelled: 'close' };
  let busy = false;
  let refreshed = false;
  let active;
  let pendingLog;
  let pendingKey;

  function settleLog(state) {
    if (!pendingLog) return;
    pendingLog.dataset.state = state === 'warning' ? 'error' : state;
    pendingLog.querySelector('use').setAttribute('href', '/icons.svg#' + icons[state]);
    pendingLog = null;
    pendingKey = null;
  }

  function addLog({ state, message, timestamp = new Date().toISOString(), progressKey }) {
    const follow = scroll.scrollHeight - scroll.scrollTop - scroll.clientHeight < 16;
    const row = document.createElement('li');
    row.dataset.state = state === 'warning' ? 'error' : state;
    if (state === 'running') {
      pendingLog = row;
      pendingKey = progressKey;
    }
    const time = document.createElement('time');
    time.dateTime = timestamp;
    time.textContent = timeFormat.format(new Date(timestamp));
    const text = document.createElement('span');
    text.textContent = message;
    const icon = document.createElementNS(svgNamespace, 'svg');
    icon.setAttribute('class', 'ui-icon modal-progress-step-icon');
    icon.setAttribute('viewBox', '0 0 24 24');
    icon.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS(svgNamespace, 'use');
    use.setAttribute('href', '/icons.svg#' + icons[state]);
    icon.append(use);
    row.append(icon, time, text);
    events.append(row);
    if (follow) scroll.scrollTop = scroll.scrollHeight;
  }

  function setBusy(value) {
    busy = value;
    close.disabled = value;
    done.disabled = Boolean(active?.cancelling);
    done.querySelector('use').setAttribute('href', '/icons.svg#' + (value ? 'stop' : 'close'));
    done.querySelector('span').textContent = value
      ? (done.disabled ? 'Cancelando…' : 'Cancelar')
      : 'Fechar';
    submit.disabled = value || refreshed;
    submit.classList.toggle('system-button-loading', value);
    submit.setAttribute('aria-busy', String(value));
  }

  function requestHeaders() {
    const headers = {};
    const csrf = document.querySelector('meta[name="_csrf"]')?.content;
    const csrfHeader = document.querySelector('meta[name="_csrf_header"]')?.content;
    if (csrf && csrfHeader) headers[csrfHeader] = csrf;
    return headers;
  }

  async function sendCancellation(operation) {
    try {
      const response = await fetch(`${url}/cancel?${operation.params}`, {
        method: 'POST',
        headers: requestHeaders(),
      });
      if (active !== operation || response.ok) return;
      if (response.status === 409 || response.status === 404) {
        addLog({ state: 'cancelled', message: 'A atualização já está finalizando. Aguardando o resultado.' });
        return;
      }
      throw new Error();
    } catch {
      if (active !== operation) return;
      operation.cancelling = false;
      addLog({ state: 'error', message: 'Não foi possível solicitar o cancelamento. Tente novamente.' });
      setBusy(true);
      done.focus({ preventScroll: true });
    }
  }

  close.addEventListener('click', () => dialog.close());
  done.addEventListener('click', () => {
    if (!busy) {
      dialog.close();
      return;
    }
    if (active.cancelling) return;
    active.cancelling = true;
    setBusy(true);
    events.focus({ preventScroll: true });
    if (active.ready) void sendCancellation(active);
  });
  dialog.addEventListener('cancel', event => {
    if (busy) event.preventDefault();
  });
  dialog.addEventListener('close', () => {
    if (refreshed) {
      window.location.reload();
      return;
    }
    instruction.hidden = false;
    progress.hidden = events.hidden = true;
    events.replaceChildren();
    scroll.scrollTop = 0;
  });

  field('form').addEventListener('submit', async event => {
    event.preventDefault();
    if (busy || refreshed) return;
    events.replaceChildren();
    pendingLog = null;
    pendingKey = null;
    const bytes = Array.from(crypto.getRandomValues(new Uint8Array(16)), value =>
      value.toString(16).padStart(2, '0')).join('');
    const token = bytes.replace(/^(........)(....)(....)(....)(............)$/, '$1-$2-$3-$4-$5');
    const operation = { params: new URLSearchParams({ token }), ready: false, cancelling: false };
    active = operation;
    instruction.hidden = true;
    progress.hidden = events.hidden = false;
    scroll.scrollTop = 0;
    setBusy(true);
    events.focus({ preventScroll: true });
    try {
      const response = await fetch(`${url}?${operation.params}`, {
        method: 'POST',
        headers: { ...requestHeaders(), Accept: 'application/x-ndjson' },
      });
      if (!response.ok || !response.headers.get('Content-Type')?.includes('application/x-ndjson') || !response.body) {
        throw new Error('Não foi possível iniciar a atualização ' + (kind === 'OLT' ? 'da OLT.' : 'do AP.'));
      }
      operation.ready = true;
      if (operation.cancelling) void sendCancellation(operation);
      let buffer = '';
      let confirmed = false;
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      try {
        while (!confirmed) {
          const { done, value } = await reader.read();
          if (done) break;
          const lines = (buffer + value).split('\n');
          buffer = lines.pop();
          for (const line of lines) {
            if (!line) continue;
            const log = JSON.parse(line);
            if (log.state === 'running' && log.progressKey && log.progressKey === pendingKey) {
              pendingLog.querySelector('span').textContent = log.message;
              continue;
            }
            // Keep a named progress step open across non-terminal warnings.
            if (log.state !== 'warning' || !pendingKey) {
              settleLog(log.state === 'running' ? 'success' : log.state);
            }
            addLog(log);
            if (['success', 'error', 'cancelled'].includes(log.state)) {
              confirmed = true;
              refreshed = log.state === 'success';
              break;
            }
          }
        }
      } finally {
        reader.releaseLock();
      }
      if (!confirmed) throw new Error('A conexão com a atualização foi interrompida antes da confirmação.');
    } catch (error) {
      settleLog('error');
      addLog({ state: 'error', message: error.message });
    } finally {
      active = null;
      setBusy(false);
      (refreshed ? done : submit).focus({ preventScroll: true });
    }
  });
})();
