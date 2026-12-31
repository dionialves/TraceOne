(() => {
  'use strict';
  const $=id=>document.getElementById(id), main=document.querySelector('.availability-page');
  const periodSelect = $('period');
  const params=new URLSearchParams(location.search), periods=Array.from(periodSelect.options,option=>option.value);
  const periodStorageKey = 'routiva.availability.period';
  let savedPeriod;
  try { savedPeriod = localStorage.getItem(periodStorageKey); } catch {}
  const requestedPeriod = params.get('minutes') === '480' ? '720' : params.get('minutes');
  let recentPeriod = periods.includes(requestedPeriod) ? requestedPeriod
    : periods.includes(savedPeriod) ? savedPeriod : periodSelect.value;
  const customPeriod = new Option('Personalizado', 'custom');
  periodSelect.add(customPeriod);
  function savePeriod() {
    try { localStorage.setItem(periodStorageKey, recentPeriod); } catch {}
  }
  savePeriod();
  const host = params.get('hostId')?.trim() || '';
  const group = params.get('groupId')?.trim() || '';
  let page=Math.max(1,Number(params.get('page'))||1), sort=params.get('sort')||'name', direction=params.get('direction')==='desc'?'desc':'asc';
  const groupTable = main.dataset.groupTable === 'true';
  const hostSearch = $('host-search');
  if (hostSearch) hostSearch.value = params.get('q') || '';
  let tableGroups = new Set((params.get('tableGroups') || '').split(',').filter(Boolean));
  let pickerSignature, refreshPicker;

  function syncGroupPicker(groups) {
    const signature = JSON.stringify(groups);
    if (signature === pickerSignature) return;
    pickerSignature = signature;
    refreshPicker?.dispose();
    const select = $('incident-group');
    select.replaceChildren(...groups.map(({id, name}) => new Option(name, id, false, tableGroups.has(id))));
    $('incident-group-options').replaceChildren();
    refreshPicker = window.setupMultiPicker('group', select, 'Todos os grupos', () => {
      tableGroups = new Set(Array.from(select.selectedOptions, option => option.value));
      page = 1;
      url();
      refreshTable();
    }, {preserveSelection: true});
  }
  let data=null, controller, generation=0, timer, searchTimer;
  const chart=new AvailabilityChart.Chart($('availability-chart'));
  chart.height = 260;
  const performanceChart = new window.PerformanceChart($('latency-chart'), 'latency', ' ms', '#06b6d4');
  const date=at=>new Date(at).toLocaleString('pt-BR', {timeZone:'America/Sao_Paulo'});
  let range = params.has('from') && params.has('to') ? [Number(params.get('from')), Number(params.get('to'))] : null;
  if (range && (!range.every(value => Number.isSafeInteger(value) && value % 60000 === 0) || range[0] < 0 || range[1] <= range[0]
      || range[1] > Date.now() || range[1] - range[0] > Number(main.dataset.days) * 86400000)) range = null;
  function historyError(message = '') {
    $('history-error').textContent = message;
    $('history-error').hidden = !message;
  }
  const rangeInputs = [$('period-from'), $('period-to')];
  const localDateTime = new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'America/Sao_Paulo', dateStyle: 'short', timeStyle: 'short'
  });
  const inputValue = at => localDateTime.format(at).replace(' ', 'T');

  function parseInput(value) {
    const wallTime = Date.parse(value + 'Z');
    if (!Number.isFinite(wallTime)) return NaN;
    let instant = wallTime;
    for (let attempt = 0; attempt < 3; attempt++) {
      const local = inputValue(instant);
      if (local === value) return instant;
      instant += wallTime - Date.parse(local + 'Z');
    }
    return NaN;
  }

  const applyButton = $('period-apply');
  let displayedDates = [];
  const datesEdited = () => rangeInputs.some((input, index) => input.value !== displayedDates[index]);

  function fillDates(bounds) {
    displayedDates = bounds ? bounds.map(inputValue) : ['', ''];
    rangeInputs.forEach((input, index) => { input.value = displayedDates[index]; });
    applyButton.disabled = true;
  }

  function updatePeriodSelect() {
    periodSelect.value = range ? customPeriod.value : recentPeriod;
    fillDates(range);
    periodSelect.dispatchEvent(new Event('input', {bubbles: true}));
  }
  function applyRange(from, to) {
    if (!Number.isFinite(from) || !Number.isFinite(to) || from < 0 || to <= from ||
        to > Date.now() || to - from > Number(main.dataset.days) * 86400000) {
      historyError('Informe um período válido de até ' + main.dataset.days + ' dias, com início anterior ao fim.');
      return;
    }
    const unchanged = range?.[0] === from && range[1] === to;
    range = [from, to];
    updatePeriodSelect();
    if (unchanged) {
      historyError();
      return;
    }
    changeSelection();
  }
  const brush = new AvailabilityChart.RangeBrush(applyRange);
  chart.brush = performanceChart.brush = brush;
  function periodQuery() {
    const request = new URLSearchParams({minutes: recentPeriod});
    if (range) {
      request.set('from', range[0]);
      request.set('to', range[1]);
    }
    return request;
  }
  function availabilityUrl(scope, id) {
    const request = periodQuery();
    request.set(scope, id);
    return '/disponibilidade?' + request;
  }
  function query() {
    if (host) {
      const request = periodQuery();
      request.set('hostId', host);
      return request;
    }
    const request = new URLSearchParams({minutes:recentPeriod,groupId:group,page:String(page),sort,direction});
    if (hostSearch) request.set('q', hostSearch.value);
    if (range) {
      request.set('from', range[0]);
      request.set('to', range[1]);
    }
    if (groupTable && tableGroups.size) request.set('tableGroups', [...tableGroups].join(','));
    return request;
  }
  function url() {history.replaceState(null,'',location.pathname+'?'+query());}
  function loading(value) {main.classList.toggle('is-loading',value); main.setAttribute('aria-busy',String(value));}
  function changeSelection() {
    brush.cancel();
    historyError();
    page = 1;
    url();
    refresh(true);
  }
  function render() {
    const r=data.view.report;
    if (!range && !datesEdited() && !rangeInputs.includes(document.activeElement)) fillDates([r.from, r.to]);
    AvailabilityView.times(r);
    for(const key of ['operational','technical','loss','latency']) $(key).textContent=AvailabilityView.format(r.total[key],key==='latency'?' ms':'%');
    $('last-measurement').textContent='Última medição: '+(r.lastSampleAt?date(r.lastSampleAt):'Sem medições');
    const stale=r.evaluatedAt!=null&&Date.now()-r.evaluatedAt>Number(main.dataset.fresh);
    const catchingUp=r.load&&r.load.phase!=='COMPLETE';
    const state=range && r.total.technical != null ? 'HISTORICO' : catchingUp?'PROCESSANDO':stale?'ATRASADO':data.collectionStatus;
    const labels={HISTORICO:'Período histórico',PROCESSANDO:'Processando histórico pendente',RECEBENDO:'Coleta recebendo medições',PARCIAL:'Coleta parcial ou atrasada',SEM_HOSTS:'Nenhum host monitorado',SEM_DADOS:'Sem medições disponíveis',CARREGANDO:'Carregando indicadores',ATRASADO:'Indicadores desatualizados'};
    $('collection-state').textContent=labels[state]||'Estado da coleta indisponível';
    $('collection-state').dataset.state=state==='RECEBENDO'?'normal':state==='PARCIAL'||state==='ATRASADO'||state==='PROCESSANDO'?'warning':'neutral';
    $('availability-status').textContent=stale?'A agregação dos indicadores está atrasada.':r.evaluatedAt && r.total?.rating?.versions > 1 ? 'Período com múltiplas regras. O estado considera a pior classificação por versão.' : '';
    chart.update(r); performanceChart.update(r);
    if (!host) renderTable();
    loading(r.evaluatedAt==null);
  }
  const normalize = value => String(value ?? '').normalize('NFD').replace(/\p{M}/gu, '').toLowerCase();
  const compare = (a, b) => a < b ? -1 : a > b ? 1 : 0;
  function hasHistoricalRows() {
    return !!(range && data?.page && data.view.hosts.length === data.page.selectedTotal);
  }
  function historicalTable() {
    const search = normalize(hostSearch?.value.trim());
    const rows = data.view.hosts.filter(row => groupTable
      ? !tableGroups.size || tableGroups.has(row.id)
      : normalize(`${row.name} ${row.ip ?? 'null'} ${row.id}`).includes(search));
    const numeric = ['operational', 'technical', 'loss', 'latency'].includes(sort);
    const value = row => numeric ? row.metrics?.[sort] : normalize(
      sort === 'groups' ? (row.groups || []).map(g => g.name).sort().join(',') :
      sort === 'status' ? row.status : row.name);
    rows.sort((a, b) => {
      const x = value(a), y = value(b);
      const order = numeric && (x == null || y == null)
        ? (x == null ? (y == null ? 0 : 1) : -1)
        : compare(x, y) * (direction === 'desc' ? -1 : 1);
      return order || compare(a.id, b.id);
    });
    const size = data.page.size, pages = Math.max(1, Math.ceil(rows.length / size));
    const number = Math.max(1, Math.min(page, pages));
    return {...data, view: {...data.view, hosts: rows.slice((number - 1) * size, number * size)},
      page: {...data.page, number, pages, total: rows.length}};
  }
  function renderTable() {
    const result = hasHistoricalRows() ? historicalTable() : data;
    AvailabilityView.table(result,
      groupTable ? id => availabilityUrl('groupId', id) : null,
      groupTable ? null : id => availabilityUrl('hostId', id));
    page = result.page.number;
    TablePagination.render('availability-pagination', page, result.page.size, result.page.total, target => {
      page = target; url(); refreshTable();
    });
  }
  function refreshTable() {
    if (hasHistoricalRows()) renderTable();
    else refresh();
  }
  let lastQuery = '', lastFullRead = 0, historicalRetries = 0;
  async function refresh(reset=false, automatic=false) {
    clearTimeout(timer); clearTimeout(searchTimer); controller?.abort(); controller=new AbortController(); const active=controller, current=++generation;
    if (!automatic) historicalRetries = 0;
    let retryHistory = false, permanentFailure = false;
    let nextDelay = Number(main.dataset.refresh);
    if(reset) {$('collection-state').textContent='Aguardando indicadores';$('collection-state').dataset.state='neutral';$('last-measurement').textContent='Última medição: —';data=null;chart.clear();performanceChart.clear('Carregando período…');if (!host) AvailabilityView.reset();AvailabilityView.times(null);loading(true);for(const key of ['operational','technical','loss','latency']) $(key).textContent='—';}
    if(!data) {$('availability-status').textContent='';loading(true);}
    if (!host) globalThis.TableState?.loading('availability-hosts');
    const timeout=setTimeout(()=>active.abort(),range ? 30000 : 9000);
    try {
      const request = query();
      if (groupTable) request.set('groupTable', 'true');
      if (range && !host) request.set('allRows', 'true');
      const signature = request.toString();
      const version = data?.view?.report?.version?.split(':')[0];
      if (automatic && version && signature === lastQuery && !range && Date.now() - lastFullRead < 60000) {
        request.set('knownVersion', version);
      }
      const response=await fetch('/api/availability/dashboard?'+request,{signal:active.signal,cache:'no-store'});
      if (current !== generation) return;
      if (response.status === 204) {
        if (!host) globalThis.TableState?.done('availability-hosts');
        return;
      }
      if (response.status === 429) throw new Error('Há consultas em andamento. Tente novamente em instantes.');
      permanentFailure = response.status === 400 || response.status === 401 || response.status === 403 || response.status === 404;
      if(!response.ok) throw new Error(response.status===400?'Período ou agrupamento inválido.':response.status===404?(host ? 'Host indisponível.' : 'Grupo indisponível. Selecione outro grupo.'):'Não foi possível atualizar os indicadores.');
      const result=await response.json();if(current!==generation || brush.drag)return;
      if (host) {
        if (result.hostName) $('availability-title').textContent = `Disponibilidade · ${result.hostName}`;
      } else if (groupTable) syncGroupPicker(result.groups);
      else if (group) {
        const name = result.groups?.find(item => item.id === group)?.name;
        if (name) $('availability-title').textContent = `Disponibilidade · ${name}`;
      }
      if (result.view) {
        historicalRetries = 0;
        lastQuery = signature;
        lastFullRead = Date.now();
        data = result;
        render();
        if (!host) globalThis.TableState?.done('availability-hosts');
      } else {retryHistory = !data;loading(true);$('collection-state').textContent='Carregando indicadores';$('availability-status').textContent='';}
    } catch(error) {
      if(current!==generation)return;
      lastFullRead = 0;
      if (!host) globalThis.TableState?.error('availability-hosts', error.message);
      loading(false);
      // Keep a fixed historical selection from repeatedly running an expensive failed query.
      if (range && !permanentFailure && historicalRetries < 1) {
        historicalRetries++;
        retryHistory = true;
        nextDelay = Math.max(nextDelay, 30000);
      }
      $('availability-status').textContent=(error.name==='AbortError'?'A consulta demorou mais que o esperado.':error.message)+(data?' Exibindo os últimos dados recebidos.':'');
      $('collection-state').textContent='Estado da coleta indisponível';$('collection-state').dataset.state='neutral';
    } finally {clearTimeout(timeout);if (current === generation && (!range || retryHistory)) {
      timer = setTimeout(() => refresh(false, true), nextDelay);
    }}
  }
  document.querySelector('.availability-filters').addEventListener('submit', event => {
    event.preventDefault();
    if (!applyButton.disabled) applyRange(...rangeInputs.map(input => parseInput(input.value)));
  });
  for (const input of rangeInputs) input.addEventListener('input', () => {
    applyButton.disabled = !datesEdited() || rangeInputs.some(input => !input.value);
    historyError();
  });
  periodSelect.addEventListener('change', () => {
    if (periodSelect.value === customPeriod.value) {
      rangeInputs[0].focus();
      return;
    }
    if (!periods.includes(periodSelect.value)) return;
    recentPeriod = periodSelect.value;
    savePeriod();
    range = null;
    updatePeriodSelect();
    changeSelection();
  });
  updatePeriodSelect();
  hostSearch?.addEventListener('input',()=>{clearTimeout(searchTimer);if (!hasHistoricalRows()) {clearTimeout(timer);controller?.abort();generation++;} searchTimer=setTimeout(()=>{page=1;url();refreshTable();},300);});
  document.querySelectorAll('[data-sort]').forEach(button=>button.addEventListener('click',()=>{direction=sort===button.dataset.sort&&direction==='asc'?'desc':'asc';sort=button.dataset.sort;page=1;document.querySelectorAll('[data-sort]').forEach(b=>b.parentElement.setAttribute('aria-sort',b===button?(direction==='asc'?'ascending':'descending'):'none'));url();refreshTable();}));
  for(const mode of ['lines','bars'])$('chart-'+mode).addEventListener('click',()=>{chart.mode=mode;chart.draw();for(const item of ['lines','bars'])$('chart-'+item).setAttribute('aria-pressed',String(item===mode));});
  const panel=document.querySelector('.availability-timeseries');
  let chartInert=[];
  function expand(value){chart.expanded=value;if(value){chartInert=[...document.querySelectorAll('.availability-page > :not(.history-charts), .history-charts > :not(.availability-timeseries), .sidebar, .topbar')].map(el=>({el,inert:el.inert}));chartInert.forEach(({el})=>el.inert=true);}else{chartInert.forEach(({el,inert})=>el.inert=inert);chartInert=[];}panel.classList.toggle('chart-expanded',value);$('chart-expand').setAttribute('aria-expanded',String(value));$('chart-expand').setAttribute('aria-label',value?'Recolher gráfico':'Expandir gráfico');$('chart-expand').title=value?'Recolher gráfico':'Expandir gráfico';document.body.classList.toggle('chart-is-expanded',value);panel.setAttribute('role',value?'dialog':'region');panel.setAttribute('aria-modal',String(value));chart.draw();}
  $('chart-expand').addEventListener('click',()=>expand(!panel.classList.contains('chart-expanded')));
  document.addEventListener('keydown',e=>{if(e.key==='Tab'&&chart.expanded){const controls=[...panel.querySelectorAll('button,select,[tabindex="0"]')];const first=controls[0],last=controls.at(-1);if(e.shiftKey&&document.activeElement===first){e.preventDefault();last.focus();}else if(!e.shiftKey&&document.activeElement===last){e.preventDefault();first.focus();}}if(e.key==='Escape'&&chart.expanded){expand(false);}});
  document.querySelectorAll('[data-sort]').forEach(b=>b.parentElement.setAttribute('aria-sort',b.dataset.sort===sort?(direction==='asc'?'ascending':'descending'):'none'));
  refresh();
})();
