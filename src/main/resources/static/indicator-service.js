(() => {
  const $ = id => document.getElementById(id);
  const form = $('indicator-form');
  const state = $(form ? 'service-state' : 'indicator-state');
  if (!state) return;
  const url = '/configuracao/servicos/indicadores/api';
  const date = ms => ms ? new Date(ms).toLocaleString('pt-BR', { timeZone: 'America/Sao_Paulo' }) : '—';
  const fields = ['enabled', 'batch', 'pause', 'timeout'].map(id => $('indicator-' + id));
  const save = $('service-save');
  const cancel = $('service-cancel');
  let revision = null;
  let timer;
  let controller;

  function controls(disabled) {
    for (const field of [...fields, save, cancel]) field.disabled = disabled;
  }

  function rowOf(values) {
    const row = document.createElement('tr');
    for (const value of values) {
      const cell = document.createElement('td');
      cell.textContent = value;
      row.append(cell);
    }
    return row;
  }

  function render({ config, status, complete, windows, executions }) {
    state.textContent = status;
    if (!form) {
      $('indicator-last').textContent = date(config.updated);
      return;
    }
    if (revision == null) {
      revision = config.revision;
      fields[0].checked = config.enabled;
      fields[1].value = config.batchSize;
      fields[2].value = config.pauseMs;
      fields[3].value = config.timeoutSeconds;
      controls(false);
    }
    $('indicator-through').textContent = date(config.through);
    $('indicator-complete').textContent = date(complete);
    $('indicator-from').textContent = date(config.loadedFrom);
    $('indicator-lag').textContent = config.through ? (complete - config.through) / 60000 + ' min' : '—';
    $('indicator-rows').textContent = config.rows.toLocaleString('pt-BR');
    $('indicator-duration').textContent = config.updated ? config.duration + ' ms' : '—';
    let pending = false;
    const rows = windows.map(period => {
      const label = period.ready ? 'Disponível' : pending ? 'Aguardando' : 'Em preparação';
      if (!period.ready) pending = true;
      const percent = Math.floor(period.progress * 10) / 10;
      return rowOf([period.label, label, percent.toLocaleString('pt-BR') + '%']);
    });
    const stages = { LIVE: 'Atualização', HISTORY: 'Histórico', LATE: 'Pings atrasados' };
    $('batch-rows').replaceChildren(...executions.map(batch => rowOf([
      date(batch.finished), stages[batch.stage], batch.rows.toLocaleString('pt-BR'),
      batch.hosts.toLocaleString('pt-BR'), batch.indicators.toLocaleString('pt-BR'), batch.duration + ' ms',
    ])));
    TableState.done('batch-rows');
    $('period-rows').replaceChildren(...rows);
    TableState.done('period-rows');
  }

  async function refresh() {
    clearTimeout(timer);
    controller?.abort();
    const request = controller = new AbortController();
    if (form) ['period-rows', 'batch-rows'].forEach(id => TableState.loading(id));
    try {
      const response = await fetch(url, { signal: request.signal, cache: 'no-store' });
      if (!response.ok) throw new Error();
      const data = await response.json();
      if (!request.signal.aborted) render(data);
    } catch {
      if (request.signal.aborted) return;
      state.textContent = 'Consulta indisponível';
      if (form) ['period-rows', 'batch-rows'].forEach(id => TableState.error(id, 'Falha ao consultar o serviço.'));
    } finally {
      if (!request.signal.aborted) timer = setTimeout(refresh, form ? 5000 : 15000);
    }
  }

  if (form) {
    cancel.addEventListener('click', () => {
      revision = null;
      $('service-error').textContent = '';
      controls(true);
      refresh();
    });
    form.addEventListener('submit', async event => {
      event.preventDefault();
      controller?.abort();
      clearTimeout(timer);
      controls(true);
      save.classList.add('system-button-loading');
      save.setAttribute('aria-busy', 'true');
      $('service-error').textContent = '';
      try {
        const headers = { 'Content-Type': 'application/json' };
        const token = document.querySelector('meta[name=_csrf]');
        const header = document.querySelector('meta[name=_csrf_header]');
        if (token && header) headers[header.content] = token.content;
        const body = { revision, enabled: fields[0].checked, batchSize: Number(fields[1].value),
          pauseMs: Number(fields[2].value), timeoutSeconds: Number(fields[3].value) };
        const response = await fetch(url, { method: 'POST', headers, body: JSON.stringify(body) });
        if (response.status === 409) {
          revision = null;
          $('service-error').textContent = 'Outra alteração foi salva. Confira os valores atualizados.';
        } else if (!response.ok) throw new Error();
        else revision = null;
      } catch {
        $('service-error').textContent = 'Não foi possível salvar a configuração.';
      } finally {
        save.classList.remove('system-button-loading');
        save.removeAttribute('aria-busy');
        if (revision != null) controls(false);
        refresh();
      }
    });
  }
  refresh();
})();
