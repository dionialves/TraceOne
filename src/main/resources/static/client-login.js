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
  const cancelLabel = element('cancel-label');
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
  form.method = 'post';

  function setBusy(value) {
    busy = value;
    input.disabled = close.disabled = cancel.disabled = value;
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
    cancelLabel.textContent = 'Cancelar';
    setBusy(false);
    dialog.showModal();
    input.focus();
    input.select();
  });
  for (const button of [close, cancel]) button.addEventListener('click', () => dialog.close());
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
      const headers = {};
      const token = document.querySelector('meta[name="_csrf"]')?.content;
      const header = document.querySelector('meta[name="_csrf_header"]')?.content;
      if (token && header) headers[header] = token;
      const response = await fetch(trigger.dataset.loginUrl, {
        headers,
        method: 'POST',
        body: new URLSearchParams({ login }),
      });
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
              cancelLabel.textContent = 'Fechar';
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
      setBusy(false);
    }
  });
})();
