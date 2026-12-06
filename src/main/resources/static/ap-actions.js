(() => {
  'use strict';
  const trigger = document.getElementById('ap-settings');
  const panel = document.querySelector('.host-page');
  if (!trigger || !panel) return;
  const { hostId, managementIp, manufacturer } = panel.dataset;
  const id = encodeURIComponent(hostId);
  window.HostMenu.attach(trigger, trigger.parentElement, {
    hostId,
    ip: managementIp,
    showWinBox: manufacturer === 'MikroTik',
    onApConnection: () => document.getElementById('ap-monitor-live').click(),
    availabilityUrl: '/disponibilidade?hostId=' + id,
    onApLatency: window.ApLatency.open,
  });
})();
