(() => {
  const field = name => document.getElementById('fiber-operation-' + name);
  const dialog = field('dialog');
  if (!dialog) return;

  const close = field('close');
  const cancel = field('cancel');
  const submit = field('submit');
  const progress = field('progress');
  const events = field('events');
  const authorization = field('authorization');
  const authorizationInputs = [...authorization.querySelectorAll('input')];
  const timeFormat = new Intl.DateTimeFormat('pt-BR', { timeStyle: 'medium' });
  let trigger;
  let action;
  let targets;
  let batch = false;
  let preview = [];
  let eligible = 0;
  let previewRequest;
  let busy = false;
  let completed = false;
  let refresh = false;
  let cancelling = false;
  let activeRequest;
  let pendingLog;
  const icons = { running: 'refresh', success: 'check-circle', error: 'error' };

  function settleLog(state) {
    if (!pendingLog) return;
    pendingLog.dataset.state = state;
    pendingLog.querySelector('use').setAttribute('href', '/icons.svg#' + icons[state]);
    pendingLog = null;
  }

  function addLog(state, message, timestamp = new Date().toISOString()) {
    settleLog(state === 'error' ? 'error' : 'success');
    if (message == null) return;
    progress.hidden = events.hidden = false;
    const row = document.createElement('li');
    row.dataset.state = state;
    const time = document.createElement('time');
    time.dateTime = timestamp;
    time.textContent = timeFormat.format(new Date(timestamp));
    const text = document.createElement('span');
    text.textContent = message;
    const namespace = 'http://www.w3.org/2000/svg';
    const icon = document.createElementNS(namespace, 'svg');
    icon.setAttribute('class', 'ui-icon modal-progress-step-icon');
    icon.setAttribute('viewBox', '0 0 24 24');
    icon.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS(namespace, 'use');
    use.setAttribute('href', '/icons.svg#' + icons[state]);
    icon.append(use);
    row.append(icon, time, text);
    const follow = !batch || events.scrollHeight - events.scrollTop - events.clientHeight < 16;
    events.append(row);
    if (state === 'running') pendingLog = row;
    if (follow) events.scrollTop = events.scrollHeight;
  }

  function updateCount(done) {
    if (batch) {
      field('count').textContent = `${done} de ${eligible}`;
      field('meter').max = eligible;
      field('meter').value = done;
      return;
    }
    field('count').textContent = `${done}/${targets.length} ONUs`;
    field('meter').max = targets.length;
    field('meter').value = done;
  }

  function setBusy(value) {
    busy = value;
    close.disabled = value;
    cancel.disabled = cancelling;
    cancel.querySelector('span').textContent = value ? 'Cancelar' : 'Fechar';
    submit.disabled = submit.hidden || value || completed || (batch && !eligible);
    for (const input of authorizationInputs) {
      input.disabled = action !== 'authorize' || input.parentElement.hidden || value || completed;
    }
    submit.classList.toggle('system-button-loading', value);
    submit.setAttribute('aria-busy', String(value));
  }

  function makeTarget(id, { fiberOlt, fiberPosition, fiberIdentifier, fiberManufacturer }) {
    const fields = [
      ['OLT', fiberOlt],
      ['PON / Número', fiberPosition],
      ['Login / MAC', fiberIdentifier],
    ];
    return { id, fields, manufacturer: fiberManufacturer?.toLowerCase() };
  }

  function renderTargets(entries) {
    field('targets').replaceChildren(...entries.map(target => {
      const item = document.createElement('li');
      const details = document.createElement('dl');
      details.className = 'client-dialog-summary';
      for (const [label, value] of target.fields) {
        const field = document.createElement('div');
        const term = document.createElement('dt');
        const description = document.createElement('dd');
        term.textContent = label;
        description.textContent = value;
        field.append(term, description);
        details.append(field);
      }
      item.append(details);
      return item;
    }));
  }

  for (const button of document.querySelectorAll('[data-fiber-operation]')) {
    button.addEventListener('click', () => {
      trigger = button;
      action = button.dataset.fiberOperation;
      const rename = action === 'description';
      targets = button.id === 'fiber-batch-description'
        ? [...document.querySelectorAll('#fiber-rows input[name="onu"]:checked:not(:disabled)')]
          .map(box => makeTarget(box.value, box.closest('tr').dataset))
        : [makeTarget(button.dataset.fiberId, button.dataset)];
      if (!targets[0]?.id) return;

      const unsupported = rename && targets.every(target => target.manufacturer === 'digistar');
      batch = rename && targets.length > 1 && !unsupported;
      eligible = 0;
      preview = [];
      dialog.classList.toggle('fiber-description-batch', batch);
      dialog.classList.remove('fiber-description-executing');
      field('confirmation').hidden = !batch;
      field('progress-label').hidden = !batch;
      if (batch) events.tabIndex = 0;
      else events.removeAttribute('tabindex');
      field('meter').setAttribute('aria-labelledby', batch
        ? 'fiber-operation-progress-label fiber-operation-count' : 'fiber-operation-count');
      submit.hidden = unsupported;
      submit.querySelector('svg').toggleAttribute('hidden', batch);
      cancel.querySelector('svg').toggleAttribute('hidden', batch);
      completed = refresh = cancelling = false;
      pendingLog = null;
      progress.hidden = events.hidden = true;
      events.replaceChildren();
      const authorize = action === 'authorize';
      dialog.classList.toggle('fiber-operation-card-first', !rename);
      field('dialog-title').textContent = {
        authorize: 'Autorizar ONU',
        description: batch ? 'Ajustar descrição em massa' : 'Ajustar descrição',
        unregister: 'Descadastrar ONU',
      }[action];
      field('summary').hidden = !rename || batch;
      field('summary').textContent = unsupported
        ? 'O ajuste de descrição não é suportado pela Digistar.'
        : 'A descrição na OLT será ajustada conforme o login vinculado.';
      if (authorize) {
        const manufacturer = button.dataset.fiberManufacturer?.toLowerCase();
        const epon = manufacturer === 'v-solution';
        const digistar = manufacturer === 'digistar';
        const input = (key) => authorizationInputs.find((item) => item.name === key);
        input('name').parentElement.hidden = digistar;
        input('mac').maxLength = digistar ? 64 : 32;
        input('name').maxLength = epon ? 16 : 64;
        input('mac').labels[0].textContent = epon ? 'MAC:' : 'MAC / Serial GPON:';
        input('pon').placeholder = digistar ? '1' : epon ? '0/1' : '1/1/1';
        input('pon').pattern = digistar ? '[0-9]{1,3}' : epon ? '[0-9]{1,3}/[0-9]{1,3}' : '[0-9]{1,3}/[0-9]{1,3}/[0-9]{1,3}';
        input('number').parentElement.hidden = epon;
        input('number').min = digistar ? 1 : 0;
        input('number').max = digistar ? 128 : 9999;
        input('servicePort').parentElement.hidden = epon || digistar;
        input('gemPort').parentElement.hidden = !digistar;
        field('selected-olt').textContent = [button.dataset.fiberOlt, button.dataset.fiberManufacturer]
          .filter(Boolean).join(' · ');
      }
      submit.querySelector('span').textContent = authorize ? 'Autorizar' : 'Confirmar';
      authorization.hidden = !authorize;
      for (const input of authorizationInputs) {
        input.value = authorize
          ? button.dataset['fiber' + input.name[0].toUpperCase() + input.name.slice(1)] ?? ''
          : '';
      }
      field('counter').hidden = true;
      if (!batch) updateCount(0);
      field('targets').hidden = authorize || batch || unsupported;
      renderTargets(batch || unsupported ? [] : targets);
      setBusy(false);
      dialog.showModal();
      if (batch) loadPreview();
      (authorize ? authorizationInputs.find(input => !input.disabled) : cancel).focus();
    });
  }

  function requestHeaders() {
    const headers = {};
    const token = document.querySelector('meta[name="_csrf"]')?.content;
    const header = document.querySelector('meta[name="_csrf_header"]')?.content;
    if (token && header) headers[header] = token;
    return headers;
  }

  function batchRequest(endpoint, data, signal) {
    return fetch(`/api/clients/fiber/description-batch/${endpoint}`, {
      method: 'POST',
      headers: { ...requestHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify(data),
      signal,
    });
  }

  async function loadPreview() {
    const request = new AbortController();
    previewRequest = request;
    const selection = field('selection');
    const rows = field('preview-rows');
    rows.replaceChildren();
    selection.textContent = `ONUs selecionadas: ${targets.length}. Carregando…`;
    try {
      const response = await batchRequest('preview', targets.map(target => target.id), request.signal);
      if (!response.ok) throw new Error('Não foi possível conferir as ONUs selecionadas.');
      const entries = await response.json();
      if (request.signal.aborted) return;
      preview = entries;
      eligible = entries.filter(row => !row.reason).length;
      selection.textContent = `ONUs selecionadas: ${entries.length}`;
      if (eligible !== entries.length) selection.textContent += ` · ONUs a processar: ${eligible}`;
      for (const entry of entries) {
        const row = rows.insertRow();
        for (const value of [entry.olt, entry.position, entry.current, entry.description]) {
          row.insertCell().textContent = value?.trim() || '—';
        }
        const description = row.lastElementChild;
        description.classList.add('fiber-description-preview-new');
        if (entry.reason) {
          const reason = document.createElement('small');
          reason.textContent = entry.reason;
          description.append(reason);
        }
      }
      if (!busy) setBusy(false);
    } catch (error) {
      if (!request.signal.aborted) selection.textContent = error.message;
    }
  }

  async function runBatch() {
    field('confirmation').hidden = true;
    field('counter').hidden = false;
    progress.hidden = events.hidden = false;
    dialog.classList.add('fiber-description-executing');
    events.replaceChildren();
    pendingLog = null;
    updateCount(0);
    setBusy(true);
    events.focus({ preventScroll: true });
    const request = { token: operationToken(), url: '/api/clients/fiber/description-batch' };
    activeRequest = request;
    let interrupted = false;
    try {
      const response = await batchRequest(`run?${new URLSearchParams({ token: request.token })}`, preview);
      request.ready = true;
      if (cancelling) void sendCancellation(request);
      if (response.status === 409) throw new Error('O cadastro mudou. Abra a confirmação novamente.');
      await readEvents(response, ({ state, message, timestamp, processed }) => {
        if (state === 'olt') {
          const follow = events.scrollHeight - events.scrollTop - events.clientHeight < 16;
          settleLog('success');
          const divider = document.createElement('li');
          divider.className = 'fiber-description-olt-divider';
          divider.textContent = message;
          events.append(divider);
          if (follow) events.scrollTop = events.scrollHeight;
        } else {
          addLog(state === 'onu' ? 'running' : state === 'finished' ? 'success' : state === 'cancelled' ? 'error' : state, message, timestamp);
          if (state === 'onu') events.lastElementChild.classList.add('fiber-description-onu-start');
        }
        if (processed != null) updateCount(processed);
        if (state === 'cancelled') {
          interrupted = true;
          return false;
        }
        if (state === 'finished') return true;
      });
    } catch (error) {
      addLog('error', error.message);
    } finally {
      activeRequest = null;
      completed = !interrupted;
      if (interrupted) {
        eligible = 0;
        await loadPreview();
      }
      cancelling = false;
      setBusy(false);
      document.dispatchEvent(new Event('fiber-clients-updated'));
      cancel.focus();
    }
  }

  function cancelRequest(request) {
    return fetch(`${request.url}/cancel`, {
      method: 'POST',
      headers: requestHeaders(),
      body: new URLSearchParams({ token: request.token }),
    });
  }

  async function cancelOperation() {
    if (!busy) {
      dialog.close();
      return;
    }
    if (cancelling) return;
    cancelling = true;
    setBusy(true);
    if (activeRequest?.ready) await sendCancellation(activeRequest);
  }

  async function sendCancellation(request) {
    try {
      const response = await cancelRequest(request);
      if (!response.ok && response.status !== 404 && activeRequest === request) {
        throw new Error('Não foi possível solicitar o cancelamento.');
      }
    } catch (error) {
      if (activeRequest !== request) return;
      addLog('error', error.message);
      cancelling = false;
      setBusy(busy);
    }
  }

  close.addEventListener('click', () => {
    if (!busy || !batch) dialog.close();
  });
  cancel.addEventListener('click', cancelOperation);
  dialog.addEventListener('cancel', event => {
    event.preventDefault();
    cancelOperation();
  });
  dialog.addEventListener('close', () => {
    previewRequest?.abort();
    if (refresh && trigger?.dataset.fiberId) {
      trigger.dispatchEvent(new Event('fiber-operation-finished', { bubbles: true }));
    }
    trigger?.focus();
  });

  function operationToken() {
    const bytes = Array.from(crypto.getRandomValues(new Uint8Array(16)), value =>
      value.toString(16).padStart(2, '0')).join('');
    return bytes.replace(/^(........)(....)(....)(....)(............)$/, '$1-$2-$3-$4-$5');
  }

  async function run(target, body) {
    const token = operationToken();
    const request = { token, url: `/api/clients/fiber/${encodeURIComponent(target.id)}/provisioning` };
    activeRequest = request;
    const response = await fetch(`${request.url}/${action}?${new URLSearchParams({ token })}`, {
      method: 'POST',
      headers: requestHeaders(),
      body,
    });
    request.ready = true;
    if (cancelling) void sendCancellation(request);
    return readEvents(response, ({ state, message, timestamp }) => {
      addLog(state, message, timestamp);
      if (state === 'error' || state === 'success') return state === 'success';
    });
  }

  async function readEvents(response, receive) {
    if (!response.ok || !response.body) throw new Error('Não foi possível iniciar a operação.');
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) throw new Error('Resultado não confirmado. Confira a OLT antes de tentar novamente.');
        const lines = (buffer + value).split('\n');
        buffer = lines.pop();
        for (const line of lines) {
          if (!line) continue;
          const result = receive(JSON.parse(line));
          if (result !== undefined) return result;
        }
      }
    } finally {
      reader.releaseLock();
    }
  }

  field('form').addEventListener('submit', async event => {
    event.preventDefault();
    if (submit.hidden || busy || completed) return;
    if (batch) {
      if (eligible) await runBatch();
      return;
    }
    const body = action === 'authorize' ? new URLSearchParams(new FormData(event.currentTarget)) : undefined;
    if (body) {
      const fields = [targets[0].fields[0], ...authorizationInputs.filter(input => !input.disabled).map(input => [
        input.labels[0].textContent.replace(/:$/, ''),
        body.get(input.name) || 'Automático',
      ])];
      renderTargets([{ fields }]);
      authorization.hidden = true;
      field('targets').hidden = false;
    }
    events.replaceChildren();
    pendingLog = null;
    progress.hidden = events.hidden = true;
    updateCount(0);
    field('summary').hidden = true;
    setBusy(true);
    let processed = 0;
    let successes = 0;
    let clientsUpdated = false;
    for (const [index, target] of targets.entries()) {
      if (cancelling) break;
      if (target.done) {
        successes++;
      } else {
        refresh = true;
        try {
          if (await run(target, body)) {
            successes++;
            target.done = true;
            clientsUpdated = true;
          }
        } catch (error) {
          addLog('error', error.message);
        } finally {
          activeRequest = null;
        }
      }
      processed = index + 1;
      updateCount(processed);
    }
    if (clientsUpdated) document.dispatchEvent(new Event('fiber-clients-updated'));
    completed = Boolean(body) || successes === (cancelling ? targets.length : processed);
    cancelling = false;
    setBusy(false);
    cancel.focus();
  });
})();
