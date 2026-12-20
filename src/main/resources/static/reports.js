const offlineReports = {
  'onus-offline': { prefix: 'offline-onu', endpoint: '/relatorios/onus-offline', equipment: 'olt', position: true,
    empty: 'Nenhuma ONU offline na última coleta.' },
  'clientes-radio-offline': { prefix: 'offline-radio', endpoint: '/relatorios/clientes-radio-offline', equipment: 'ap', position: false,
    empty: 'Nenhum cliente rádio offline na última coleta.' },
};
const offlineRequests = new Map();

for (const card of document.querySelectorAll('[data-report-id]')) {
  card.addEventListener('click', () => {
    document.getElementById(card.getAttribute('aria-controls')).showModal();
    if (offlineReports[card.dataset.reportId]) loadOfflineReport(card.dataset.reportId);
  });
}

for (const [dialogId, prefix] of [
  ['backup-summary-dialog', 'backup-summary'],
  ['outage-report-dialog', 'outage-report'],
  ...Object.values(offlineReports).map(({ prefix }) => [`${prefix}-dialog`, prefix]),
]) {
  const dialog = document.getElementById(dialogId);
  for (const action of ['close', 'cancel']) {
    document.getElementById(`${prefix}-${action}`)?.addEventListener('click', () => dialog.close());
  }
}

function reportUrl(form) {
  const url = new URL(form.action);
  url.search = new URLSearchParams(new FormData(form)).toString();
  return url;
}

function reportBusy(button, busy) {
  button.disabled = busy;
  button.classList.toggle('system-button-loading', busy);
  if (busy) button.setAttribute('aria-busy', 'true');
  else button.removeAttribute('aria-busy');
}

for (const form of document.querySelectorAll('[data-report-download]')) {
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    const button = form.querySelector('button');
    if (button.disabled) return;

    const error = document.getElementById(form.dataset.error);
    error.textContent = '';
    reportBusy(button, true);
    try {
      const response = await fetch(reportUrl(form));
      if (!response.ok || !response.headers.get('Content-Type')?.startsWith('application/pdf')) {
        throw new Error('PDF indisponível');
      }
      const url = URL.createObjectURL(await response.blob());
      const link = document.createElement('a');
      link.href = url;
      const disposition = response.headers.get('Content-Disposition');
      link.download = disposition?.match(/filename="([^"]+)"/i)?.[1] ?? 'relatorio.pdf';
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    } catch {
      error.textContent = 'Não foi possível baixar o relatório. Tente novamente.';
    } finally {
      reportBusy(button, false);
    }
  });
}

