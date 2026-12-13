(() => {
  const byId = id => document.getElementById(id);
  const trigger = document.querySelector('[data-client-login]');
  if (!trigger) return;
  const dialog = byId(trigger.getAttribute('aria-controls'));
  const element = suffix => byId(dialog.id.replace(/-dialog$/, '-' + suffix));

  const form = element('form');
  const input = element('value');
  const submit = element('submit');
  const close = element('close');
  const cancel = element('cancel');
  const progress = element('progress');
  const status = element('status');
  const events = element('events');
  const icons = { running: 'refresh', success: 'check-circle', error: 'error' };
  const labels = {
    running: 'Vínculo em andamento',
    success: 'Login vinculado',
    error: 'Login não vinculado',
  };
  const timeFormat = new Intl.DateTimeFormat('pt-BR', { timeStyle: 'medium' });
  const svgNamespace = 'http://www.w3.org/2000/svg';
  let busy = false;
  let linked = false;
  const canCancel = dialog.id === 'fiber-login-dialog';
  let activeRequest;
  let cancelling = false;
  form.method = 'post';

  function setBusy(value) {
    busy = value;
    input.disabled = close.disabled = value;
    cancel.disabled = value && (!canCancel || cancelling);
    cancel.querySelector('span').textContent = value && canCancel ? 'Cancelar' : 'Fechar';
    submit.disabled = value || linked;
    submit.classList.toggle('system-button-loading', value);
    if (value) submit.setAttribute('aria-busy', 'true');
    else submit.removeAttribute('aria-busy');
  }

  function setTime(element, timestamp) {
    element.dateTime = timestamp;
    element.textContent = timeFormat.format(new Date(timestamp));
  }

  function render({ state, message, timestamp }) {
    const previous = events.lastElementChild;
    if (previous?.dataset.state === 'running') {
      previous.dataset.state = state === 'error' ? 'error' : 'success';
      previous.querySelector('use').setAttribute('href', '/icons.svg#' + (
        state === 'error' ? 'error' : 'check'
      ));
    }
    status.hidden = events.hidden = false;
    status.dataset.state = state;
    status.querySelector('strong').textContent = labels[state];
    status.querySelector('use').setAttribute('href', '/icons.svg#' + icons[state]);
    setTime(status.querySelector('time'), timestamp);

    const row = document.createElement('li');
    row.dataset.state = state;
    const icon = document.createElementNS(svgNamespace, 'svg');
    icon.setAttribute('class', 'ui-icon modal-progress-step-icon');
    icon.setAttribute('viewBox', '0 0 24 24');
    icon.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS(svgNamespace, 'use');
    use.setAttribute('href', '/icons.svg#' + icons[state]);
    icon.append(use);
    const time = document.createElement('time');
    setTime(time, timestamp);
    const text = document.createElement('span');
    text.textContent = message;
    row.append(icon, time, text);
    events.append(row);
  }

  trigger.addEventListener('click', () => {
    linked = false;
    form.reset();
    input.value = trigger.dataset.currentLogin || '';
    element('dialog-title').textContent = input.value ? 'Alterar login' : 'Vincular login';
    progress.hidden = status.hidden = events.hidden = true;
    events.replaceChildren();
    setBusy(false);
    dialog.showModal();
    input.focus();
    input.select();
  });
  function requestHeaders() {
    const token = document.querySelector('meta[name="_csrf"]')?.content;
    const header = document.querySelector('meta[name="_csrf_header"]')?.content;
    return token && header ? { [header]: token } : {};
  }

  async function sendCancellation(request) {
    try {
      const response = await fetch(request.url + '/cancel', {
        headers: requestHeaders(),
        method: 'POST',
        body: new URLSearchParams({ token: request.token }),
      });
      if (!response.ok && response.status !== 404) throw new Error('Não foi possível solicitar o cancelamento.');
    } catch (error) {
      if (activeRequest !== request) return;
      cancelling = false;
      setBusy(true);
      render({ state: 'error', message: error.message, timestamp: new Date().toISOString() });
    }
  }

  close.addEventListener('click', () => dialog.close());
  cancel.addEventListener('click', () => {
    if (!busy) dialog.close();
    else if (canCancel && !cancelling) {
      cancelling = true;
      setBusy(true);
      if (activeRequest?.ready) void sendCancellation(activeRequest);
    }
  });
  dialog.addEventListener('cancel', event => {
    if (busy) event.preventDefault();
  });
  dialog.addEventListener('close', () => {
    (trigger.hidden ? byId(trigger.dataset.returnFocus) : trigger).focus();
  });

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy || linked) return;
    const login = input.value.trim();
    if (!login) {
      input.value = '';
      input.reportValidity();
      return;
    }
    events.replaceChildren();
    progress.hidden = false;
    setBusy(true);
    render({ state: 'running', message: 'Iniciando a validação do login.', timestamp: new Date().toISOString() });
    try {
      const body = new URLSearchParams({ login });
      const url = trigger.dataset.loginUrl;
      if (canCancel) {
        const bytes = Array.from(crypto.getRandomValues(new Uint8Array(16)), value =>
          value.toString(16).padStart(2, '0')).join('');
        const token = bytes.replace(/^(........)(....)(....)(....)(............)$/, '$1-$2-$3-$4-$5');
        activeRequest = { url, token };
        body.set('token', token);
      }
      const response = await fetch(url, { headers: requestHeaders(), method: 'POST', body });
      if (activeRequest) {
        activeRequest.ready = true;
        if (cancelling) void sendCancellation(activeRequest);
      }
      if (!response.ok || !response.body) {
        const error = await response.json().catch(() => ({}));
        throw new Error(error.message || 'Não foi possível iniciar o vínculo.');
      }
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      let buffer = '';
      try {
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          const lines = (buffer + value).split('\n');
          buffer = lines.pop();
          for (const line of lines) {
            const step = JSON.parse(line);
            render(step);
            if (step.state === 'error') return;
            if (step.state === 'success') {
              linked = true;
              trigger.dispatchEvent(new CustomEvent('client-login-linked', { detail: { login } }));
              return;
            }
          }
        }
        throw new Error('O resultado do vínculo não foi confirmado. Atualize a lista antes de tentar novamente.');
      } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
      }
    } catch (error) {
      render({ state: 'error', message: error.message, timestamp: new Date().toISOString() });
    } finally {
      activeRequest = undefined;
      cancelling = false;
      setBusy(false);
    }
  });
})();
