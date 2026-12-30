(() => {
  const $ = id => document.getElementById(id);
  const detail = $('cleanup-service-page');
  if (!detail && !$('cleanup-list-state')) return;
  const number = v => v == null ? '—' : Number(v).toLocaleString('pt-BR');
  const date = v => v == null ? '—' : new Intl.DateTimeFormat('pt-BR', {
    dateStyle: 'short', timeStyle: 'medium', timeZone: 'America/Sao_Paulo',
  }).format(new Date(v));
  const labels = {
    RUNNING: 'Em execução', COMPLETED: 'Concluído', FAILED: 'Falhou',
    STOPPED: 'Interrompido pelo serviço', INTERRUPTED: 'Interrompido',
    LIMIT: 'Limite atingido', RAW: 'Pings brutos', RECEIPTS: 'Comprovantes', HISTORY: 'Dados agregados',
  };
  const duration = e => {
    if (!e || (e.finishedAt == null && e.status !== 'RUNNING')) return '—';
    const ms = Math.max(0, (e.finishedAt ?? Date.now()) - e.startedAt);
    if (ms < 1000) return number(ms) + ' ms';
    const seconds = Math.floor(ms / 1000);
    return [Math.floor(seconds / 3600) ? Math.floor(seconds / 3600) + ' h' : '',
      Math.floor(seconds / 60) % 60 ? Math.floor(seconds / 60) % 60 + ' min' : '',
      (seconds % 60) + ' s'].filter(Boolean).join(' ');
  };
  const set = (id, value) => { if ($(id)) $(id).textContent = value; };
  let page = 1, timer, sequence = 0;
  function render(data) {
    const state = data.running ? (data.enabled ? 'Em execução' : 'Encerrando…') : data.enabled ? 'Ativo' : 'Desativado';
    set('cleanup-list-state', state);
    set('cleanup-list-last', date(data.latest?.startedAt));
    if (!detail) return;
    set('cleanup-state', state);
    $('cleanup-run-button').disabled = !data.enabled || data.running;
    const e = data.latest;
    set('cleanup-current-stage', e?.status === 'RUNNING' ? labels[e.stage] || '—' : '');
    set('cleanup-current-status', labels[e?.status] || '—');
    set('cleanup-current-start', date(e?.startedAt));
    set('cleanup-current-duration', duration(e));
    set('cleanup-current-total', number(e ? e.rawDeleted + e.receiptDeleted + e.aggregateDeleted + e.minuteDeleted + e.rollupDeleted : null));
    for (const [key, field] of [['batches','batches'],['retries','retries'],['scan','scanId'],['boundary','boundaryId']]) {
      set('cleanup-current-' + key, number(e?.[field]));
    }
    set('cleanup-current-error', e?.error || '');
    const rows = data.history.map(item => {
      const tr = document.createElement('tr');
      const values = [date(item.startedAt), item.triggerType === 'MANUAL' ? 'Manual' : 'Automático',
        labels[item.status] || '—', duration(item), ...['rawDeleted','receiptDeleted','aggregateDeleted',
          'minuteDeleted','rollupDeleted','batches','retries'].map(key => number(item[key])), item.error || '—'];
      values.forEach((value, index) => {
        const td = document.createElement('td');
        td.textContent = value;
        if (index === 2) { td.className = 'service-stage-status'; td.dataset.status = item.status; }
        tr.append(td);
      });
      return tr;
    });
    $('cleanup-history-rows').replaceChildren(...rows);
    TableState.done('cleanup-history-rows', 'Nenhuma execução registrada.');
    page = data.page;
    TablePagination.render('cleanup-history-pagination', page, data.size, data.total, target => {
      page = target;
      refresh();
    });
  }
  async function refresh() {
    clearTimeout(timer);
    const request = ++sequence;
    if (detail) TableState.loading('cleanup-history-rows');
    try {
      const response = await fetch('/configuracao/servicos/limpeza/api?page=' + page, { cache: 'no-store' });
      if (!response.ok) throw new Error('Consulta indisponível');
      const data = await response.json();
      if (request === sequence) render(data);
    } catch {
      if (request !== sequence) return;
      set('cleanup-list-state', 'Indisponível');
      set('cleanup-state', 'Consulta indisponível');
      if (detail) {
        $('cleanup-run-button').disabled = true;
        TableState.error('cleanup-history-rows', 'Não foi possível consultar as execuções.');
      }
    } finally {
      if (request === sequence) timer = setTimeout(refresh, 5000);
    }
  }
  refresh();
})();
