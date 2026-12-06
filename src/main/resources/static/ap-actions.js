(() => {
  'use strict';
  const trigger = document.getElementById('ap-settings');
  const panel = document.querySelector('.host-page');
  if (!trigger || !panel) return;
  const { hostId, managementIp, manufacturer, canDeleteAp } = panel.dataset;
  const id = encodeURIComponent(hostId);
  let deleting = false;

  async function deleteAp() {
    if (deleting || !window.confirm('Excluir este Access Point da Rede de Acesso? O host continuará cadastrado.')) return;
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
    hostId,
    ip: managementIp,
    showWinBox: manufacturer === 'MikroTik',
    onApConnection: () => document.getElementById('ap-monitor-live').click(),
    availabilityUrl: '/disponibilidade?hostId=' + id,
    onApLatency: window.ApLatency.open,
    onApDelete: canDeleteAp === 'true' ? deleteAp : undefined,
  });
})();
