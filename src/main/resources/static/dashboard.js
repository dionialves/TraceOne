(() => {
  const selector = document.getElementById('dashboard-selector');
  if (!selector) return;

  selector.addEventListener('change', () => {
    window.location.assign(selector.value);
  });
  // Restore the current dashboard when returning through browser history.
  window.addEventListener('pageshow', () => {
    const current = Array.from(selector.options).find(option => option.defaultSelected);
    if (current) selector.value = current.value;
  });
})();
