(() => {
  const format = new Intl.NumberFormat('pt-BR', {
    maximumSignificantDigits: 17,
    useGrouping: false,
  });

  function ranges(key, first, second) {
    const a = format.format(first);
    const b = format.format(second);
    switch (key) {
      case 'warning':
        return first < second && ['< ' + a + ' ms', a + ' a ' + b + ' ms', '> ' + b + ' ms'];
      case 'normalLoss':
        return first < second && ['≤ ' + a + '%', '> ' + a + '% e < ' + b + '%', '≥ ' + b + '%'];
      case 'normalAvailability':
        return first > second && ['≥ ' + a + '%', '≥ ' + b + '% e < ' + a + '%', '< ' + b + '%'];
    }
  }

  const form = document.getElementById('availability-config');
  const summary = document.getElementById('availability-changes');
  const fields = Array.from(form.querySelectorAll('[data-saved]'));
  const updateSummary = () => {
    const count = fields.filter(({ dataset }) => {
      const field = form.elements.namedItem(dataset.key);
      return field.value === '' || Number(field.value) !== Number(dataset.saved);
    }).length;
    summary.textContent = count === 1 ? '1 parâmetro alterado' : count + ' parâmetros alterados';
  };
  form.addEventListener('input', updateSummary);
  window.addEventListener('pageshow', updateSummary);
  updateSummary();

  for (const rule of form.querySelectorAll('.availability-rule')) {
    const [first, second] = rule.querySelectorAll('input');
    const list = rule.querySelector('dl');
    const message = rule.querySelector('p');
    const update = () => {
      const valid = first.validity.valid && second.validity.valid;
      const values = valid && ranges(first.name, first.valueAsNumber, second.valueAsNumber);
      list.hidden = !values;
      message.hidden = Boolean(values);
      if (values) {
        list.querySelectorAll('dd').forEach((cell, index) => {
          cell.textContent = values[index];
        });
      } else {
        message.textContent = valid
          ? 'Confira a ordem dos limites.'
          : 'Informe dois limites válidos para visualizar as faixas.';
      }
    };
    rule.addEventListener('input', update);
    window.addEventListener('pageshow', update);
    update();
  }

  for (const help of form.querySelectorAll('.field-help')) {
    const show = () => {
      delete help.dataset.dismissed;
      const width = help.querySelector('small').offsetWidth;
      const space = document.documentElement.clientWidth - help.getBoundingClientRect().left - 12;
      help.style.setProperty('--help-left', Math.min(0, space - width) + 'px');
    };
    help.addEventListener('mouseenter', show);
    help.addEventListener('focus', show);
    help.addEventListener('keydown', (event) => {
      if (event.key === 'Escape') help.dataset.dismissed = '';
    });
  }
})();