const outageForm = document.getElementById('outage-report-form');
if (outageForm) {
  const download = document.getElementById('outage-report-download');
  const downloadButton = download.querySelector('button');
  const generate = outageForm.querySelector('button');
  const start = outageForm.elements.inicio;
  const end = outageForm.elements.fim;
  const results = document.getElementById('outage-report-results');
  const coverage = document.getElementById('outage-report-coverage');
  const body = document.getElementById('outage-report-rows');

  const headers = [...body.closest('table').tHead.rows[0].cells];
  let generated;

  function duration(ms) {
    const seconds = Math.floor(ms / 1000);
    return [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
      .map(value => String(value).padStart(2, '0')).join(':');
  }

  function setHeaders(params) {
    for (const header of headers) {
      if (header.dataset.order === params.get('ordem')) {
        header.setAttribute('aria-sort', params.get('decrescente') === 'true' ? 'descending' : 'ascending');
      } else {
        header.removeAttribute('aria-sort');
      }
    }
  }

  async function load(url) {
    const params = url.searchParams;
    setHeaders(params);
    downloadButton.disabled = true;
    document.getElementById('outage-report-download-error').textContent = '';
    reportBusy(generate, true);
    results.hidden = false;
    coverage.hidden = true;
    coverage.textContent = '';
    body.replaceChildren();
    TableState.loading(body.id);
    try {
      const response = await fetch(url, { headers: { Accept: 'application/json' } });
      if (response.status === 400) throw new Error('Informe um período passado válido.');
      if (!response.ok) throw new Error('Não foi possível gerar o relatório. Tente novamente.');
      const result = await response.json();
      coverage.textContent = result.coverage;
      coverage.hidden = !result.coverage;
      const rows = document.createDocumentFragment();
      for (const row of result.rows) {
        const tr = document.createElement('tr');
        const name = tr.insertCell();
        name.textContent = row.name;
        name.title = row.name;
        for (const value of [duration(row.onlineMs), duration(row.offlineMs),
          row.affectedMinutes, row.fullLossMinutes]) {
          tr.insertCell().textContent = value;
        }
        rows.append(tr);
      }
      body.replaceChildren(rows);
      TablePagination.reset('outage-report-pagination');
      TableState.done(body.id, 'Nenhum grupo com pelo menos 30 perdas em um minuto no histórico consultado.');
      setHeaders(params);
      generated = url;
      for (const [key, value] of params) download.elements[key].value = value;
      downloadButton.disabled = false;
    } catch (error) {
      generated = undefined;
      TableState.error(body.id, error.message);
    } finally {
      reportBusy(generate, false);
    }
  }

  function available() {
    return !generate.disabled && downloadButton.getAttribute('aria-busy') !== 'true';
  }

  TableSort.bind(body.id, state => {
    if (!generated || !available()) {
      if (generated) setHeaders(generated.searchParams);
      return;
    }
    const url = new URL(generated);
    url.searchParams.set('ordem', headers[state.column].dataset.order);
    url.searchParams.set('decrescente', String(state.direction === 'descending'));
    load(url);
  });

  outageForm.addEventListener('input', () => end.setCustomValidity(''));
  outageForm.addEventListener('submit', event => {
    event.preventDefault();
    if (!available()) return;
    if (start.value >= end.value) {
      end.setCustomValidity('A data final deve ser posterior à inicial.');
      end.reportValidity();
      return;
    }
    const url = reportUrl(outageForm);
    const previous = generated?.searchParams;
    url.searchParams.set('ordem', previous?.get('ordem') ?? 'NAME');
    url.searchParams.set('decrescente', previous?.get('decrescente') ?? 'false');
    load(url);
  });
}

async function loadOfflineReport(id) {
  const { prefix, endpoint, equipment, position, empty } = offlineReports[id];
  const body = document.getElementById(`${prefix}-rows`);
  const button = document.querySelector(`#${prefix}-download button`);
  if (button.getAttribute('aria-busy') === 'true') return;
  const request = (offlineRequests.get(id) ?? 0) + 1;
  offlineRequests.set(id, request);
  document.getElementById(`${prefix}-download-error`).textContent = '';
  button.disabled = true;
  TableState.loading(body.id);
  try {
    const response = await fetch(endpoint, { headers: { Accept: 'application/json' } });
    if (!response.ok) throw new Error('Falha na consulta');
    const result = await response.json();
    if (request !== offlineRequests.get(id)) return;
    const rows = document.createDocumentFragment();
    for (const row of result.rows) {
      const tr = document.createElement('tr');
      for (const [value, sortValue] of [
        [row.login], [row[equipment]], ...(position ? [[row.position]] : []), [row.offlineSinceLabel, row.offlineSince],
        [row.days ?? '—', row.days], [row.lastReadLabel, row.lastReadAt],
      ]) {
        const cell = tr.insertCell();
        cell.textContent = value;
        cell.title = value;
        if (sortValue != null) cell.dataset.sortValue = sortValue;
      }
      rows.append(tr);
    }
    body.replaceChildren(rows);
    TablePagination.reset(`${prefix}-pagination`);
    TableState.done(body.id, empty);
    button.disabled = false;
  } catch {
    if (request === offlineRequests.get(id)) TableState.error(body.id, 'Não foi possível gerar o relatório. Tente novamente.');
  }
}
