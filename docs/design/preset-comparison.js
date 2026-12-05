(() => {
  const scenarios = {
    checkout: {
      goal: 'Устранить двойную отправку формы',
      base: 'c041b22',
      checks: [
        ['Задержка ответа', 'Индикатор появился'],
        ['Двойной клик и Enter', 'По одному запросу на каждый прогон'],
        ['Повтор после ошибки', 'Новая отправка прошла'],
      ],
    },
    kit: {
      goal: 'Согласовать состояния кнопки',
      base: '81ae405',
      checks: [
        ['Загрузка', 'Индикатор виден'],
        ['Повторное нажатие', 'Второе нажатие заблокировано'],
        ['Клавиатурный фокус', 'После загрузки фокус вернулся'],
      ],
    },
  };
  const sessions = new Map();

  function el(tag, text, cls) {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    if (cls) node.className = cls;
    return node;
  }

  window.renderPresetComparison = function render(container, { projectId, presets }) {
    const scenario = scenarios[projectId];
    container.replaceChildren();
    if (!scenario || presets.length < 2) {
      container.append(el('p', 'Для сравнения нужны сценарий и два доступных пресета.'));
      return;
    }
    if (!sessions.has(projectId)) {
      sessions.set(projectId, { pair: presets.slice(0, 2).map(p => p.id), history: [], selected: null });
    }
    const session = sessions.get(projectId);
    const refresh = () => render(container, { projectId, presets });
    const button = (label, action) => {
      const b = el('button', label);
      b.type = 'button';
      b.onclick = action;
      return b;
    };
    const showExample = snapshot => {
      session.history.push(snapshot);
      session.selected = session.history.length - 1;
      refresh();
      container.querySelector('h2').focus();
    };
    const labelOf = p => presets.some(other => other.id !== p.id && other.name === p.name)
      ? p.name + ' (' + p.id + ')' : p.name;

    container.append(el('p', 'Демонстрационные данные без вызовов моделей. Пример показывает завершённую попытку слева и исчерпание бюджета справа при любом выборе пресетов.', 'muted'));
    container.append(el('h3', scenario.goal));
    container.append(el('p', 'Одинаковые условия для обеих команд. Коммит ' + scenario.base
      + ', критерии v1, стенд v1. По 10 000 токенов на попытку, общий лимит пары 20 000.'));

    if (session.history.length) {
      const history = el('label', 'Отчёты этого проекта ');
      history.style.cssText = 'display:grid; max-width:32rem; margin:12px 0';
      const select = el('select');
      select.style.cssText = 'min-width:0; max-width:100%';
      select.add(new Option('Новое сравнение', ''));
      session.history.forEach((snapshot, i) => select.add(new Option(
        'Сравнение ' + (i + 1) + ' · ' + snapshot.map(p => p.name).join(' / '), String(i)
      )));
      select.value = session.selected === null ? '' : String(session.selected);
      select.onchange = () => {
        session.selected = select.value === '' ? null : Number(select.value);
        refresh();
      };
      history.append(select);
      container.append(history);
    }

    if (session.selected === null) {
      const form = el('form', undefined, 'preset-form');
      const submit = el('button', 'Открыть пример отчёта');
      const message = el('output');
      const update = () => {
        submit.disabled = session.pair[0] === session.pair[1];
        message.textContent = submit.disabled ? 'Выберите два разных пресета.' : '';
      };
      for (let i = 0; i < 2; i++) {
        const label = el('label', i === 0 ? 'Первый пресет' : 'Второй пресет');
        const select = el('select');
        presets.forEach(p => select.add(new Option(labelOf(p), p.id)));
        select.value = session.pair[i];
        select.onchange = () => { session.pair[i] = select.value; update(); };
        label.append(select);
        form.append(label);
      }
      form.onsubmit = event => {
        event.preventDefault();
        if (submit.disabled) return;
        const snapshot = session.pair.map(id => {
          const p = presets.find(item => item.id === id);
          return { id, name: p.name, version: 1 };
        });
        showExample(snapshot);
      };
      message.setAttribute('aria-live', 'polite');
      form.append(submit, message);
      update();
      container.append(form);
      return;
    }

    const snapshot = session.history[session.selected];
    const heading = el('h2', 'Сравнение ' + (session.selected + 1));
    heading.tabIndex = -1;
    container.append(heading);
    const table = el('table');
    table.style.cssText = 'width:100%; table-layout:fixed; overflow-wrap:anywhere; text-align:left; border-spacing:6px 9px';
    const header = table.createTHead().insertRow();
    for (const title of ['Показатель', ...snapshot.map(p => p.name + ' · ' + p.id + ' · v' + p.version)]) {
      const th = el('th', title);
      th.scope = 'col';
      header.append(th);
    }
    const body = table.createTBody();
    function checkResult(observation) {
      const details = el('details');
      details.append(el('summary', 'Пройдено'), el('p', observation));
      return details;
    }
    const rows = [
      ['Итог попытки', 'Версия принята агентами', 'Лимит токенов исчерпан'],
      ...scenario.checks.map(([name, observation], i) => [name, checkResult(observation),
        i < 2 ? checkResult(observation) : 'Попытка остановилась до проверки']),
      ['Обязательные проверки', 'Пройдены 3 из 3', 'Пройдены 2 из 3, одна без результата'],
      ['Голосование по версии', '2 из 2 за, включая независимый голос', 'Допуск ожидает результатов'],
      ['Расход токенов', '7 200 из 10 000', '10 000 из 10 000'],
      ['Стоимость по тарифу', '$0,08 · учтены 4 из 4 вызовов', '$0,09 · учтены 4 из 5 вызовов'],
      ['Время от старта', '1 мин 42 с, включая 12 с ожидания', '2 мин 6 с, включая 18 с ожидания'],
    ];
    for (const [label, left, right] of rows) {
      const tr = body.insertRow(), th = el('th', label);
      th.scope = 'row';
      tr.append(th);
      tr.insertCell().append(left);
      tr.insertCell().append(right);
    }
    const actions = el('div', undefined, 'preset-form');
    actions.append(button('Повторить на тех же версиях', () => showExample(snapshot.map(p => ({
      ...p, name: presets.find(current => current.id === p.id)?.name ?? p.name,
    })))),
      button('Новое сравнение', () => { session.selected = null; refresh(); }));
    container.append(table, actions);
  };
})();
