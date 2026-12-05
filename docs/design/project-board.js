'use strict';

// Shared by the two demonstration projects. Only library names are persisted here.
const presetLibrary = new Map([
  ['artel', 'Артель'],
  ['specialists', 'Команда специалистов'],
  ['personal', 'Моя команда'],
]);
function presetKey(id) { return 'graph-harness:demo:preset-name:v1:' + id; }
for (const id of presetLibrary.keys()) {
  try {
    const saved = localStorage.getItem(presetKey(id))?.trim();
    if (saved) presetLibrary.set(id, saved);
  } catch { /* The prototype also runs with storage disabled. */ }
}

function bindPresetEditor() {
  const picker = byId('preset-picker'), input = byId('preset-name'), feedback = byId('preset-feedback');
  for (const [id, name] of presetLibrary) picker.add(new Option(name, id));
  function showName() {
    input.value = presetLibrary.get(picker.value);
    input.setCustomValidity(''); feedback.textContent = '';
  }
  const settings = byId('preset-settings');
  settings.querySelector('summary').onclick = () => {
    if (settings.open) return;
    picker.value = active().presetId;
    showName();
  };
  picker.onchange = showName;
  input.oninput = () => { input.setCustomValidity(''); feedback.textContent = ''; };
  byId('preset-form').onsubmit = event => {
    event.preventDefault();
    const id = picker.value, name = input.value.trim();
    if (!name) {
      input.setCustomValidity('Введите имя пресета.'); input.reportValidity(); return;
    }
    presetLibrary.set(id, name);
    let message = 'Имя сохранено в библиотеке.';
    try { localStorage.setItem(presetKey(id), name); }
    catch { message = 'Имя изменено до закрытия страницы.'; }
    picker.selectedOptions[0].text = name;
    input.value = name;
    byId('project-preset').textContent = presetLibrary.get(active().presetId);
    if (active().view === 'comparison') render();
    feedback.textContent = message;
  };
}

function task(title, author, target, expected, status = 'open', assignee = null, result = '') {
  return { title, author, target, expected, status, assignee, result };
}
function boardScenario(id) {
  if (id === 'checkout') return {
    presetId: 'specialists', boardActivity: '', step: 0,
    tasks: [
      task('Воспроизвести повторную отправку через Enter', 'dev', 'test', 'Шаги воспроизведения и число запросов.'),
      task('Исправить обработчик отправки', 'route', 'dev', 'Патч для формы.', 'active', 'dev'),
      task('Проверить повторный клик', 'dev', 'test', 'Число запросов при двойном клике.', 'active', 'test'),
      task('Найти точку входа формы', 'dev', null, 'Путь к обработчику.', 'done', 'dev', 'Обработчик найден в src/checkout/submit.ts.'),
    ],
    nextTask: task('Проверить состояние кнопки после ошибки', 'route', null, 'Описание повторной попытки и состояния кнопки.'),
    nextAssignee: 'design', nextResult: 'После ошибки кнопка доступна для повторной отправки.',
  };
  return {
    presetId: 'artel', boardActivity: '', step: 0,
    tasks: [
      task('Проверить доступное имя кнопки', 'design', 'test', 'Наблюдение при навигации с клавиатуры.'),
      task('Собрать варианты состояний', 'lead', null, 'Список вариантов кнопки.', 'active', 'lead'),
      task('Описать фокус и загрузку', 'lead', 'design', 'Эскиз двух состояний.', 'active', 'design'),
    ],
    nextTask: task('Сверить контраст кнопки при загрузке', 'design', 'test', 'Результат проверки контраста.'),
    nextAssignee: 'test', nextResult: 'Проверены подпись и фон кнопки в состоянии загрузки.',
  };
}

const boardColumns = [['open', 'К выполнению'], ['active', 'В работе'], ['done', 'Готово']];
function textElement(tag, value, className) {
  const node = document.createElement(tag);
  node.textContent = value;
  if (className) node.className = className;
  return node;
}
function agentName(p, id) { return p.agents.find(agent => agent.id === id).name; }

function renderBoard(p) {
  const columns = byId('columns');
  columns.replaceChildren();
  for (const [status, caption] of boardColumns) {
    const tasks = p.tasks.filter(t => t.status === status);
    const column = document.createElement('section');
    column.className = 'column';
    column.append(textElement('h2', caption + ' · ' + tasks.length));
    if (!tasks.length) column.append(textElement('p', 'Пока нет задач', 'muted'));
    for (const t of tasks) {
      const card = document.createElement('article');
      card.className = 'task-card';
      card.append(
        textElement('small', t.target ? 'Адресат · ' + agentName(p, t.target) : 'Открытая задача'),
        textElement('h3', t.title),
        textElement('p', 'Автор · ' + agentName(p, t.author)),
        textElement('p', 'Исполнитель · ' + (t.assignee ? agentName(p, t.assignee) : 'пока никто')),
        textElement('p', 'Ожидается · ' + t.expected, 'muted'),
      );
      if (t.result) card.append(textElement('p', 'Результат · ' + t.result));
      const details = document.createElement('details');
      details.append(
        textElement('summary', t.assignee ? 'Сессия исполнителя' : 'Сведения о задаче'),
        textElement('p', 'Запуск · ' + p.run, 'muted'),
      );
      if (t.assignee) {
        details.append(textElement('p', agentName(p, t.assignee) + ' принимает поручение «' + t.title + '».'));
        details.append(textElement('p', t.result || 'Ожидается результат от исполнителя.'));
      }
      card.append(details);
      const link = textElement('button', t.assignee ? 'Исполнитель на графе' : 'Автор на графе');
      link.onclick = () => { p.view = 'graph'; selectAgent(t.assignee || t.author, true); };
      card.append(link); column.append(card);
    }
    columns.append(column);
  }
  const next = byId('next-task-event');
  next.disabled = p.step === 3;
  next.textContent = ['Показать публикацию агентом', 'Показать принятие задачи', 'Показать результат', 'Демонстрация завершена'][p.step];
}

function advanceTask(p) {
  const t = p.nextTask;
  if (p.step === 0) {
    p.tasks.unshift(t);
    p.boardActivity = agentName(p, t.author) + ' публикует задачу «' + t.title + '».';
  } else if (p.step === 1) {
    t.assignee = p.nextAssignee; t.status = 'active';
    p.boardActivity = agentName(p, t.assignee) + ' принимает задачу с доски.';
  } else if (p.step === 2) {
    t.status = 'done'; t.result = p.nextResult;
    p.boardActivity = agentName(p, t.assignee) + ' публикует результат.';
  } else return;
  p.step++;
}
