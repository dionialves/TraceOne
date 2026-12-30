(() => {
  const $ = id => document.getElementById(id);
  const form = $('aggregation-service-form');
  if (!form && !$('service-rows')) return;
  const url = '/configuracao/servicos/agregacao/api';
  const save = $('service-save');
  const cancel = $('service-cancel');
  const dialog = $('aggregation-execution-dialog');
  let historyTriggers = new Map();
  const fields = ['aggregation-enabled', 'aggregation-interval', 'aggregation-batch', 'aggregation-delay'].map($);
  const cycleFields = Array.from(document.querySelectorAll?.('[data-cycle]') || []);
  const dateFormat = new Intl.DateTimeFormat('pt-BR', {
    dateStyle: 'short', timeStyle: 'medium', timeZone: 'America/Sao_Paulo',
  });
  const minuteMs = 60000;
  // Eight decimal places preserve every integer millisecond on conversion back,
  // including settings originally entered in seconds or milliseconds.
  const toMinutes = ms => Number((ms / minuteMs).toFixed(8));
  const toMilliseconds = minutes => Math.round(Number(minutes) * minuteMs);
  const number = value => value == null ? '—' : Number(value).toLocaleString('pt-BR');
  const date = value => value == null ? '—' : dateFormat.format(new Date(value));
  const labels = {
    LIMIT: 'Limite atingido', PRIORITY: 'Suspenso por prioridade', OVERLOAD: 'Suspenso por sobrecarga',
    BACKLOG: 'Aguardando dados brutos', RETRY: 'Aguardando nova tentativa',
    RUNNING: 'Em execução', COMPLETED: 'Concluído', FAILED: 'Falhou',
    STOPPED: 'Interrompido pelo serviço', INTERRUPTED: 'Interrompido',
    WAITING: 'Aguardando', NOT_RUN: 'Não executado', NO_DATA: 'Sem processamento', DEFERRED: 'Continua no próximo ciclo',
  };
  const status = value => labels[value] || '—';
  const duration = cycle => {
    if (!cycle || (cycle.finishedAt == null && cycle.status !== 'RUNNING')) return '—';
    const ms = Math.max(0, (cycle.finishedAt ?? Date.now()) - cycle.startedAt);
    return ms < 1000 ? number(ms) + ' ms' : (ms / 1000).toLocaleString('pt-BR', { maximumFractionDigits: 1 }) + ' s';
  };
  function tableDuration(cycle) {
    if (cycle?.startedAt == null || (cycle.finishedAt == null && cycle.status !== 'RUNNING')) return '—';
    const ms = Math.max(0, (cycle.finishedAt ?? Date.now()) - cycle.startedAt);
    if (ms < 60000) return duration(cycle);
    const hours = Math.floor(ms / 3600000);
    const minutes = Math.floor(ms / 60000) % 60;
    const seconds = Math.floor((ms % 60000) / 100) / 10;
    return [hours && hours + ' h', minutes && minutes + ' min',
      seconds && number(seconds) + ' s'].filter(Boolean).join(' ');
  }

  let page = 1, revision = null, timer, requestId = 0, saving = false, controller, selectedExecutionId = null;

  function controls(disabled) {
    [...fields, ...cycleFields].forEach(field => { field.disabled = disabled; });
    save.disabled = disabled;
    cancel.disabled = disabled;
  }

  function fill(config) {
    revision = config.revision;
    for (const field of cycleFields) {
      const value = config.cycles[field.dataset.cycle];
      if (field.type === 'checkbox') field.checked = value === 1;
      else field.value = value;
    }
    fields[0].checked = config.enabled;
    fields[1].value = toMinutes(config.intervalMs);
    fields[2].value = config.batchSize;
    fields[3].value = toMinutes(config.initialDelayMs);
  }

  function resolution(minutes) {
    if (minutes === 0) return 'Brutos';
    if (minutes == null) return '—';
    if (minutes >= 1440) return (minutes / 1440) + (minutes === 1440 ? ' dia' : ' dias');
    if (minutes >= 60) return (minutes / 60) + ' h';
    return minutes + ' min';
  }

  function stageLabel(source, destination) {
    return resolution(source) + ' → ' + resolution(destination);
  }

  function renderStages(data) {
    const execution = data.stageExecution;
    const stages = (data.stages || []).filter(stage => stage.destinationMinutes != null && stage.destinationMinutes <= 5);
    const rows = stages.map(stage => {
      const row = document.createElement('tr');
      const started = stage.startedAt != null;
      const values = ['→ ' + resolution(stage.destinationMinutes), status(stage.status),
        tableDuration(stage), started ? number(stage.sourceRows) : '—',
        started && stage.destinationMinutes != null ? number(stage.destinationRows) : '—',
        started ? number(stage.batches) : '—'];
      values.forEach((value, index) => {
        const cell = document.createElement('td');
        cell.textContent = value;
        if (index === 1) {
          cell.classList.add('service-stage-status');
          cell.setAttribute('data-status', stage.status);
        }
        row.append(cell);
      });
      return row;
    });
    $('service-stage-rows').replaceChildren(...rows);
    TableState.done('service-stage-rows', execution
      ? 'Este ciclo foi registrado antes das estatísticas por etapa.' : 'Nenhuma execução disponível.');
  }

  function renderExecution(cycle, stages = []) {
    const currentStage = stages.find(stage => stage.status === 'RUNNING');
    const entries = {
      status: status(cycle?.status),
      phase: cycle?.status === 'COMPLETED' ? 'Finalizado' : cycle?.phase === 'RAW' ? 'Brutos → 1 min' : cycle?.phase === 'HISTORY' ? (currentStage ? stageLabel(currentStage.sourceMinutes, currentStage.destinationMinutes) : 'Histórico · ' + resolution(cycle.resolutionMinutes)) : '—',
      start: date(cycle?.startedAt), end: date(cycle?.finishedAt), duration: duration(cycle),
      pings: number(cycle?.rawPings), batches: number(cycle?.rawBatches), summaries: number(cycle?.minuteSummaries),
      history: number(cycle?.historyRows), promotions: number(cycle?.historyBatches),
      cursor: number(cycle?.rawCursor), boundary: number(cycle?.rawBoundary),
    };
    for (const [key, value] of Object.entries(entries)) $('cycle-' + key).textContent = value;
    if ($('cycle-limits')) {
      const notes = [];
      if (cycle?.effectiveBatch != null) notes.push('Lote configurado após ajustes ' + number(cycle.effectiveBatch));
      if (cycle?.retries) notes.push('Retentativas ' + number(cycle.retries));
      if (cycle?.referenceAt) notes.push('Referência ' + date(cycle.referenceAt));
      if (cycle?.cursorAt) notes.push('Cursor ' + date(cycle.cursorAt));
      if (cycle?.throughAt) notes.push('Corte ' + date(cycle.throughAt));
      $('cycle-limits').textContent = notes.join(' · ');
    }
    $('cycle-error').hidden = !cycle?.error;
    $('cycle-error').textContent = cycle?.error ? 'Erro: ' + cycle.error : '';
  }

  function openExecution(item) {
    selectedExecutionId = item.id;
    renderExecution(item);
    $('service-execution-feedback').hidden = true;
    $('service-stage-rows').replaceChildren();
    TableState.loading('service-stage-rows');
    dialog.showModal();
    $('service-execution-scroll').scrollTop = 0;
    refresh();
  }

  function render(data) {
    const cycle = data.latest;
    $('service-state').textContent = data.configuration.enabled
      ? (cycle?.status === 'RUNNING' ? 'Em execução' : 'Ativo')
      : (cycle?.status === 'RUNNING' ? 'Parando…' : 'Desativado');
    if ($('service-last')) $('service-last').textContent = date(cycle?.startedAt);
    if (!form) return;
    if (data.schedule) {
      const rows = data.schedule.map(stage => {
        const row = document.createElement('tr');
        const priority = { 1: 'Máxima', 2: 'Média', 5: 'Baixa' }[stage.minutes];
        const last = stage.latest;
        const state = !stage.enabled ? 'Desativada' : last ? status(last.status) : 'Aguardando';
        for (const value of ['→ ' + resolution(stage.minutes), priority, number(toMinutes(stage.intervalMs)) + ' min',
          date(last?.startedAt), date(stage.nextAt), state]) {
          const cell = document.createElement('td');
          cell.textContent = value;
          row.append(cell);
        }
        return row;
      });
      $('schedule-rows').replaceChildren(...rows);
      TableState.done('schedule-rows');
    }
    if (dialog.open && selectedExecutionId != null) {
      const execution = data.stageExecution;
      renderExecution(execution, data.stages || []);
      $('service-execution-feedback').hidden = !!execution;
      $('service-execution-feedback').textContent = execution ? '' : 'Este ciclo não está mais disponível.';
      renderStages(data);
    }
    historyTriggers = new Map();
    const body = $('service-history-rows');
    const focusedExecution = document.activeElement?.getAttribute?.('data-execution-id');
    let focusTarget;
    const rows = data.history.map(item => {
      const row = document.createElement('tr');
      const startCell = document.createElement('td');
      const link = document.createElement('button');
      link.type = 'button';
      link.classList.add('system-table-link');
      link.textContent = date(item.startedAt);
      link.setAttribute('data-execution-id', String(item.id));
      link.setAttribute('aria-haspopup', 'dialog');
      link.setAttribute('aria-controls', 'aggregation-execution-dialog');
      link.setAttribute('aria-label', 'Consultar detalhes do ciclo de ' + date(item.startedAt));
      link.addEventListener('click', () => openExecution(item));
      historyTriggers.set(item.id, link);
      if (focusedExecution === String(item.id)) focusTarget = link;
      startCell.append(link);
      row.append(startCell);
      const legacy = item.destinationMinutes == null;
      const destination = legacy ? 'Combinado' : '→ ' + resolution(item.destinationMinutes);
      const generated = legacy ? item.minuteSummaries + item.historyRows
        : item.destinationMinutes === 1 ? item.minuteSummaries : item.historyRows;
      const values = [destination, date(item.finishedAt), status(item.status), tableDuration(item),
        legacy ? '—' : number(item.sourceRows), number(generated),
        number((item.rawBatches || 0) + (item.historyBatches || 0)), item.error || '—'];
      for (const [index, value] of values.entries()) {
        const cell = document.createElement('td');
        cell.textContent = value;
        if (index === 3 && value !== '—') {
          cell.setAttribute('data-sort-value', String((item.finishedAt ?? Date.now()) - item.startedAt));
        }
        row.append(cell);
      }
      return row;
    });
    body.replaceChildren(...rows);
    focusTarget?.focus?.({ preventScroll: true });
    TableState.done('service-history-rows', 'Nenhuma execução registrada.');
    page = data.page;
    TablePagination.render('service-history-pagination', page, data.size, data.total, target => {
      page = target;
      TableState.loading('service-history-rows');
      refresh();
    });
    $('service-feedback').textContent = !data.configuration.enabled
      ? (cycle?.status === 'RUNNING' ? 'Serviço desativado. Aguardando a transação atual.' : 'Serviço desativado.')
      : cycle ? '' : 'Nenhum ciclo executado ainda.';
  }

  async function request(options = {}) {
    const response = await fetch(url + (options.method ? '' : '?page=' + page + (selectedExecutionId == null ? '' : '&executionId=' + encodeURIComponent(selectedExecutionId))), {
      headers: { Accept: 'application/json', ...options.headers }, ...options,
    });
    if (!response.ok || response.redirected) {
      if (response.status === 409) throw new Error('Configuração alterada. Atualize a página.');
      if (response.status === 400) throw new Error('Confira as janelas, os lotes e os limites de tempo das etapas.');
      throw new Error('Não foi possível consultar ou salvar o serviço.');
    }
    return response.json();
  }

  function schedule() {
    clearTimeout(timer);
    timer = setTimeout(refresh, form ? 3000 : 15000);
  }

  async function refresh() {
    if (saving) return;
    clearTimeout(timer);
    controller?.abort();
    controller = new AbortController();
    const id = ++requestId;
    try {
      const data = await request({ signal: controller.signal });
      if (id !== requestId) return;
      if (form && revision == null) {
        fill(data.configuration);
        controls(false);
      }
      render(data);
    } catch (error) {
      if (id !== requestId || error.name === 'AbortError') return;
      if (form) {
        $('service-feedback').textContent = 'Não foi possível atualizar as estatísticas.';
        TableState.error('schedule-rows', 'Falha ao consultar os ciclos.');
        TableState.error('service-history-rows', 'Falha ao consultar o histórico.');
        if (dialog.open) {
          $('service-execution-feedback').textContent = 'Não foi possível atualizar os detalhes da execução.';
          $('service-execution-feedback').hidden = false;
          TableState.error('service-stage-rows', 'Falha ao consultar as etapas.');
        }
      } else $('service-state').textContent = 'Consulta indisponível';
    } finally {
      if (id === requestId && !saving) schedule();
    }
  }

  if (!form) {
    refresh();
    return;
  }
  controls(true);
  TableState.loading('schedule-rows');
  TableState.loading('service-history-rows');
  const closeExecution = () => dialog.close();
  $('service-execution-close').addEventListener('click', closeExecution);
  $('service-execution-dismiss').addEventListener('click', closeExecution);
  dialog.addEventListener('close', () => {
    const trigger = historyTriggers.get(selectedExecutionId) || historyTriggers.values().next().value;
    selectedExecutionId = null;
    trigger?.focus?.({ preventScroll: true });
    refresh();
  });
  cancel.addEventListener('click', () => {
    revision = null;
    $('service-error').textContent = '';
    controls(true);
    refresh();
  });

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (saving || revision == null) return;
    const body = { revision, enabled: fields[0].checked, intervalMs: toMilliseconds(fields[1].value),
      batchSize: Number(fields[2].value), initialDelayMs: toMilliseconds(fields[3].value) };
    if (cycleFields.length) {
      body.cycles = Object.fromEntries(cycleFields.map(field => [
        field.dataset.cycle, Number(field.type === 'checkbox' ? field.checked : field.value),
      ]));
    }
    saving = true;
    ++requestId;
    controller?.abort();
    clearTimeout(timer);
    controls(true);
    save.classList.add('system-button-loading');
    save.setAttribute('aria-busy', 'true');
    $('service-error').textContent = '';
    try {
      const headers = { 'Content-Type': 'application/json', Accept: 'application/json' };
      const token = document.querySelector('meta[name=_csrf]');
      const header = document.querySelector('meta[name=_csrf_header]');
      if (token && header) headers[header.content] = token.content;
      const config = await request({ method: 'POST', headers, body: JSON.stringify(body) });
      fill(config);
      window.notify?.('Configuração do serviço salva.');
    } catch (error) {
      $('service-error').textContent = error.message;
    } finally {
      saving = false;
      save.classList.remove('system-button-loading');
      save.removeAttribute('aria-busy');
      controls(false);
      refresh();
    }
  });
  refresh();
})();
