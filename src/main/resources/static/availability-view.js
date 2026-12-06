/* Presentation only: classification comes from the backend. */
window.AvailabilityView = (() => {
  const $ = id => document.getElementById(id);
  const format = (value, unit = '%') => value == null ? 'Sem dados' : value.toLocaleString('pt-BR', {minimumFractionDigits:2, maximumFractionDigits:2}) + unit;
  function meter(value, key) {
    const track = document.createElement('span'), fill = document.createElement('span');
    track.className = 'availability-meter ' + key;
    track.setAttribute('aria-hidden', 'true');
    fill.style.width = Math.max(0, Math.min(100, value)) + '%';
    track.append(fill);
    return track;
  }
  function duration(seconds) {
    const hours = Math.floor(seconds / 3600), minutes = Math.floor(seconds % 3600 / 60), rest = seconds % 60;
    return [hours ? `${hours} h` : '', minutes ? `${minutes} min` : '', rest || (!hours && !minutes) ? `${rest} s` : ''].filter(Boolean).join(' ');
  }
  function times(report) {
    // Server coverage counts observed host-minutes, never entire coarse buckets.
    // Legacy responses retain their minute-based calculation.
    const span = report?.observedMillis ?? (report?.series || []).reduce((covered, point) => {
      if (!Number.isFinite(point.metrics?.technical)) return covered;
      const start = Math.max(point.from, report.from, report.retainedFrom ?? report.from);
      const end = Math.min(point.to, report.to);
      return covered + Math.max(0, end - start);
    }, 0);
    for (const key of ['operational', 'technical']) {
      const percent = report?.total[key];
      $(key + '-detail-value').textContent = report ? format(percent) : '—';
      const valid = report?.evaluatedAt != null && Number.isFinite(percent) && Number.isFinite(span) && span > 0;
      const total = Math.round(span / 1000);
      const available = Math.round(total * Math.max(0, Math.min(100, percent)) / 100);
      $(key + '-available').textContent = valid ? duration(available) : report ? 'Sem dados' : '—';
      $(key + '-unavailable').textContent = valid ? duration(total - available) : report ? 'Sem dados' : '—';
    }
  }
  function renderMetrics(report) {
    for (const key of ['operational', 'technical', 'loss', 'latency']) {
      const value = report?.total?.[key];
      $(key).textContent = report == null ? '—' : format(value, key === 'latency' ? ' ms' : '%');
    }
    times(report);
  }
  const states = {
    NORMAL:['Normal','normal'], DEGRADADO:['Atenção','warning'], CRITICO:['Crítico','critical'],
    SEM_DADOS:['Sem dados','neutral'], SEM_IP:['Sem IP válido','neutral'], RECONHECIDO:['Não monitorado — incidente reconhecido','neutral'],
    FALHA_COLETA:['Falha na coleta','neutral'], ATRASADO:['Coleta atrasada','warning']
  };
  let tableVersion;
  function table(data, groupUrl, hostUrl) {
    const {view, page} = data;
    const availabilityUrlFor = groupUrl || hostUrl;
    const fingerprint = JSON.stringify([view.hosts, page, availabilityUrlFor && view.hosts.map(row => availabilityUrlFor(row.id))]);
    if (fingerprint === tableVersion) return;
    tableVersion = fingerprint;
    const fragment = document.createDocumentFragment();
    for (const row of view.hosts) {
      const tr = document.createElement('tr'), th = document.createElement('th'), name = document.createElement('a');
      th.scope = 'row';
      name.textContent = row.name;
      th.append(name);
      tr.append(th);
      if (groupUrl) {
        const availabilityUrl = groupUrl(row.id);
        name.className = 'system-table-link';
        name.title = row.name;
        window.HostMenu.attach(name, th, {groupId: row.id, availabilityUrl, fallbackUrl: availabilityUrl});
      } else {
        const ip = document.createElement('small');
        name.className = 'availability-host-name';
        name.title = `${row.name} · ${row.ip || 'Sem IP'}`;
        ip.className = 'sr-only';
        ip.textContent = row.ip || 'Sem IP';
        th.append(ip);
        window.HostMenu.attach(name, th, {
          ip: row.ip,
          hostId: row.id,
          groupUrl: row.groups?.[0]?.id ? `/diagnostico/grupos/${encodeURIComponent(row.groups[0].id)}` : null,
          availabilityUrl: hostUrl?.(row.id)
        });
        const group = document.createElement('td'), groupText = document.createElement('span');
        groupText.textContent = (row.groups || []).map(g => g.name).join(', ') || 'Sem grupo';
        groupText.className = 'host-groups-text';
        groupText.title = groupText.textContent;
        group.className = 'host-groups';
        group.append(groupText);
        tr.append(group);
      }
      for (const key of ['operational','technical','loss','latency']) {
        const td = document.createElement('td'); td.className='availability-number';
        const wrap = document.createElement('div'); wrap.className='availability-percent';
        if (['operational','technical'].includes(key) && row.metrics[key] != null) {
          wrap.append(meter(row.metrics[key], key));
        }
        const value=document.createElement('span'); value.textContent=format(row.metrics[key],key==='latency'?' ms':'%'); wrap.append(value); td.append(wrap); tr.append(td);
      }
      const td=document.createElement('td'), badge=document.createElement('span'), state=states[row.status]||states.SEM_DADOS;
      badge.className='host-status '+state[1]; badge.textContent=state[0]; td.append(badge); tr.append(td); fragment.append(tr);
    }
    $('availability-hosts').replaceChildren(fragment);
  }
  function reset() {tableVersion=null; $('availability-hosts').replaceChildren();}
  return {table,reset,format,times,meter,renderMetrics};
})();
