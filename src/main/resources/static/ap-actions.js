(() => {
  'use strict';
  const trigger = document.getElementById('ap-settings');
  const panel = document.querySelector('.host-page');
  if (!trigger || !panel) return;
  const { hostId, managementIp, canDeleteAp } = panel.dataset;
  const id = encodeURIComponent(hostId);
  let deleting = false;
  const refreshDialog = document.getElementById('ap-refresh-dialog');
  const openRefresh = refreshDialog ? () => {
    if (!refreshDialog.open) refreshDialog.showModal();
  } : undefined;

  async function deleteAp() {
    if (deleting || !window.confirm('Excluir este Access Point da Rede de Rádio? O host continuará cadastrado.')) return;
    deleting = true;
    try {
      const response = await fetch('/api/ap/' + id, { method: 'DELETE' });
      if (!response.ok) {
        const details = await response.json().catch(() => null);
        throw new Error(details?.message || 'Não foi possível excluir o Access Point.');
      }
      window.location.assign('/ap');
    } catch (error) {
      deleting = false;
      window.notify?.(error.message, 'error');
    }
  }

  window.HostMenu.attach(trigger, trigger.parentElement, {
    hostId, ip: managementIp, insidePanel: true, onApRefresh: openRefresh, onApLatency: () => window.ApLatency.open(),
    onDelete: canDeleteAp === 'true' ? deleteAp : undefined
  });
  if (openRefresh && window.location.hash === '#atualizar-ap') {
    window.history.replaceState(window.history.state, '', window.location.pathname + window.location.search);
    openRefresh();
  }
})();
